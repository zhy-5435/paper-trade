param([int]$Rate = 2000, [int]$Duration = 30, [string]$Label = "P1-MOCK-$Rate", [int]$Workers = 4)
# P1 驱动自检：启动多进程 Node mock（每进程一个端口）→ 原生/容器 k6 → 校验速率、错误和 dropped。
$ErrorActionPreference = 'Stop'
$root = (Get-Item $PSScriptRoot).Parent.FullName
Set-Location $root
$perf = Join-Path $root 'target/perf'
$ports = 18081..(18081 + $Workers - 1)
$mocks = @()
$native = Test-Path 'target/tools/k6-v1.4.0-windows-amd64/k6.exe'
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
    $env:RUN_LABEL = $Label; $env:ARRIVAL_RATE = "$Rate"; $env:DURATION = "${Duration}s"; $env:MOCK = '1'
    $hostName = if ($native) { '127.0.0.1' } else { 'host.docker.internal' }
    $env:MOCK_URLS = (@($ports | ForEach-Object { "http://${hostName}:$_" }) -join ',')
    $env:BASE_URL = "http://${hostName}:$($ports[0])"
    $k6exe = 'target/tools/k6-v1.4.0-windows-amd64/k6.exe'
    if ($native) {
        $env:SUMMARY_PATH = Join-Path $perf "$Label-summary.json"
        & $k6exe run --quiet loadtest/k6-open.js *> (Join-Path $perf "$Label-run.log")
    } else {
        $env:SUMMARY_PATH = "/work/target/perf/$Label-summary.json"
        docker run --rm --name "k6-$Label" -v "${root}:/work" -w /work/loadtest `
            -e RUN_LABEL -e ARRIVAL_RATE -e DURATION -e SUMMARY_PATH -e BASE_URL -e MOCK -e MOCK_URLS `
            grafana/k6:1.4.0 run --quiet k6-open.js *> (Join-Path $perf "$Label-run.log")
    }
    if ($LASTEXITCODE -ne 0) { throw "k6 执行失败，exit=$LASTEXITCODE" }
} finally {
    foreach ($m in $mocks) { Stop-Process -Id $m.Id -Force -ErrorAction SilentlyContinue }
}
$summary = Get-Content (Join-Path $perf "$Label-summary.json") -Raw | ConvertFrom-Json
$summary | ConvertTo-Json -Depth 8
$report = & node loadtest/report.cjs $Label 2>$null | Out-String
if ($report) { Write-Host $report.TrimEnd() }
$errors = [int]$summary.groups.'创建订单'.errors
if (-not $summary.acceptance.targetMet -or $summary.droppedIterations -gt 0 -or $errors -gt 0) {
    throw 'P1 未通过：检查实际速率、错误和 dropped iterations'
}