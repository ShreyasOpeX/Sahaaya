#!/usr/bin/env pwsh
# Cross-replica same-key contention and last-unit competition verification

param([string]$NginxUrl = "http://localhost:8080")

$ErrorActionPreference = "Stop"
Write-Host "=== Cross-Replica Verification ===" -ForegroundColor Cyan

# Provision fixture
$skuId = [long](Get-Random -Minimum 9000000000000 -Maximum 9999999999999)
$nodeId = $skuId
$provisionSql = "INSERT INTO sku (id, code, name, price_minor_units) VALUES ($skuId, 'xr-sku-$skuId', 'Cross Replica SKU', 100); " +
"INSERT INTO fulfilment_node (id, code, name, type, latitude, longitude) VALUES ($nodeId, 'xr-node-$nodeId', 'Cross Replica Node', 'WAREHOUSE', 0, 0); " +
"INSERT INTO inventory (sku_id, node_id, initial_quantity, available_quantity, reserved_quantity, sold_quantity, safety_stock) VALUES ($skuId, $nodeId, 10, 10, 0, 0, 1);"
docker exec sahaaya-postgres-1 psql -U sahaaya -d sahaaya -c $provisionSql | Out-Null
Write-Host "Provisioned SKU $skuId with 9 available units (1 safety stock)" -ForegroundColor Green

# Test 1: Same-key reservation contention
Write-Host "`nTest 1: Same-key reservation across replicas" -ForegroundColor Yellow
$resKey = "xr-res-$(New-Guid)"
$resBody = @{ lines = @(@{ skuId = $skuId; quantity = 5 }) } | ConvertTo-Json -Compress
$resHeaders = @{ "Content-Type" = "application/json"; "Idempotency-Key" = $resKey }

$job1 = Start-Job -ScriptBlock {
    param($url, $headers, $body)
    Invoke-WebRequest -Uri "$url/reservations" -Method POST -Headers $headers -Body $body -UseBasicParsing
} -ArgumentList $NginxUrl, $resHeaders, $resBody

$job2 = Start-Job -ScriptBlock {
    param($url, $headers, $body)
    Invoke-WebRequest -Uri "$url/reservations" -Method POST -Headers $headers -Body $body -UseBasicParsing
} -ArgumentList $NginxUrl, $resHeaders, $resBody

$results = Wait-Job $job1, $job2 | Receive-Job
$results | ForEach-Object { 
    if ($_.StatusCode -eq 201) {
        $res = $_.Content | ConvertFrom-Json
        Write-Host "  Reservation: $($res.reservationId), Status: $($res.status)" -ForegroundColor Cyan
    }
}

$uniqueReservations = ($results | ForEach-Object { ($_.Content | ConvertFrom-Json).reservationId } | Select-Object -Unique).Count
Write-Host "Unique reservations created: $uniqueReservations (expected: 1)" -ForegroundColor $(if ($uniqueReservations -eq 1) {"Green"} else {"Red"})

# Test 2: Last-unit race
Write-Host "`nTest 2: Last-unit competition" -ForegroundColor Yellow
$jobs = @()
for ($i = 1; $i -le 3; $i++) {
    $key = "xr-last-$i-$(New-Guid)"
    $headers = @{ "Content-Type" = "application/json"; "Idempotency-Key" = $key }
    $jobs += Start-Job -ScriptBlock {
        param($url, $headers, $body)
        try {
            Invoke-WebRequest -Uri "$url/reservations" -Method POST -Headers $headers -Body $body -UseBasicParsing
        } catch {
            $_.Exception.Response
        }
    } -ArgumentList $NginxUrl, $headers, (@{ lines = @(@{ skuId = $skuId; quantity = 3 }) } | ConvertTo-Json -Compress)
}

$raceResults = Wait-Job $jobs | Receive-Job
$successCount = 0
$rejectedCount = 0
$raceResults | ForEach-Object {
    if ($_.StatusCode.value__ -eq 201) {
        $successCount++
        Write-Host "  Request succeeded" -ForegroundColor Green
    } elseif ($_.StatusCode.value__ -eq 409) {
        $rejectedCount++
        Write-Host "  Request rejected (OUT_OF_STOCK)" -ForegroundColor Yellow
    }
}
Write-Host "Succeeded: $successCount, Rejected: $rejectedCount (expected: 1-2 success, rest rejected)" -ForegroundColor Cyan

# Test 3: Same-key checkout contention
Write-Host "`nTest 3: Same-key checkout across replicas" -ForegroundColor Yellow
$checkoutKey = "xr-checkout-$(New-Guid)"
$resKey3 = "xr-res3-$(New-Guid)"
$resHeaders3 = @{ "Content-Type" = "application/json"; "Idempotency-Key" = $resKey3 }
try {
    $res3Response = Invoke-WebRequest -Uri "$NginxUrl/reservations" -Method POST -Headers $resHeaders3 -Body $resBody -UseBasicParsing
    $res3 = $res3Response.Content | ConvertFrom-Json
} catch {
    Write-Host "Could not create reservation for checkout test (stock exhausted)" -ForegroundColor Yellow
    $res3 = $null
}

if ($res3) {
    $checkoutBody = @{
        reservationId = $res3.reservationId
        destination = @{ latitude = 12.9716; longitude = 77.5946 }
    } | ConvertTo-Json -Compress
    $checkoutHeaders = @{ "Content-Type" = "application/json"; "Idempotency-Key" = $checkoutKey }

    $cjob1 = Start-Job -ScriptBlock {
        param($url, $headers, $body)
        try {
            Invoke-WebRequest -Uri "$url/checkout" -Method POST -Headers $headers -Body $body -UseBasicParsing
        } catch { $_.Exception.Response }
    } -ArgumentList $NginxUrl, $checkoutHeaders, $checkoutBody

    $cjob2 = Start-Job -ScriptBlock {
        param($url, $headers, $body)
        try {
            Invoke-WebRequest -Uri "$url/checkout" -Method POST -Headers $headers -Body $body -UseBasicParsing
        } catch { $_.Exception.Response }
    } -ArgumentList $NginxUrl, $checkoutHeaders, $checkoutBody

    $checkoutResults = Wait-Job $cjob1, $cjob2 | Receive-Job
    $terminalCount = 0
    $pendingCount = 0
    $orderId = $null
    $checkoutResults | ForEach-Object {
        $status = if ($_.StatusCode.value__) { $_.StatusCode.value__ } else { $_.StatusCode }
        if ($status -eq 201 -or $status -eq 402) {
            $terminalCount++
            $content = $_.Content | ConvertFrom-Json
            $orderId = $content.orderId
            Write-Host "  Terminal response: $status, Order: $orderId" -ForegroundColor Green
        } elseif ($status -eq 503) {
            $pendingCount++
            Write-Host "  Pending response: 503" -ForegroundColor Yellow
        }
    }
    Write-Host "Terminal: $terminalCount, Pending: $pendingCount (expected: 1-2 terminal, rest pending)" -ForegroundColor Cyan
} else {
    Write-Host "Checkout test skipped (insufficient stock)" -ForegroundColor Yellow
    $orderId = $null
}

# Verify allocation explanation if order confirmed
if ($orderId) {
    Write-Host "`nTest 4: Allocation explanation API" -ForegroundColor Yellow
    Start-Sleep -Seconds 2
    try {
        $explanationResponse = Invoke-WebRequest -Uri "$NginxUrl/orders/$orderId/allocation/explanation" -Method GET -UseBasicParsing
        $explanation = $explanationResponse.Content | ConvertFrom-Json
        Write-Host "  Shipment count: $($explanation.shipmentCount)" -ForegroundColor Cyan
        Write-Host "  Strategy: $($explanation.planning.strategy)" -ForegroundColor Cyan
        Write-Host "  Explanation API functional: YES" -ForegroundColor Green
    } catch {
        Write-Host "  Explanation API error: $($_.Exception.Message)" -ForegroundColor Red
    }
}

# Cleanup
Write-Host "`nCleaning up..." -ForegroundColor Yellow
$cleanupSql = "DELETE FROM order_line WHERE order_id IN (SELECT id FROM customer_order WHERE reservation_id IN (SELECT id FROM reservation WHERE id IN (SELECT reservation_id FROM reservation_line WHERE sku_id = $skuId))); " +
"DELETE FROM checkout_saga WHERE reservation_id IN (SELECT id FROM reservation WHERE id IN (SELECT reservation_id FROM reservation_line WHERE sku_id = $skuId)); " +
"DELETE FROM customer_order WHERE reservation_id IN (SELECT id FROM reservation WHERE id IN (SELECT reservation_id FROM reservation_line WHERE sku_id = $skuId)); " +
"DELETE FROM idempotency_record WHERE idempotency_key LIKE 'xr-%'; " +
"DELETE FROM reservation_line WHERE sku_id = $skuId; " +
"DELETE FROM reservation WHERE id NOT IN (SELECT reservation_id FROM reservation_line); " +
"DELETE FROM inventory WHERE sku_id = $skuId; " +
"DELETE FROM fulfilment_node WHERE id = $nodeId; " +
"DELETE FROM sku WHERE id = $skuId;"
docker exec sahaaya-postgres-1 psql -U sahaaya -d sahaaya -c $cleanupSql | Out-Null
Write-Host "Cleanup complete" -ForegroundColor Green

Write-Host "`n=== Cross-Replica Verification Complete ===" -ForegroundColor Cyan
