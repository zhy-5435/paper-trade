param(
    [Parameter(Mandatory)][string]$Label,
    [Parameter(Mandatory)][ValidateSet('S2','S3')][string]$Scenario,
    [ValidateSet('lite','jmeter','k6')][string]$Driver = 'lite',
    [int]$Threads = 200,
    [int]$Duration = 60,
    [double]$ArrivalRate = 0,
    [double]$TargetDealRate = 0,
    [string]$Purpose = 'diagnosis'
)
# 单轮性能测试：reset → 独立 topic/group → 启动应用 → 采样 → 压测 → 对账 → 停应用。
$ErrorActionPreference = 'Stop'
$root = (Get-Item $PSScriptRoot).Parent.FullName
Set-Location $root
$perf = Join-Path $root 'target/perf'
$topic = "STOCKSIM_DEAL_$Label"
$group = "stocksim-deal-$Label"
$cnf = Join-Path $perf 'mysql-client.cnf'
if (Test-NetConnection 127.0.0.1 -Port 8080 -InformationLevel Quiet -WarningAction SilentlyContinue) { throw '8080 已被占用' }
function Invoke-Mysql([string]$Sql, [string]$OutFile) {
    & mysql "--defaults-extra-file=$cnf" --batch --raw --database=stock_sim -e $Sql | Set-Content -LiteralPath $OutFile -Encoding utf8
}
docker exec stocksim-rmqbroker sh mqadmin updateTopic -n namesrv:9876 -c DefaultCluster -t $topic -r 16 -w 16 | Out-Null
node loadtest/perf-data.cjs reset | Out-Null
$appLog = Join-Path $perf "$Label-app.log"
$jfr = Join-Path $perf "$Label.jfr"
$app = Start-Process java -ArgumentList @(
    "-XX:StartFlightRecording=name=perf,settings=profile,filename=$jfr,dumponexit=true",
    "-Xlog:gc*:file=$(Join-Path $perf "$Label-gc.log")`:time,uptime",
    '-jar', 'target/paper-trade-0.0.1-SNAPSHOT.jar', '--spring.profiles.active=local,loadtest',
    "--stocksim.mq.topic=$topic", "--stocksim.mq.deal-consumer-group=$group"
) -WorkingDirectory $root -RedirectStandardOutput $appLog -RedirectStandardError (Join-Path $perf "$Label-stderr.log") -PassThru -WindowStyle Hidden
$sampler = $null
try {
    $deadline = (Get-Date).AddSeconds(150); $healthy = $false
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Seconds 2
        try { if ((Invoke-RestMethod 'http://127.0.0.1:8080/actuator/health' -TimeoutSec 3).status -eq 'UP') { $healthy = $true; break } } catch {}
        if ($app.HasExited) { throw "应用启动失败，见 $Label-stderr.log" }
    }
    if (-not $healthy) { throw '应用未就绪' }
    if (-not (Test-Path (Join-Path $perf 'users.csv'))) {
        node loadtest/perf-data.cjs tokens
        if ($LASTEXITCODE -ne 0) { throw '压测 token 生成失败' }
    }
    $deadline = (Get-Date).AddSeconds(90); $connected = $false
    while ((Get-Date) -lt $deadline) {
        $cc = docker exec stocksim-rmqbroker sh mqadmin consumerConnection -n namesrv:9876 -g $group 2>&1 | Out-String
        if ($cc -match [regex]::Escape($topic)) { $connected = $true; break }
        Start-Sleep -Seconds 3
    }
    if (-not $connected) { throw "消费者未订阅 $topic" }
    $cc | Set-Content -LiteralPath (Join-Path $perf "$Label-consumer-connection.txt") -Encoding utf8
    Invoke-Mysql 'SHOW GLOBAL STATUS' (Join-Path $perf "$Label-status-before.tsv")
    Invoke-Mysql 'SELECT DIGEST_TEXT,COUNT_STAR,SUM_TIMER_WAIT,SUM_LOCK_TIME FROM performance_schema.events_statements_summary_by_digest ORDER BY SUM_TIMER_WAIT DESC' (Join-Path $perf "$Label-digest-before.tsv")
    $driverContainer = if ($Driver -eq 'k6' -and -not (Test-Path 'target/tools/k6-v1.4.0-windows-amd64/k6.exe')) { "k6-$Label" } else { '' }
    $samplerArgs = @('-NoProfile','-File',(Join-Path $PSScriptRoot 'sample-resources.ps1'),'-AppPid',$app.Id,'-Label',$Label,'-MaxSeconds',($Duration + 300))
    if ($driverContainer) { $samplerArgs += @('-DriverContainer',$driverContainer) }
    $sampler = Start-Process pwsh -ArgumentList $samplerArgs -WindowStyle Hidden -PassThru
    $env:RUN_LABEL = $Label; $env:MQ_TOPIC = $topic; $env:MQ_CONSUMER_GROUP = $group
    $env:MEASURE_CAPACITY = '1'; $env:ARRIVAL_RATE = "$ArrivalRate"; $env:S2_TARGET_DEAL_RATE = "$TargetDealRate"
    $env:PURPOSE = $Purpose
    $env:DURATION = "${Duration}s"; $env:SUMMARY_PATH = Join-Path $perf "$Label-summary.json"
    $started = Get-Date
    $ErrorActionPreference = 'Continue'
    if ($Driver -eq 'k6') {
        if (-not $env:WARMUP_SECONDS) { $env:WARMUP_SECONDS = '20' }
        $k6exe = 'target/tools/k6-v1.4.0-windows-amd64/k6.exe'
        if (Test-Path $k6exe) {
            & $k6exe run loadtest/k6-open.js *>&1 | Tee-Object -FilePath (Join-Path $perf "$Label-run.log")
        } else {
            # 官方镜像回退：挂载项目，容器内通过 host.docker.internal 访问本机应用
            $env:SUMMARY_PATH = "/work/target/perf/$Label-summary.json"
            $env:BASE_URL = 'http://host.docker.internal:8080'
            docker run --rm --name "k6-$Label" -v "${root}:/work" -w /work/loadtest `
                -e RUN_LABEL -e ARRIVAL_RATE -e DURATION -e SUMMARY_PATH -e BASE_URL -e PRE_ALLOCATED_VUS -e MAX_VUS -e WARMUP_SECONDS `
                grafana/k6:1.4.0 run k6-open.js *>&1 | Tee-Object -FilePath (Join-Path $perf "$Label-run.log")
        }
        $scenarioExit = $LASTEXITCODE
    } else {
        $script = if ($Driver -eq 'lite') { 'loadtest/run-scenario-lite.cjs' } else { 'loadtest/run-scenario.cjs' }
        node $script $Scenario $Threads $Duration *>&1 | Tee-Object -FilePath (Join-Path $perf "$Label-run.log")
        $scenarioExit = $LASTEXITCODE
    }
    $ErrorActionPreference = 'Stop'
    if ($Driver -eq 'k6') {
        node loadtest/finalize-open.cjs $Label | Set-Content -LiteralPath (Join-Path $perf "$Label-finalize.log") -Encoding utf8
        if ($LASTEXITCODE -ne 0) { $scenarioExit = $LASTEXITCODE }
    }
    Invoke-Mysql 'SHOW GLOBAL STATUS' (Join-Path $perf "$Label-status-after.tsv")
    Invoke-Mysql 'SELECT DIGEST_TEXT,COUNT_STAR,SUM_TIMER_WAIT,SUM_LOCK_TIME FROM performance_schema.events_statements_summary_by_digest ORDER BY SUM_TIMER_WAIT DESC' (Join-Path $perf "$Label-digest-after.tsv")
    node loadtest/perf-data.cjs status | Set-Content -LiteralPath (Join-Path $perf "$Label-status.txt") -Encoding utf8
    if ($Driver -ne 'k6') { node loadtest/perf-data.cjs reconcile | Set-Content -LiteralPath (Join-Path $perf "$Label-reconcile.txt") -Encoding utf8 }
} finally {
    if ($sampler) { Stop-Process -Id $sampler.Id -Force -ErrorAction SilentlyContinue }
    & jcmd $app.Id JFR.dump "name=perf" "filename=$jfr" 2>&1 | Out-Null
    Start-Sleep -Seconds 2
    Stop-Process -Id $app.Id -Force -ErrorAction SilentlyContinue
}
$csvPath = Join-Path $perf "$Label-resources.csv"
$rows = if (Test-Path $csvPath) { @(Import-Csv -LiteralPath $csvPath) } else { @() }
if ($rows) {
    $summary = [ordered]@{ label = $Label; samples = $rows.Count }
    foreach ($name in 'totalCpuPct','appCpuPct','mysqldCpuPct','driverCpuPct','appWsMB','hikariActive','hikariPending') {
        $values = @($rows | ForEach-Object { if ($_.$name -ne '') { [double]$_.$name } })
        if ($values) { $summary[$name] = [ordered]@{ avg = ($values | Measure-Object -Average).Average; max = ($values | Measure-Object -Maximum).Maximum } }
    }
    $summary | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $perf "$Label-resources-summary.json") -Encoding utf8
}
@{ label = $Label; scenario = $Scenario; driver = $Driver; threads = $Threads; duration = $Duration
   arrivalRate = $ArrivalRate; targetDealRate = $TargetDealRate; topic = $topic; consumerGroup = $group
   started = $started.ToString('o'); scenarioExitCode = $scenarioExit } |
    ConvertTo-Json | Set-Content -LiteralPath (Join-Path $perf "$Label-round.json") -Encoding utf8
$report = & node loadtest/report.cjs $Label 2>$null | Out-String
if ($report) { Write-Host $report.TrimEnd() }
if ($scenarioExit -ne 0) { throw "本轮硬线未通过：$Label，exit=$scenarioExit" }
"round $Label done"
