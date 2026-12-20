param([int]$Rate = 2000, [int]$Duration = 30, [string]$Label = "P1-MOCK-$Rate")
$ErrorActionPreference = 'Stop'
$root = (Get-Item $PSScriptRoot).Parent.FullName
Set-Location $root
$perf = Join-Path $root 'target/perf'
$mock = Start-Process node -ArgumentList 'loadtest/mock-server.cjs' -WorkingDirectory $root `
    -RedirectStandardOutput (Join-Path $perf "$Label-mock.log") `
    -RedirectStandardError (Join-Path $perf "$Label-mock-error.log") -PassThru -WindowStyle Hidden
try {
    Start-Sleep -Seconds 2
    Invoke-RestMethod 'http://127.0.0.1:18081/mock' -TimeoutSec 3 | Out-Null
    $env:RUN_LABEL = $Label; $env:ARRIVAL_RATE = "$Rate"; $env:DURATION = "${Duration}s"; $env:MOCK = '1'
    $k6exe = 'target/tools/k6-v1.4.0-windows-amd64/k6.exe'
    if (Test-Path $k6exe) {
        $env:BASE_URL = 'http://127.0.0.1:18081'
        $env:SUMMARY_PATH = Join-Path $perf "$Label-summary.json"
        & $k6exe run loadtest/k6-open.js *> (Join-Path $perf "$Label-run.log")
    } else {
        $env:BASE_URL = 'http://host.docker.internal:18081'
        $env:SUMMARY_PATH = "/work/target/perf/$Label-summary.json"
        docker run --rm --name "k6-$Label" -v "${root}:/work" -w /work/loadtest `
            -e RUN_LABEL -e ARRIVAL_RATE -e DURATION -e SUMMARY_PATH -e BASE_URL -e MOCK `
            grafana/k6:1.4.0 run k6-open.js *> (Join-Path $perf "$Label-run.log")
    }
    if ($LASTEXITCODE -ne 0) { throw "k6 执行失败，exit=$LASTEXITCODE" }
} finally {
    Stop-Process -Id $mock.Id -Force -ErrorAction SilentlyContinue
}
$summary = Get-Content (Join-Path $perf "$Label-summary.json") -Raw | ConvertFrom-Json
$summary | ConvertTo-Json -Depth 8
$errors = [int]$summary.groups.'创建订单'.errors
if (-not $summary.acceptance.targetMet -or $summary.droppedIterations -gt 0 -or $errors -gt 0) {
    throw 'P1 未通过：检查实际速率、错误和 dropped iterations'
}
