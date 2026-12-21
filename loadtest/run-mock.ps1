param([int]$Rate = 2000, [int]$Duration = 30, [string]$Label = "P1-MOCK-$Rate", [int]$Workers = 4)
# 驱动自检：多进程 Node mock + 原生 k6（统一场景库 SCENARIO=mock），校验速率、错误和 dropped。
$ErrorActionPreference = 'Stop'
$root = (Get-Item $PSScriptRoot).Parent.FullName
Set-Location $root
$perf = Join-Path $root 'target/perf'
$ports = 18081..(18081 + $Workers - 1)
$mocks = @()
$k6exe = 'target/tools/k6-v1.4.0-windows-amd64/k6.exe'
if (-not (Test-Path $k6exe)) { throw "缺少原生 k6：$k6exe" }
try {
    foreach ($port in $ports) {
        $mocks += Start-Process node -ArgumentList 'loadtest/mock-server.cjs', "$port" -WorkingDirectory $root `
            -RedirectStandardOutput (Join-Path $perf "$Label-mock-$port.log") `
            -RedirectStandardError (Join-Path $perf "$Label-mock-$port-error.log") -PassThru -WindowStyle Hidden
    }
    Start-Sleep -Seconds 2
    foreach ($port in $ports) {
        $probe = Invoke-RestMethod "http://127.0.0.1:$port/mock" -TimeoutSec 3
        if ($probe.code -ne 0) { throw "mock $port 响应异常" }
    }
    $env:SCENARIO = 'mock'; $env:RUN_LABEL = $Label; $env:ARRIVAL_RATE = "$Rate"; $env:DURATION = "$Duration"
    $env:WARMUP_SECONDS = '0'
    $env:MOCK_URLS = (@($ports | ForEach-Object { "http://127.0.0.1:$_" }) -join ',')
    $env:BASE_URL = "http://127.0.0.1:$($ports[0])"
    $env:SUMMARY_PATH = Join-Path $perf "$Label-summary.json"
    & $k6exe run --quiet loadtest/k6-mock.js *> (Join-Path $perf "$Label-run.log")
    if ($LASTEXITCODE -ne 0) { throw "k6 执行失败，exit=$LASTEXITCODE" }
} finally {
    foreach ($m in $mocks) { Stop-Process -Id $m.Id -Force -ErrorAction SilentlyContinue }
    Remove-Item Env:SCENARIO, Env:RUN_LABEL, Env:MOCK_URLS, Env:SUMMARY_PATH -ErrorAction SilentlyContinue
}
$summary = Get-Content (Join-Path $perf "$Label-summary.json") -Raw | ConvertFrom-Json
$report = & node loadtest/report.cjs $Label 2>$null | Out-String
if ($report) { Write-Host $report.TrimEnd() }
if (-not $summary.acceptance.targetMet -or $summary.droppedIterations -gt 0 -or $summary.orders.failed -gt 0) {
    throw '驱动自检未通过：检查实际速率、错误和 dropped iterations'
}