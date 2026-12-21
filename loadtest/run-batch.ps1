param(
    [ValidateSet('smoke','accept','regression','full','capacity','single')][string]$Suite = 'regression',
    [string]$Prefix = ('B' + (Get-Date -Format 'MMddHHmm')),
    [int]$Measure = 0,
    [int]$Warmup = -1,
    [int[]]$CapacitySteps = @(800,1000,1100,1200,1600),
    [string]$ScenarioKey = '',
    [double]$Rate = 0,
    [string]$SpringArgs = '',
    [int]$PoolLimit = 96,
    [switch]$KeepData
)
# 统一批次编排：一条命令跑完一组 k6 场景。
#   smoke      冒烟：5 场景各 5s 预热 + 10s 计量，验证脚本与硬线
#   accept     受理基准 SINGLE/B1/B10
#   regression 回归：受理×3 + 热点 + 混合（合并前/每周）
#   full       全量：回归 + 撤单混合（发布前；混合/撤单基准 600 单/s，容量阶梯另测 800+）
#   capacity   容量阶梯：混合场景逐级升压，触发停止线自动停
# 单场景失败不中断整批；结束输出批次汇总并与基准对比。
$ErrorActionPreference = 'Stop'
$root = (Get-Item $PSScriptRoot).Parent.FullName
Set-Location $root
$perf = Join-Path $root 'target/perf'
$k6exe = 'target/tools/k6-v1.4.0-windows-amd64/k6.exe'
$cnf = Join-Path $perf 'mysql-client.cnf'
if (-not (Test-Path $k6exe)) { throw "缺少原生 k6：$k6exe" }
if (-not (Test-Path 'target/paper-trade-0.0.1-SNAPSHOT.jar')) { throw '缺少应用 jar，先 mvn package' }
if (Test-NetConnection 127.0.0.1 -Port 8080 -InformationLevel Quiet -WarningAction SilentlyContinue) { throw '8080 已被占用' }
$rmq = docker ps --format '{{.Names}}' | Select-String 'stocksim-rmqbroker'
if (-not $rmq) { throw 'RocketMQ 容器未运行' }
$cpuNow = (Get-CimInstance Win32_Processor | Measure-Object LoadPercentage -Average).Average
if ($cpuNow -gt 40) { Write-Warning "当前整机 CPU $cpuNow%，环境可能不安静，结果仅作参考" }

# 数据集统一 3000 独立账户
$metaFile = Join-Path $perf 'dataset.meta'
$meta = if (Test-Path $metaFile) { (Get-Content $metaFile -Raw).Trim() } else { '' }
if ($meta -ne '3000') {
    if ($meta) { node loadtest/perf-data.cjs cleanup | Out-Null }
    $env:USER_COUNT = '3000'
    node loadtest/perf-data.cjs setup
    if ($LASTEXITCODE -ne 0) { throw '数据集 setup 失败' }
}
Remove-Item Env:USER_COUNT -ErrorAction SilentlyContinue

function Invoke-Mysql([string]$Sql, [string]$OutFile) {
    & mysql "--defaults-extra-file=$cnf" --batch --raw --database=stock_sim -e $Sql | Set-Content -LiteralPath $OutFile -Encoding utf8
}

$script:results = @()

function Invoke-K6Round([string]$Label, [string]$ScenarioKey, [double]$Rate = 0) {
    $topic = "STOCKSIM_DEAL_$Label"
    $group = "stocksim-deal-$Label"
    Write-Host "`n===== $Label ($ScenarioKey$(if ($Rate) { " @$Rate" })) ====="
    docker exec stocksim-rmqbroker sh mqadmin updateTopic -n namesrv:9876 -c DefaultCluster -t $topic -r 16 -w 16 | Out-Null
    node loadtest/perf-data.cjs reset | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "$Label reset 失败" }
    $appLog = Join-Path $perf "$Label-app.log"
    $javaArgs = @(
        "-Xlog:gc*:file=$(Join-Path $perf "$Label-gc.log")`:time,uptime",
        '-jar', 'target/paper-trade-0.0.1-SNAPSHOT.jar', '--spring.profiles.active=local,loadtest',
        "--stocksim.mq.topic=$topic", "--stocksim.mq.deal-consumer-group=$group"
    )
    if ($SpringArgs) { $javaArgs += @($SpringArgs -split '\s+' | Where-Object { $_ }) }
    $app = Start-Process java -ArgumentList $javaArgs -WorkingDirectory $root -RedirectStandardOutput $appLog -RedirectStandardError (Join-Path $perf "$Label-stderr.log") -PassThru -WindowStyle Hidden
    $sampler = $null
    $k6Exit = -1; $finExit = -1
    try {
        $deadline = (Get-Date).AddSeconds(150); $healthy = $false
        while ((Get-Date) -lt $deadline) {
            Start-Sleep -Seconds 2
            try { if ((Invoke-RestMethod 'http://127.0.0.1:8080/actuator/health' -TimeoutSec 3).status -eq 'UP') { $healthy = $true; break } } catch {}
            if ($app.HasExited) { throw "应用启动失败，见 $Label-stderr.log" }
        }
        if (-not $healthy) { throw '应用未就绪' }
        if (-not (Test-Path (Join-Path $perf 'users.csv'))) {
            node loadtest/perf-data.cjs tokens | Out-Null
            if ($LASTEXITCODE -ne 0) { throw '压测 token 生成失败' }
        }
        $deadline = (Get-Date).AddSeconds(90); $connected = $false
        while ((Get-Date) -lt $deadline) {
            $cc = docker exec stocksim-rmqbroker sh mqadmin consumerConnection -n namesrv:9876 -g $group 2>&1 | Out-String
            if ($cc -match [regex]::Escape($topic)) { $connected = $true; break }
            Start-Sleep -Seconds 3
        }
        if (-not $connected) { throw "消费者未订阅 $topic" }
        Invoke-Mysql 'SHOW GLOBAL STATUS' (Join-Path $perf "$Label-status-before.tsv")
        Invoke-Mysql 'SELECT DIGEST_TEXT,COUNT_STAR,SUM_TIMER_WAIT,SUM_LOCK_TIME FROM performance_schema.events_statements_summary_by_digest ORDER BY SUM_TIMER_WAIT DESC' (Join-Path $perf "$Label-digest-before.tsv")
        $sampler = Start-Process pwsh -ArgumentList @('-NoProfile','-File',(Join-Path $PSScriptRoot 'sample-resources.ps1'),'-AppPid',$app.Id,'-Label',$Label,'-MaxSeconds',900) -WindowStyle Hidden -PassThru
        $env:SCENARIO = $ScenarioKey
        $env:RUN_LABEL = $Label
        $env:SUMMARY_PATH = Join-Path $perf "$Label-summary.json"
        $env:BASE_URL = 'http://127.0.0.1:8080'
        if ($Rate -gt 0) { $env:ARRIVAL_RATE = "$Rate" } else { Remove-Item Env:ARRIVAL_RATE -ErrorAction SilentlyContinue }
        if ($Measure -gt 0) { $env:DURATION = "$Measure" } else { Remove-Item Env:DURATION -ErrorAction SilentlyContinue }
        if ($Warmup -ge 0) { $env:WARMUP_SECONDS = "$Warmup" } else { Remove-Item Env:WARMUP_SECONDS -ErrorAction SilentlyContinue }
        $ErrorActionPreference = 'Continue'
        & $k6exe run --quiet loadtest/k6-scenarios.js *>&1 | Tee-Object -FilePath (Join-Path $perf "$Label-run.log") | Out-Null
        $k6Exit = $LASTEXITCODE
        if ($k6Exit -eq 0 -and (Test-Path (Join-Path $perf "$Label-summary.json"))) {
            node loadtest/finalize.cjs $Label | Set-Content -LiteralPath (Join-Path $perf "$Label-finalize.log") -Encoding utf8
            $finExit = $LASTEXITCODE
        } else {
            Write-Warning "$Label k6 未产出 summary（exit=$k6Exit），跳过收尾"
        }
        $ErrorActionPreference = 'Stop'
        Invoke-Mysql 'SHOW GLOBAL STATUS' (Join-Path $perf "$Label-status-after.tsv")
        Invoke-Mysql 'SELECT DIGEST_TEXT,COUNT_STAR,SUM_TIMER_WAIT,SUM_LOCK_TIME FROM performance_schema.events_statements_summary_by_digest ORDER BY SUM_TIMER_WAIT DESC' (Join-Path $perf "$Label-digest-after.tsv")
        node loadtest/perf-data.cjs status | Set-Content -LiteralPath (Join-Path $perf "$Label-status.txt") -Encoding utf8
    } finally {
        if ($sampler) { Stop-Process -Id $sampler.Id -Force -ErrorAction SilentlyContinue }
        Start-Sleep -Seconds 2
        Stop-Process -Id $app.Id -Force -ErrorAction SilentlyContinue
        Remove-Item Env:SCENARIO, Env:RUN_LABEL, Env:SUMMARY_PATH -ErrorAction SilentlyContinue
    }
    $csvPath = Join-Path $perf "$Label-resources.csv"
    $rows = if (Test-Path $csvPath) { @(Import-Csv -LiteralPath $csvPath) } else { @() }
    if ($rows) {
        $summary = [ordered]@{ label = $Label; samples = $rows.Count }
        foreach ($name in 'totalCpuPct','appCpuPct','mysqldCpuPct','driverCpuPct','appWsMB','hikariActive','hikariPending') {
            $values = @($rows | ForEach-Object { if ($_.$name -ne '') { [double]$_.$name } })
            if ($values) { $summary[$name] = [ordered]@{ avg = ($values | Measure-Object -Average).Average; max = ($values | Measure-Object -Maximum).Maximum } }
        }
        # 稳态窗口（预热结束后 + 计量时长）内的连接池峰值：冷启动瞬态单独排除，停止线只用稳态值
        $sumFile = Join-Path $perf "$Label-summary.json"
        if (Test-Path $sumFile) {
            $sj = Get-Content $sumFile -Raw | ConvertFrom-Json
            if ($sj.startedAt -and $sj.warmupSeconds -ne $null -and $sj.measureSeconds) {
                $startDto = if ($sj.startedAt -is [datetime]) { [datetimeoffset]$sj.startedAt } else { [datetimeoffset]::Parse([string]$sj.startedAt) }
                $from = $startDto.AddSeconds([double]$sj.warmupSeconds)
                $to = $from.AddSeconds([double]$sj.measureSeconds)
                $steadyRows = @($rows | Where-Object { $t = [datetimeoffset]::Parse($_.time); $t -ge $from -and $t -le $to })
                $sa = @($steadyRows | ForEach-Object { if ($_.hikariActive -ne '') { [double]$_.hikariActive } })
                $sp = @($steadyRows | ForEach-Object { if ($_.hikariPending -ne '') { [double]$_.hikariPending } })
                if ($sa) { $summary['steadyHikariActiveMax'] = ($sa | Measure-Object -Maximum).Maximum }
                if ($sp) { $summary['steadyHikariPendingMax'] = ($sp | Measure-Object -Maximum).Maximum }
                $st = @($steadyRows | ForEach-Object { if ($_.totalCpuPct -ne '') { [double]$_.totalCpuPct } })
                $sapp = @($steadyRows | ForEach-Object { if ($_.appCpuPct -ne '') { [double]$_.appCpuPct } })
                $sdb = @($steadyRows | ForEach-Object { if ($_.mysqldCpuPct -ne '') { [double]$_.mysqldCpuPct } })
                if ($st) { $summary['steadyTotalCpuAvg'] = ($st | Measure-Object -Average).Average }
                if ($sapp) { $summary['steadyAppCpuAvg'] = ($sapp | Measure-Object -Average).Average }
                if ($sdb) { $summary['steadyMysqlCpuAvg'] = ($sdb | Measure-Object -Average).Average }
                $summary['steadySamples'] = $steadyRows.Count
            }
        }
        $summary | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $perf "$Label-resources-summary.json") -Encoding utf8
    }
    @{ label = $Label; scenarioKey = $ScenarioKey; suite = $Suite; rate = $Rate; springArgs = $SpringArgs; poolLimit = $PoolLimit; k6Exit = $k6Exit; finalizeExit = $finExit } |
        ConvertTo-Json | Set-Content -LiteralPath (Join-Path $perf "$Label-round.json") -Encoding utf8
    $report = & node loadtest/report.cjs $Label 2>$null | Out-String
    if ($report) { Write-Host $report.TrimEnd() }
    $s = if (Test-Path (Join-Path $perf "$Label-summary.json")) { Get-Content (Join-Path $perf "$Label-summary.json") -Raw | ConvertFrom-Json } else { $null }
    $rs = if (Test-Path (Join-Path $perf "$Label-resources-summary.json")) { Get-Content (Join-Path $perf "$Label-resources-summary.json") -Raw | ConvertFrom-Json } else { $null }
    $verdict = if ($null -eq $s) { 'ERROR' }
        elseif ($s.droppedIterations -gt 0 -or -not $s.acceptance.targetMet) { 'INVALID' }
        elseif ((($s.orders.steadyFailed ?? $s.orders.failed) -gt 0) -or $s.hardLinesPassed -eq $false) { 'FAIL' }
        elseif ($null -eq $s.hardLinesPassed) { 'INCOMPLETE' }
        else { 'PASS' }
    return [pscustomobject]@{
        Label = $Label; ScenarioKey = $ScenarioKey; Rate = $Rate; Verdict = $verdict
        SteadyP99 = if ($s) { $s.steady.p99Ms } else { $null }
        HikariActiveMax = if ($rs) { $rs.hikariActive.max } else { $null }
        HikariPendingMax = if ($rs) { $rs.hikariPending.max } else { $null }
        SteadyHikariActiveMax = if ($rs -and $rs.steadyHikariActiveMax -ne $null) { $rs.steadyHikariActiveMax } else { if ($rs) { $rs.hikariActive.max } else { $null } }
        SteadyHikariPendingMax = if ($rs -and $rs.steadyHikariPendingMax -ne $null) { $rs.steadyHikariPendingMax } else { if ($rs) { $rs.hikariPending.max } else { $null } }
        SteadyTotalCpuAvg = if ($rs) { $rs.steadyTotalCpuAvg } else { $null }
    }
}

function Add-Round([string]$Label, [string]$ScenarioKey, [double]$Rate = 0) {
    try {
        $script:results += Invoke-K6Round $Label $ScenarioKey $Rate
    } catch {
        Write-Warning "$Label 执行异常：$_"
        $script:results += [pscustomobject]@{ Label = $Label; ScenarioKey = $ScenarioKey; Rate = $Rate; Verdict = 'ERROR'; SteadyP99 = $null; HikariActiveMax = $null; HikariPendingMax = $null; SteadyHikariActiveMax = $null; SteadyHikariPendingMax = $null }
    }
}

$acceptRounds = {
    Add-Round "$Prefix-ACC-SINGLE" 'accept-single'
    Add-Round "$Prefix-ACC-B1" 'accept-b1'
    Add-Round "$Prefix-ACC-B10" 'accept-b10'
}

switch ($Suite) {
    'single' {
        if (-not $ScenarioKey) { throw 'single 套件需要 -ScenarioKey' }
        Add-Round "$Prefix-$($ScenarioKey.ToUpper())" $ScenarioKey $Rate
    }
    'smoke' {
        if ($Measure -le 0) { $Measure = 10 }
        if ($Warmup -lt 0) { $Warmup = 15 }
        Add-Round "$Prefix-SMK-ACC" 'accept-single' 400
        Add-Round "$Prefix-SMK-B10" 'accept-b10' 100
        Add-Round "$Prefix-SMK-HOT" 'hot'
        Add-Round "$Prefix-SMK-MIX" 'mixed' 400
        Add-Round "$Prefix-SMK-CXL" 'cancel' 400
    }
    'accept' { & $acceptRounds }
    'regression' {
        & $acceptRounds
        Add-Round "$Prefix-HOT" 'hot'
        Add-Round "$Prefix-MIXED" 'mixed'
    }
    'full' {
        & $acceptRounds
        Add-Round "$Prefix-HOT" 'hot'
        Add-Round "$Prefix-MIXED" 'mixed'
        Add-Round "$Prefix-CANCEL" 'cancel'
    }
    'capacity' {
        $prevP99 = $null
        $level = 0
        foreach ($step in $CapacitySteps) {
            $level++
            Add-Round "$Prefix-C$level-$step" 'mixed' $step
            $r = $script:results[-1]
            if ($r.Verdict -ne 'PASS') { Write-Warning "C$level $step 判定 $($r.Verdict)，停止升压"; break }
            if (($r.SteadyHikariPendingMax ?? 0) -gt 0 -or ($r.SteadyHikariActiveMax ?? 0) -ge $PoolLimit) {
                Write-Warning "C$level $step 稳态连接池饱和（稳态活跃峰值 $($r.SteadyHikariActiveMax)、稳态等待峰值 $($r.SteadyHikariPendingMax)；池上限 $PoolLimit），保留本轮数据并停止升压"
                break
            }
            if ($prevP99 -and $r.SteadyP99 -gt 2 * $prevP99) {
                Write-Warning "C$level $step p99 $($r.SteadyP99)ms 较上一级 $prevP99ms 非线性恶化，停止升压"
                break
            }
            if (($r.SteadyTotalCpuAvg ?? 0) -ge 98) {
                Write-Warning "C$level $step 稳态整机 CPU $([math]::Round($r.SteadyTotalCpuAvg,1))% ≥ 98%，硬件饱和，保留本轮数据并停止升压"
                break
            }
            $prevP99 = $r.SteadyP99
        }
    }
}

# 批次汇总：台账行 + 与基准对比
$batchMd = @("# 批次 $Prefix · $Suite", '')
foreach ($r in $script:results) {
    $reportFile = Join-Path $perf "$($r.Label)-report.md"
    if (Test-Path $reportFile) {
        $row = (Get-Content $reportFile | Where-Object { $_ -match "^\| $($r.Label) \|" } | Select-Object -Last 1)
        if ($row) { $batchMd += $row }
    } else {
        $batchMd += "| $($r.Label) | $($r.ScenarioKey) | — | — | — | — | — | — | — | — | ⚠ $($r.Verdict) |"
    }
}
$batchMd += ''
foreach ($r in ($script:results | Where-Object Verdict -eq 'PASS')) {
    $cmp = & node loadtest/report.cjs compare $r.Label 2>$null | Out-String
    if ($cmp) { $batchMd += $cmp.TrimEnd(); $batchMd += '' }
}
$batchFile = Join-Path $perf "$Prefix-batch.md"
$batchMd -join "`n" | Set-Content -LiteralPath $batchFile -Encoding utf8
Write-Host "`n===== 批次汇总（$batchFile）====="
Get-Content $batchFile | Write-Host

if (-not $KeepData) {
    node loadtest/perf-data.cjs cleanup
    if ($LASTEXITCODE -ne 0) { Write-Warning 'cleanup 失败，请手动检查' }
}
$failed = @($script:results | Where-Object { $_.Verdict -notin 'PASS' })
"batch $Prefix done: $($script:results.Count) rounds, $($failed.Count) not-passed"
if ($failed) { exit 1 }