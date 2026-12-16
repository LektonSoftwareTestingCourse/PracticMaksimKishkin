param(
    [int]$Tps = 10,
    [int]$WarmupSeconds = 90,
    [int]$MeasureSeconds = 360,
    [string]$Gateway = "http://localhost:8080",
    [string]$Simulator = "http://localhost:8085",
    [string]$Prometheus = "http://localhost:9090",
    [string]$Output = "docs/practice-8/load-results.json"
)

$ErrorActionPreference = "Stop"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

function Get-NowMs {
    return [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
}

function Invoke-PromQuery {
    param([string]$Query, [long]$TimeSeconds)
    $encoded = [uri]::EscapeDataString($Query)
    $uri = "$Prometheus/api/v1/query?query=$encoded&time=$TimeSeconds"
    $response = Invoke-RestMethod -Uri $uri -Method Get
    if ($response.status -ne "success") {
        throw "Prometheus query failed: $Query"
    }
    return $response.data.result
}

function Get-PromScalar {
    param([string]$Query, [long]$TimeSeconds)
    $result = Invoke-PromQuery -Query $Query -TimeSeconds $TimeSeconds
    if ($result.Count -eq 0) {
        return $null
    }
    return [double]$result[0].value[1]
}

function Get-Percentile {
    param([double[]]$Values, [double]$Percentile)
    if ($Values.Count -eq 0) {
        return $null
    }
    $sorted = $Values | Sort-Object
    $index = [Math]::Ceiling($Percentile * $sorted.Count) - 1
    if ($index -lt 0) {
        $index = 0
    }
    return [double]$sorted[$index]
}

Write-Host "Loading active cards pool..."
$cardsResponse = Invoke-RestMethod -Uri "$Gateway/api/cards?status=ACTIVE&limit=100" -Method Get
$pans = @($cardsResponse.cards | ForEach-Object { $_.pan })
if ($pans.Count -lt 50) {
    throw "Expected at least 50 ACTIVE cards in the pool, found $($pans.Count)"
}

$windowSeconds = $MeasureSeconds
$w = "${windowSeconds}s"

Write-Host "Starting continuous load: tps=$Tps, transactionType=NORMAL"
$startBody = @{ tps = $Tps; transactionType = "NORMAL" } | ConvertTo-Json -Compress
Invoke-RestMethod -Method Post -Uri "$Simulator/api/simulator/terminal/start-continuous" -ContentType "application/json" -Body $startBody | Out-Null
$warmupStartMs = Get-NowMs
Start-Sleep -Seconds $WarmupSeconds

$measureStartMs = Get-NowMs
$measureEndMs = $measureStartMs + ($MeasureSeconds * 1000)
$nextProbeMs = $measureStartMs
$probeIndex = 0
$probeLatencies = New-Object System.Collections.Generic.List[double]
$probeStatuses = @{}
$probeErrors = 0

Write-Host "Measurement phase started at $([DateTimeOffset]::FromUnixTimeMilliseconds($measureStartMs).ToString('o'))"
while ((Get-NowMs) -lt $measureEndMs) {
    $nowMs = Get-NowMs
    if (($nowMs -ge $nextProbeMs) -and (($measureEndMs - $nowMs) -gt 2000)) {
        $pan = $pans[$probeIndex % $pans.Count]
        $stan = "{0:D6}" -f (Get-Random -Minimum 100000 -Maximum 999999)
        $body = @{
            mti                  = "0100"
            stan                 = $stan
            pan                  = $pan
            processingCode       = "000000"
            amount               = 15000
            currencyCode         = "643"
            transmissionDateTime = (Get-Date).ToUniversalTime().ToString("o")
            terminalId           = "PROBE001"
            terminalType         = "POS"
            merchantId           = "PROBEMERCH0001"
            mcc                  = "5411"
            acquirerId           = "ACQ001"
        } | ConvertTo-Json -Compress

        $stopwatch = [System.Diagnostics.Stopwatch]::StartNew()
        try {
            $response = Invoke-RestMethod -Method Post -Uri "$Gateway/api/transactions" -ContentType "application/json" -Body $body -TimeoutSec 15
            $stopwatch.Stop()
            $probeLatencies.Add($stopwatch.Elapsed.TotalSeconds)
            $code = [string]$response.responseCode
            if ($probeStatuses.ContainsKey($code)) {
                $probeStatuses[$code]++
            } else {
                $probeStatuses[$code] = 1
            }
        } catch {
            $stopwatch.Stop()
            $probeErrors++
            $probeLatencies.Add($stopwatch.Elapsed.TotalSeconds)
        }
        $probeIndex++
        $nextProbeMs = $nowMs + 10000
    }
    Start-Sleep -Milliseconds 200
}

$measureEndMs = Get-NowMs
Write-Host "Measurement phase ended, stopping continuous load..."

try {
    Invoke-RestMethod -Method Post -Uri "$Simulator/api/simulator/terminal/stop" | Out-Null
} catch {
    Write-Warning "Stop call failed: $($_.Exception.Message)"
}

# Даём очереди и логгеру догнать хвост перед проверкой асинхронного следа.
Start-Sleep -Seconds 20
$drainEndMs = Get-NowMs
$endSeconds = [long][Math]::Floor($measureEndMs / 1000)

$txWindowQuery = 'sum(rate(http_server_requests_seconds_count{application="gateway",uri="UNKNOWN"}[__W__]))'.Replace('__W__', $w)
$txCountQuery = 'sum(increase(http_server_requests_seconds_count{application="gateway",uri="UNKNOWN"}[__W__]))'.Replace('__W__', $w)
$p50Query = 'histogram_quantile(0.50, sum(rate(http_server_requests_seconds_bucket{application="gateway",uri="UNKNOWN"}[__W__])) by (le))'.Replace('__W__', $w)
$p95Query = 'histogram_quantile(0.95, sum(rate(http_server_requests_seconds_bucket{application="gateway",uri="UNKNOWN"}[__W__])) by (le))'.Replace('__W__', $w)
$p99Query = 'histogram_quantile(0.99, sum(rate(http_server_requests_seconds_bucket{application="gateway",uri="UNKNOWN"}[__W__])) by (le))'.Replace('__W__', $w)
$errorRateQuery = '100 * sum(rate(http_server_requests_seconds_count{application="gateway",uri="UNKNOWN",status=~"5.."}[__W__])) / clamp_min(sum(rate(http_server_requests_seconds_count{application="gateway",uri="UNKNOWN"}[__W__])), 0.001)'.Replace('__W__', $w)
$globalP95Query = 'histogram_quantile(0.95, sum(rate(http_server_requests_seconds_bucket[__W__])) by (le))'.Replace('__W__', $w)
$rabbitReadyQuery = 'max_over_time(rabbitmq_queue_messages_ready{queue="transaction-log"}[__W__])'.Replace('__W__', $w)
$rabbitUnackedQuery = 'max_over_time(rabbitmq_queue_messages_unacked{queue="transaction-log"}[__W__])'.Replace('__W__', $w)
$rabbitPublishedQuery = 'sum(rate(rabbitmq_queue_messages_published_total[__W__]))'.Replace('__W__', $w)
$rabbitDeliveredQuery = 'sum(rate(rabbitmq_global_messages_delivered_total[__W__]))'.Replace('__W__', $w)
$gatewayCpuQuery = 'max_over_time(process_cpu_usage{application="gateway"}[__W__])'.Replace('__W__', $w)
$simulatorCpuQuery = 'max_over_time(process_cpu_usage{application="terminal-simulator"}[__W__])'.Replace('__W__', $w)
$loggerCpuQuery = 'max_over_time(process_cpu_usage{application="transaction-logger"}[__W__])'.Replace('__W__', $w)

$metrics = [ordered]@{
    actualTps             = Get-PromScalar -Query $txWindowQuery -TimeSeconds $endSeconds
    gatewayTransactions   = Get-PromScalar -Query $txCountQuery -TimeSeconds $endSeconds
    gatewayP50Seconds     = Get-PromScalar -Query $p50Query -TimeSeconds $endSeconds
    gatewayP95Seconds     = Get-PromScalar -Query $p95Query -TimeSeconds $endSeconds
    gatewayP99Seconds     = Get-PromScalar -Query $p99Query -TimeSeconds $endSeconds
    gatewayHttp5xxPercent = Get-PromScalar -Query $errorRateQuery -TimeSeconds $endSeconds
    globalP95Seconds      = Get-PromScalar -Query $globalP95Query -TimeSeconds $endSeconds
    rabbitReadyMax        = Get-PromScalar -Query $rabbitReadyQuery -TimeSeconds $endSeconds
    rabbitReadyAtEnd      = Get-PromScalar -Query 'rabbitmq_queue_messages_ready{queue="transaction-log"}' -TimeSeconds $endSeconds
    rabbitUnackedMax      = Get-PromScalar -Query $rabbitUnackedQuery -TimeSeconds $endSeconds
    rabbitPublishedRate   = Get-PromScalar -Query $rabbitPublishedQuery -TimeSeconds $endSeconds
    rabbitDeliveredRate   = Get-PromScalar -Query $rabbitDeliveredQuery -TimeSeconds $endSeconds
    gatewayCpuMax         = Get-PromScalar -Query $gatewayCpuQuery -TimeSeconds $endSeconds
    gatewayCpuAtEnd       = Get-PromScalar -Query 'process_cpu_usage{application="gateway"}' -TimeSeconds $endSeconds
    simulatorCpuMax       = Get-PromScalar -Query $simulatorCpuQuery -TimeSeconds $endSeconds
    loggerCpuMax          = Get-PromScalar -Query $loggerCpuQuery -TimeSeconds $endSeconds
}

$dbQuery = "SELECT count(*) AS total, count(*) FILTER (WHERE status = 'DECLINED') AS declined, " +
    "coalesce(percentile_cont(0.95) WITHIN GROUP (ORDER BY processing_time_ms), 0) AS p95_processing_ms, " +
    "coalesce(percentile_cont(0.50) WITHIN GROUP (ORDER BY processing_time_ms), 0) AS p50_processing_ms " +
    "FROM transactions WHERE created_at >= to_timestamp($($measureStartMs / 1000.0)) " +
    "AND created_at <= to_timestamp($($measureEndMs / 1000.0 + 20));"
$dbLine = (& docker exec smp-postgres psql -U smp_user -d smp_db -t -A -F "," -c $dbQuery 2>&1 | Out-String).Trim()
$dbParts = $dbLine -split ","
$loggerTotalQuery = "SELECT count(*) || ',' || count(*) FILTER (WHERE status = 'DECLINED') FROM transactions;"
$loggerTotalLine = (& docker exec smp-postgres psql -U smp_user -d smp_db -t -A -F "," -c $loggerTotalQuery 2>&1 | Out-String).Trim()
$loggerTotalParts = $loggerTotalLine -split ","

$clientP95 = Get-Percentile -Values $probeLatencies.ToArray() -Percentile 0.95
$clientP50 = Get-Percentile -Values $probeLatencies.ToArray() -Percentile 0.50
$clientP99 = Get-Percentile -Values $probeLatencies.ToArray() -Percentile 0.99

$result = [ordered]@{
    runProfile = [ordered]@{
        dateUtc             = [DateTimeOffset]::UtcNow.ToString("o")
        tpsTarget           = $Tps
        warmupSeconds       = $WarmupSeconds
        measurementSeconds  = $MeasureSeconds
        warmupStartUtc      = [DateTimeOffset]::FromUnixTimeMilliseconds($warmupStartMs).ToString("o")
        measurementStartUtc = [DateTimeOffset]::FromUnixTimeMilliseconds($measureStartMs).ToString("o")
        measurementEndUtc   = [DateTimeOffset]::FromUnixTimeMilliseconds($measureEndMs).ToString("o")
        drainEndUtc         = [DateTimeOffset]::FromUnixTimeMilliseconds($drainEndMs).ToString("o")
        transactionType     = "NORMAL"
        cardsPoolSize       = $pans.Count
        gateway             = $Gateway
        simulator           = $Simulator
        prometheus          = $Prometheus
    }
    prometheus = $metrics
    clientProbe = [ordered]@{
        samples     = $probeLatencies.Count
        p50Seconds  = $clientP50
        p95Seconds  = $clientP95
        p99Seconds  = $clientP99
        statusCodes = $probeStatuses
        httpErrors  = $probeErrors
    }
    loggerDatabase = [ordered]@{
        measurementWindowTotal           = [int]$dbParts[0]
        measurementWindowDeclined        = [int]$dbParts[1]
        measurementWindowP50ProcessingMs = [double]$dbParts[2]
        measurementWindowP95ProcessingMs = [double]$dbParts[3]
        measurementWindowErrorRatePercent = if ([int]$dbParts[0] -gt 0) { 100.0 * [int]$dbParts[1] / [int]$dbParts[0] } else { 0 }
        allRunsTotal                     = [int]$loggerTotalParts[0]
        allRunsDeclined                  = [int]$loggerTotalParts[1]
    }
}

$outputDir = Split-Path -Parent $Output
if ($outputDir -and !(Test-Path $outputDir)) {
    New-Item -ItemType Directory -Path $outputDir | Out-Null
}
$result | ConvertTo-Json -Depth 8 | Set-Content -Path $Output -Encoding UTF8
Write-Host "Load smoke finished. Results saved to $Output"
$result | ConvertTo-Json -Depth 8
