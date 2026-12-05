#!/usr/bin/env pwsh
#
# Chaos recovery verification script
# Kills one replica during checkout and verifies the surviving replica completes the workflow

param(
    [string]$NginxUrl = "http://localhost:8080",
    [string]$Target = "inventory-service-1-1"
)

$ErrorActionPreference = "Stop"

Write-Host "=== Sahaaya Chaos Recovery Verification ===" -ForegroundColor Cyan
Write-Host

# Check deployment
Write-Host "Checking deployment..." -ForegroundColor Yellow
$containers = docker compose ps --format json | ConvertFrom-Json
if ($containers.Count -lt 5) {
    Write-Error "Expected 5 containers, found $($containers.Count). Run 'docker compose up -d --wait' first."
}
Write-Host "Found $($containers.Count) containers" -ForegroundColor Green

# Provision test fixture
Write-Host "`nProvisioning test fixture..." -ForegroundColor Yellow
$skuId = [long](Get-Random -Minimum 9000000000000 -Maximum 9999999999999)
$nodeId = $skuId

$provisionSql = "INSERT INTO sku (id, code, name, price_minor_units) VALUES ($skuId, 'chaos-sku-$skuId', 'Chaos Test SKU', 100); " +
"INSERT INTO fulfilment_node (id, code, name, type, latitude, longitude) VALUES ($nodeId, 'chaos-node-$nodeId', 'Chaos Test Node', 'WAREHOUSE', 0, 0); " +
"INSERT INTO inventory (sku_id, node_id, initial_quantity, available_quantity, reserved_quantity, sold_quantity, safety_stock) VALUES ($skuId, $nodeId, 10, 10, 0, 0, 0);"

docker exec sahaaya-postgres-1 psql -U sahaaya -d sahaaya -c $provisionSql | Out-Null

Write-Host "Created SKU $skuId at node $nodeId with 10 units" -ForegroundColor Green

# Create reservation
Write-Host "`nCreating reservation..." -ForegroundColor Yellow
$resKey = "chaos-$(New-Guid)"
$resBody = @{
    lines = @(
        @{ skuId = $skuId; quantity = 5 }
    )
} | ConvertTo-Json -Compress

$resHeaders = @{
    "Content-Type" = "application/json"
    "Idempotency-Key" = $resKey
}

$resResponse = Invoke-WebRequest -Uri "$NginxUrl/reservations" -Method POST -Headers $resHeaders -Body $resBody -UseBasicParsing
if ($resResponse.StatusCode -ne 201) {
    Write-Error "Reservation failed with status $($resResponse.StatusCode)"
}

$reservation = $resResponse.Content | ConvertFrom-Json
$reservationId = $reservation.reservationId
Write-Host "Created reservation $reservationId" -ForegroundColor Green

# Start checkout
Write-Host "`nStarting checkout..." -ForegroundColor Yellow
$checkoutKey = "chaos-checkout-$(New-Guid)"
$checkoutBody = @{
    reservationId = $reservationId
    destination = @{
        latitude = 12.9716
        longitude = 77.5946
    }
} | ConvertTo-Json -Compress

$checkoutHeaders = @{
    "Content-Type" = "application/json"
    "Idempotency-Key" = $checkoutKey
}

# Submit checkout (may return 503 pending)
try {
    $checkoutResponse = Invoke-WebRequest -Uri "$NginxUrl/checkout" -Method POST -Headers $checkoutHeaders -Body $checkoutBody -UseBasicParsing
    Write-Host "Initial checkout response: $($checkoutResponse.StatusCode)" -ForegroundColor Cyan
} catch {
    $checkoutResponse = $_.Exception.Response
    Write-Host "Initial checkout response: $($checkoutResponse.StatusCode.value__)" -ForegroundColor Cyan
}

# Wait briefly for saga to reach PAYMENT_PENDING or PAYMENT_UNKNOWN
Start-Sleep -Seconds 1

# Kill the target replica
Write-Host "`nKilling replica $Target..." -ForegroundColor Red
$containerName = "sahaaya-$Target"
docker kill $containerName | Out-Null
Write-Host "Killed $containerName" -ForegroundColor Green

# Wait for recovery
Write-Host "`nWaiting for surviving replica to recover the saga..." -ForegroundColor Yellow
$maxWait = 30
$waited = 0
$orderId = $null

while ($waited -lt $maxWait) {
    Start-Sleep -Seconds 1
    $waited++
    
    # Retry checkout with same key
    try {
        $retryResponse = Invoke-WebRequest -Uri "$NginxUrl/checkout" -Method POST -Headers $checkoutHeaders -Body $checkoutBody -UseBasicParsing
        $statusCode = $retryResponse.StatusCode
    } catch {
        $retryResponse = $_.Exception.Response
        if ($null -eq $retryResponse) { Write-Host "!" -NoNewline; continue }
        $statusCode = $retryResponse.StatusCode.value__
    }
    
    if ($statusCode -eq 201) {
        $orderResult = $retryResponse.Content | ConvertFrom-Json
        $orderId = $orderResult.orderId
        Write-Host "Order $orderId confirmed after ${waited}s" -ForegroundColor Green
        break
    } elseif ($statusCode -eq 402) {
        Write-Host "Payment declined" -ForegroundColor Yellow
        break
    } elseif ($statusCode -eq 503) {
        # Still pending
        Write-Host "." -NoNewline
    } else {
        Write-Host "`nUnexpected status: $statusCode" -ForegroundColor Yellow
    }
}

Write-Host

if ($null -eq $orderId) {
    Write-Host "Order not confirmed within ${maxWait}s. Check saga state manually." -ForegroundColor Yellow
} else {
    # Verify order
    $orderResponse = Invoke-WebRequest -Uri "$NginxUrl/orders/$orderId" -Method GET -UseBasicParsing
    $order = $orderResponse.Content | ConvertFrom-Json
    Write-Host "Order status: $($order.status), Payment status: $($order.paymentStatus)" -ForegroundColor Cyan
}

# Check inventory conservation
Write-Host "`nChecking inventory conservation..." -ForegroundColor Yellow
$inventoryCheck = docker exec sahaaya-postgres-1 psql -U sahaaya -d sahaaya -t -c "SELECT initial_quantity, available_quantity, reserved_quantity, sold_quantity, initial_quantity = available_quantity + reserved_quantity + sold_quantity AS conserved FROM inventory WHERE sku_id = $skuId AND node_id = $nodeId;"

Write-Host $inventoryCheck
if ($inventoryCheck -match " t") {
    Write-Host "Conservation check passed" -ForegroundColor Green
} else {
    Write-Host "Conservation check FAILED" -ForegroundColor Red
}

# Cleanup
Write-Host "`nCleaning up test fixture..." -ForegroundColor Yellow
$cleanupSql = "DELETE FROM idempotency_record WHERE idempotency_key IN ('$resKey', '$checkoutKey'); " +
"DELETE FROM order_line WHERE order_id IN (SELECT id FROM customer_order WHERE reservation_id IN (SELECT id FROM reservation WHERE id IN (SELECT reservation_id FROM reservation_line WHERE sku_id = $skuId))); " +
"DELETE FROM checkout_saga WHERE reservation_id IN (SELECT id FROM reservation WHERE id IN (SELECT reservation_id FROM reservation_line WHERE sku_id = $skuId)); " +
"DELETE FROM customer_order WHERE reservation_id IN (SELECT id FROM reservation WHERE id IN (SELECT reservation_id FROM reservation_line WHERE sku_id = $skuId)); " +
"DELETE FROM reservation_line WHERE sku_id = $skuId; " +
"DELETE FROM reservation WHERE id IN (SELECT reservation_id FROM reservation_line WHERE sku_id = $skuId); " +
"DELETE FROM inventory WHERE sku_id = $skuId AND node_id = $nodeId; " +
"DELETE FROM fulfilment_node WHERE id = $nodeId; " +
"DELETE FROM sku WHERE id = $skuId;"

docker exec sahaaya-postgres-1 psql -U sahaaya -d sahaaya -c $cleanupSql | Out-Null

Write-Host "Cleanup complete" -ForegroundColor Green

# Restart the killed replica
Write-Host "`nRestarting killed replica..." -ForegroundColor Yellow
docker compose up -d --wait | Out-Null
Write-Host "All replicas running" -ForegroundColor Green

Write-Host "`n=== Chaos Recovery Verification Complete ===" -ForegroundColor Cyan
