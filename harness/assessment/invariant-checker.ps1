#!/usr/bin/env pwsh
# Independent PostgreSQL and Payment Provider Invariant Checker

$ErrorActionPreference = "Stop"
$violations = 0

Write-Host "=== Sahaaya Invariant Checker ===" -ForegroundColor Cyan

function Check-Invariant {
    param([string]$Name, [scriptblock]$Query, [string]$Expected = "0")
    Write-Host "`nChecking: $Name" -ForegroundColor Yellow
    $result = & $Query
    $resultTrimmed = $result.Trim()
    Write-Host "  Result: $resultTrimmed" -ForegroundColor Cyan
    
    if ($resultTrimmed -ne $Expected) {
        Write-Host "  VIOLATION: Expected $Expected" -ForegroundColor Red
        $script:violations++
        return $false
    } else {
        Write-Host "  PASS" -ForegroundColor Green
        return $true
    }
}

# Stock conservation
Check-Invariant "Stock Conservation" {
    docker exec sahaaya-postgres-1 psql -U sahaaya -d sahaaya -t -c @"
SELECT COUNT(*) FROM inventory 
WHERE initial_quantity != available_quantity + reserved_quantity + sold_quantity;
"@
}

# Non-negative counters
Check-Invariant "Non-Negative Available" {
    docker exec sahaaya-postgres-1 psql -U sahaaya -d sahaaya -t -c "SELECT COUNT(*) FROM inventory WHERE available_quantity < 0;"
}

Check-Invariant "Non-Negative Reserved" {
    docker exec sahaaya-postgres-1 psql -U sahaaya -d sahaaya -t -c "SELECT COUNT(*) FROM inventory WHERE reserved_quantity < 0;"
}

Check-Invariant "Non-Negative Sold" {
    docker exec sahaaya-postgres-1 psql -U sahaaya -d sahaaya -t -c "SELECT COUNT(*) FROM inventory WHERE sold_quantity < 0;"
}

# Safety stock protection
Check-Invariant "Safety Stock Protection" {
    docker exec sahaaya-postgres-1 psql -U sahaaya -d sahaaya -t -c "SELECT COUNT(*) FROM inventory WHERE available_quantity < safety_stock;"
}

# Active reservation ownership matches reserved counter
Check-Invariant "HELD Reservation Ownership" {
    docker exec sahaaya-postgres-1 psql -U sahaaya -d sahaaya -t -c @"
SELECT COUNT(*) FROM inventory i WHERE reserved_quantity != (
    SELECT COALESCE(SUM(l.quantity), 0) FROM reservation_line l
    JOIN reservation r ON r.id = l.reservation_id
    WHERE r.status IN ('HELD', 'CHECKOUT_IN_PROGRESS') 
    AND l.sku_id = i.sku_id AND l.node_id = i.node_id
);
"@
}

# Confirmed order lines match sold counter
Check-Invariant "Confirmed Order Quantities" {
    docker exec sahaaya-postgres-1 psql -U sahaaya -d sahaaya -t -c @"
SELECT COUNT(*) FROM inventory i WHERE sold_quantity != (
    SELECT COALESCE(SUM(ol.quantity), 0) FROM order_line ol
    JOIN customer_order o ON o.id = ol.order_id
    WHERE o.status = 'CONFIRMED' 
    AND ol.sku_id = i.sku_id AND ol.node_id = i.node_id
);
"@
}

# No leaked terminal reservation ownership
Check-Invariant "No EXPIRED/RELEASED Leaks" {
    docker exec sahaaya-postgres-1 psql -U sahaaya -d sahaaya -t -c @"
SELECT COUNT(*) FROM reservation_line l
JOIN reservation r ON r.id = l.reservation_id
WHERE r.status IN ('EXPIRED', 'RELEASED', 'CONFIRMED');
"@
} -Expected "Should be 0 for EXPIRED/RELEASED, any value for CONFIRMED"

# Confirmed orders have PAID payment
Check-Invariant "Confirmed Orders are PAID" {
    docker exec sahaaya-postgres-1 psql -U sahaaya -d sahaaya -t -c @"
SELECT COUNT(*) FROM customer_order o
JOIN checkout_saga s ON s.id = o.id
WHERE o.status = 'CONFIRMED' AND s.state != 'CONFIRMED';
"@
}

# No duplicate effective charges (from payment provider)
Write-Host "`nChecking: No Duplicate Charges (Payment Provider)" -ForegroundColor Yellow
$chargeCheck = docker exec sahaaya-mock-payment-service-1 python -c @"
import sqlite3
conn = sqlite3.connect('/data/provider.db')
cursor = conn.execute('SELECT operation_kind, operation_key, COUNT(*) cnt FROM operation_record WHERE status=\"APPROVED\" GROUP BY operation_kind, operation_key HAVING cnt > 1')
print(len(cursor.fetchall()))
"@
if ($chargeCheck.Trim() -eq "0") {
    Write-Host "  PASS" -ForegroundColor Green
} else {
    Write-Host "  VIOLATION: Found duplicate approved charges" -ForegroundColor Red
    $violations++
}

# No duplicate refunds
Write-Host "`nChecking: No Duplicate Refunds (Payment Provider)" -ForegroundColor Yellow
$refundCheck = docker exec sahaaya-mock-payment-service-1 python -c @"
import sqlite3
conn = sqlite3.connect('/data/provider.db')
cursor = conn.execute('SELECT original_charge_key, COUNT(*) cnt FROM operation_record WHERE operation_kind=\"REFUND\" AND status=\"REFUNDED\" GROUP BY original_charge_key HAVING cnt > 1')
print(len(cursor.fetchall()))
"@
if ($refundCheck.Trim() -eq "0") {
    Write-Host "  PASS" -ForegroundColor Green
} else {
    Write-Host "  VIOLATION: Found duplicate refunds for same charge" -ForegroundColor Red
    $violations++
}

# No abandoned IN_PROGRESS claims
Check-Invariant "No Abandoned Claims" {
    docker exec sahaaya-postgres-1 psql -U sahaaya -d sahaaya -t -c @"
SELECT COUNT(*) FROM idempotency_record 
WHERE execution_status = 'IN_PROGRESS' 
AND created_at < NOW() - INTERVAL '10 minutes';
"@
}

Write-Host "`n=== Invariant Check Summary ===" -ForegroundColor Cyan
if ($violations -eq 0) {
    Write-Host "ALL INVARIANTS PASSED" -ForegroundColor Green
    exit 0
} else {
    Write-Host "VIOLATIONS FOUND: $violations" -ForegroundColor Red
    exit 1
}
