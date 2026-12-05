#!/usr/bin/env pwsh
# Sahaaya Assessment Evaluation Harness
# Executes 5,000 concurrent checkout workflows with chaos injection

param(
    [int]$TotalWorkflows = 5000,
    [int]$MaxConcurrency = 50,
    [string]$NginxUrl = "http://localhost:8080",
    [switch]$SkipChaos
)

$ErrorActionPreference = "Stop"
Write-Host "=== Sahaaya Assessment Evaluation ===" -ForegroundColor Cyan
Write-Host "Target workflows: $TotalWorkflows" -ForegroundColor Yellow
Write-Host "Max concurrency: $MaxConcurrency" -ForegroundColor Yellow

# Load assessment data if needed
Write-Host "`nLoading assessment data..." -ForegroundColor Yellow
try {
    Get-Content harness/assessment/assessment-data.sql | docker exec -i sahaaya-postgres-1 psql -U sahaaya -d sahaaya 2>&1 | Out-Null
    Write-Host "Assessment data loaded" -ForegroundColor Green
} catch {
    Write-Host "Data already loaded or error (continuing)" -ForegroundColor Yellow
}

# Verify inventory
$inventoryCheck = docker exec sahaaya-postgres-1 psql -U sahaaya -d sahaaya -t -c "SELECT COUNT(*), SUM(available_quantity) FROM inventory WHERE sku_id BETWEEN 10001 AND 10050;"
Write-Host "Inventory positions: $inventoryCheck" -ForegroundColor Cyan

# Generate workload
Write-Host "`nGenerating $TotalWorkflows purchase workflows..." -ForegroundColor Yellow
$workloads = @()
$rng = New-Object System.Random(42)
for ($i = 0; $i -lt $TotalWorkflows; $i++) {
    $skuId = 10001 + $rng.Next(50)
    $qty = 1 + $rng.Next(3)  # 1-3 units
    $workloads += @{
        key = "eval-$i"
        cart = @{ lines = @(@{ skuId = $skuId; quantity = $qty }) } | ConvertTo-Json -Compress
    }
}
Write-Host "Generated $($workloads.Count) workflows" -ForegroundColor Green

# Execute concurrent reservations
Write-Host "`nExecuting reservations (concurrency: $MaxConcurrency)..." -ForegroundColor Yellow
$reservationResults = @{success=0; failed=0; keys=@()}
$startTime = Get-Date

$batches = [Math]::Ceiling($workloads.Count / $MaxConcurrency)
for ($b = 0; $b -lt $batches; $b++) {
    $start = $b * $MaxConcurrency
    $end = [Math]::Min(($b + 1) * $MaxConcurrency, $workloads.Count)
    $batch = $workloads[$start..($end-1)]
    
    $jobs = @()
    foreach ($wl in $batch) {
        $jobs += Start-Job -ScriptBlock {
            param($url, $key, $cart)
            $headers = @{ "Content-Type" = "application/json"; "Idempotency-Key" = $key }
            try {
                $response = Invoke-WebRequest -Uri "$url/reservations" -Method POST -Headers $headers -Body $cart -UseBasicParsing
                @{status=$response.StatusCode; resId=(($response.Content | ConvertFrom-Json).reservationId); key=$key}
            } catch {
                @{status=0; resId=$null; key=$key}
            }
        } -ArgumentList $NginxUrl, $wl.key, $wl.cart
    }
    
    $results = Wait-Job $jobs | Receive-Job
    $jobs | Remove-Job
    
    foreach ($r in $results) {
        if ($r.status -eq 201) {
            $reservationResults.success++
            $reservationResults.keys += @{key=$r.key; resId=$r.resId}
        } else {
            $reservationResults.failed++
        }
    }
    
    Write-Host "  Batch $($b+1) of $batches : $($reservationResults.success) success, $($reservationResults.failed) rejected" -ForegroundColor Cyan
}

$reservationTime = (Get-Date) - $startTime
Write-Host "Reservation phase: $($reservationResults.success) successful, $($reservationResults.failed) rejected in $($reservationTime.TotalSeconds)s" -ForegroundColor Green

# Execute checkouts on successful reservations
Write-Host "`nExecuting checkouts..." -ForegroundColor Yellow
$checkoutResults = @{success=0; declined=0; pending=0; failed=0}
$checkoutKeys = @()
$checkoutKeyMap = @{}
$destination = @{latitude=12.9716; longitude=77.5946}

$eligibleReservations = $reservationResults.keys | Where-Object { $_.resId } | Select-Object -First ([Math]::Min(1000, $reservationResults.keys.Count))
Write-Host "Attempting checkouts for $($eligibleReservations.Count) reservations" -ForegroundColor Yellow

$chaosInjected = $false
$checkoutBatches = [Math]::Ceiling($eligibleReservations.Count / $MaxConcurrency)
for ($b = 0; $b -lt $checkoutBatches; $b++) {
    # Inject chaos at 50% progress
    if (-not $SkipChaos -and -not $chaosInjected -and $b -eq [Math]::Floor($checkoutBatches / 2)) {
        Write-Host "`n!!! CHAOS: Killing replica inventory-service-1-1 !!!" -ForegroundColor Red
        docker kill sahaaya-inventory-service-1-1 | Out-Null
        $chaosInjected = $true
        Start-Sleep -Seconds 2
    }
    
    $start = $b * $MaxConcurrency
    $end = [Math]::Min(($b + 1) * $MaxConcurrency, $eligibleReservations.Count)
    $batch = $eligibleReservations[$start..($end-1)]
    
    $jobs = @()
    foreach ($res in $batch) {
        $checkoutKey = "checkout-$($res.key)"
        $checkoutKeys += $checkoutKey
        $checkoutKeyMap[$checkoutKey] = $res.resId
        $checkoutBody = @{reservationId=$res.resId; destination=$destination} | ConvertTo-Json -Compress
        
        $jobs += Start-Job -ScriptBlock {
            param($url, $key, $body)
            $headers = @{ "Content-Type" = "application/json"; "Idempotency-Key" = $key }
            try {
                $response = Invoke-WebRequest -Uri "$url/checkout" -Method POST -Headers $headers -Body $body -UseBasicParsing
                @{status=$response.StatusCode}
            } catch {
                $status = if ($_.Exception.Response) { $_.Exception.Response.StatusCode.value__ } else { 0 }
                @{status=$status}
            }
        } -ArgumentList $NginxUrl, $checkoutKey, $checkoutBody
    }
    
    $results = Wait-Job $jobs | Receive-Job
    $jobs | Remove-Job
    
    foreach ($r in $results) {
        switch ($r.status) {
            201 { $checkoutResults.success++ }
            402 { $checkoutResults.declined++ }
            503 { $checkoutResults.pending++ }
            default { $checkoutResults.failed++ }
        }
    }
    
    Write-Host "  Batch $($b+1) of $checkoutBatches : $($checkoutResults.success) confirmed, $($checkoutResults.declined) declined, $($checkoutResults.pending) pending" -ForegroundColor Cyan
}

$totalTime = (Get-Date) - $startTime
Write-Host "`nCheckout phase: $($checkoutResults.success) confirmed, $($checkoutResults.declined) declined, $($checkoutResults.pending) pending in $($totalTime.TotalSeconds)s" -ForegroundColor Green

# Wait for saga recovery
if ($chaosInjected) {
    Write-Host "`nWaiting 30s for saga recovery..." -ForegroundColor Yellow
    Start-Sleep -Seconds 30
}

# Replay 500 random keys
Write-Host "`nReplaying 500 random idempotency keys..." -ForegroundColor Yellow
$replayKeys = $checkoutKeys | Get-Random -Count ([Math]::Min(500, $checkoutKeys.Count))
$replayMatches = 0
$replayCache = @{}

foreach ($key in $replayKeys) {
    $headers = @{ "Content-Type" = "application/json"; "Idempotency-Key" = $key }
    $resId = $checkoutKeyMap[$key]
    $body = @{reservationId=$resId; destination=$destination} | ConvertTo-Json -Compress
    
    try {
        $r1 = Invoke-WebRequest -Uri "$NginxUrl/checkout" -Method POST -Headers $headers -Body $body -UseBasicParsing
        $r2 = Invoke-WebRequest -Uri "$NginxUrl/checkout" -Method POST -Headers $headers -Body $body -UseBasicParsing
        
        if ($r1.StatusCode -eq $r2.StatusCode -and $r1.Content -eq $r2.Content) {
            $replayMatches++
            $replayCache[$key] = @{status=$r1.StatusCode; body=$r1.Content}
        }
    } catch {
        # Key may have been cleaned up or terminal
    }
}

Write-Host "Replay verification: $replayMatches/$($replayKeys.Count) keys returned identical responses" -ForegroundColor Green

# Wait for 6-minute checkpoint
if ($chaosInjected) {
    Write-Host "`nWaiting for 6-minute checkpoint (5min TTL + 1min grace)..." -ForegroundColor Yellow
    Start-Sleep -Seconds 360
    
    # Check reserved inventory for assessment SKUs
    $reservedCheck = docker exec sahaaya-postgres-1 psql -U sahaaya -d sahaaya -t -c "SELECT SUM(reserved_quantity) FROM inventory WHERE sku_id BETWEEN 10001 AND 10050;"
    Write-Host "Reserved inventory at 6-minute checkpoint: $reservedCheck (expected: 0 or near-zero)" -ForegroundColor $(if ([int]$reservedCheck.Trim() -eq 0) {"Green"} else {"Yellow"})
}

# Restart killed replica
if ($chaosInjected) {
    Write-Host "`nRestarting killed replica..." -ForegroundColor Yellow
    docker compose up -d --wait | Out-Null
    Write-Host "All replicas running" -ForegroundColor Green
}

Write-Host "`n=== Evaluation Summary ===" -ForegroundColor Cyan
Write-Host "Total workflows attempted: $TotalWorkflows" -ForegroundColor White
Write-Host "Successful reservations: $($reservationResults.success)" -ForegroundColor White
Write-Host "Checkout attempts: $($eligibleReservations.Count)" -ForegroundColor White
Write-Host "Confirmed orders: $($checkoutResults.success)" -ForegroundColor White
Write-Host "Payment declined: $($checkoutResults.declined)" -ForegroundColor White
Write-Host "Pending/failed: $($checkoutResults.pending + $checkoutResults.failed)" -ForegroundColor White
Write-Host "Total execution time: $($totalTime.TotalSeconds)s" -ForegroundColor White
Write-Host "Chaos injection: $(if ($chaosInjected) {'YES'} else {'NO'})" -ForegroundColor White
Write-Host "Replay matches: $replayMatches/$($replayKeys.Count)" -ForegroundColor White

Write-Host "`n=== Evaluation Complete ===" -ForegroundColor Cyan
Write-Host "Run invariant checker: ./harness/assessment/invariant-checker.ps1" -ForegroundColor Yellow
