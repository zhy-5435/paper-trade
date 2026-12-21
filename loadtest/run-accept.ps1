param([string]$Prefix = 'P0-ACC', [int]$Concurrency = 64, [int]$Seconds = 20)
# 受理短基准：同一应用实例下分别 reset，执行 SINGLE/B1/B10。
$ErrorActionPreference = 'Stop'
$root = (Get-Item $PSScriptRoot).Parent.FullName
Set-Location $root
$perf = Join-Path $root 'target/perf'
$topic = "STOCKSIM_DEAL_$Prefix"; $group = "stocksim-deal-$Prefix"
if (Test-NetConnection 127.0.0.1 -Port 8080 -InformationLevel Quiet -WarningAction SilentlyContinue) { throw '8080 已被占用' }
docker exec stocksim-rmqbroker sh mqadmin updateTopic -n namesrv:9876 -c DefaultCluster -t $topic -r 16 -w 16 | Out-Null
node loadtest/perf-data.cjs reset | Out-Null
$app = Start-Process java -ArgumentList @(
    '-jar','target/paper-trade-0.0.1-SNAPSHOT.jar','--spring.profiles.active=local,loadtest',
    "--stocksim.mq.topic=$topic","--stocksim.mq.deal-consumer-group=$group"
) -WorkingDirectory $root -RedirectStandardOutput (Join-Path $perf "$Prefix-app.log") -RedirectStandardError (Join-Path $perf "$Prefix-stderr.log") -PassThru -WindowStyle Hidden
try {
    $deadline = (Get-Date).AddSeconds(150); $healthy = $false
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Seconds 2
        try { if ((Invoke-RestMethod 'http://127.0.0.1:8080/actuator/health' -TimeoutSec 3).status -eq 'UP') { $healthy = $true; break } } catch {}
        if ($app.HasExited) { throw "应用启动失败，见 $Prefix-stderr.log" }
    }
    if (-not $healthy) { throw '应用未就绪' }
    if (-not (Test-Path (Join-Path $perf 'users.csv'))) {
        node loadtest/perf-data.cjs tokens
        if ($LASTEXITCODE -ne 0) { throw '压测 token 生成失败' }
    }
    Start-Sleep -Seconds 5
    foreach ($item in @(@('SINGLE','single',1), @('B1','batch',1), @('B10','batch',10))) {
        node loadtest/perf-data.cjs reset | Out-Null
        node loadtest/accept-benchmark.cjs "$Prefix-$($item[0])" $item[1] $item[2] $Concurrency $Seconds
        if ($LASTEXITCODE -ne 0) { throw "受理基准失败：$Prefix-$($item[0])" }
        $report = & node loadtest/report.cjs "$Prefix-$($item[0])" 2>$null | Out-String
        if ($report) { Write-Host $report.TrimEnd() }
    }
    node loadtest/perf-data.cjs status | Set-Content -LiteralPath (Join-Path $perf "$Prefix-status.txt") -Encoding utf8
    node loadtest/perf-data.cjs reconcile | Set-Content -LiteralPath (Join-Path $perf "$Prefix-reconcile.txt") -Encoding utf8
} finally {
    Stop-Process -Id $app.Id -Force -ErrorAction SilentlyContinue
}
"accept benchmarks $Prefix done"
