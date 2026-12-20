param([int]$AppPid, [string]$Label, [int]$MaxSeconds = 300, [int]$LogicalProcessors = 16, [string]$DriverContainer = '')
$perf = Join-Path (Get-Item $PSScriptRoot).Parent.FullName 'target/perf'
$csv = Join-Path $perf "$Label-resources.csv"
$previous = @{}
$started = Get-Date
while (((Get-Date) - $started).TotalSeconds -lt $MaxSeconds) {
    $now = Get-Date
    $elapsed = if ($previous.ContainsKey('time')) { ($now - $previous.time).TotalSeconds } else { 5 }
    $previous.time = $now
    $app = Get-Process -Id $AppPid -ErrorAction SilentlyContinue
    $drivers = @(Get-Process node,k6,java -ErrorAction SilentlyContinue | Where-Object Id -NE $AppPid)
    $appCpu = 0.0; $mysqlCpu = 0.0; $driverCpu = if ($DriverContainer) { $null } else { 0.0 }
    # 系统服务进程的 CPU 属性可能无权读取，PDH 计数器可覆盖全部 mysqld 实例
    $mysqlSamples = @(Get-Counter '\Process(mysqld*)\% Processor Time' -ErrorAction SilentlyContinue)
    if ($mysqlSamples) {
        $mysqlCpu = ($mysqlSamples.CounterSamples | Measure-Object CookedValue -Sum).Sum / $LogicalProcessors
    }
    if ($app) {
        if ($previous.ContainsKey('app')) { $appCpu = [Math]::Max(0, ($app.CPU - $previous.app) / $elapsed / $LogicalProcessors * 100) }
        $previous.app = $app.CPU
    }
    if ($DriverContainer) {
        $containerCpu = docker stats $DriverContainer --no-stream --format '{{.CPUPerc}}' 2>$null
        if ($containerCpu -match '([\d.]+)%') { $driverCpu = [double]$Matches[1] / $LogicalProcessors }
    } else {
        $driverTotal = ($drivers | Measure-Object CPU -Sum).Sum
        if ($null -ne $driverTotal) {
            if ($previous.ContainsKey('driver')) { $driverCpu = [Math]::Max(0, ($driverTotal - $previous.driver) / $elapsed / $LogicalProcessors * 100) }
            $previous.driver = $driverTotal
        }
    }
    $active = $null; $pending = $null
    try { $active = (Invoke-RestMethod 'http://127.0.0.1:8080/actuator/metrics/hikaricp.connections.active' -TimeoutSec 2).measurements[0].value } catch {}
    try { $pending = (Invoke-RestMethod 'http://127.0.0.1:8080/actuator/metrics/hikaricp.connections.pending' -TimeoutSec 2).measurements[0].value } catch {}
    [pscustomobject]@{
        time = $now.ToString('o'); totalCpuPct = (Get-CimInstance Win32_Processor | Measure-Object LoadPercentage -Average).Average
        appCpuPct = $appCpu; mysqldCpuPct = $mysqlCpu; driverCpuPct = $driverCpu
        appWsMB = if ($app) { $app.WorkingSet64 / 1MB } else { $null }
        hikariActive = $active; hikariPending = $pending
    } | Export-Csv -LiteralPath $csv -Append -NoTypeInformation -Encoding utf8
    Start-Sleep -Seconds 5
}
