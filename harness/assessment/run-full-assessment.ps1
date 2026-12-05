#!/usr/bin/env pwsh
# Full 5000-workflow assessment with all verification steps
# Runs evaluation, captures results, verifies invariants

param(
    [string]$OutputDir = "..\..\docs\evaluation"
)

$ErrorActionPreference = "Continue"
$ProgressPreference = "SilentlyContinue"

Write-Host "=====================================" -ForegroundColor Cyan
Write-Host "    SAHAAYA FULL ASSESSMENT" -ForegroundColor Cyan
Write-Host "=====================================" -ForegroundColor Cyan
Write-Host ""

# Ensure output directory exists
New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null

# Step 1: Verify containers are healthy
Write-Host "[1/7] Verifying container health..." -ForegroundColor Yellow
$health = docker compose ps --format json | ConvertFrom-Json
$unhealthy = $health | Where-Object { $_.Health -ne "healthy" }
if ($unhealthy) {
    Write-Host "ERROR: Unhealthy containers detected:" -ForegroundColor Red
    $unhealthy | Format-Table Name, Health
    exit 1
}
Write-Host "✓ All containers healthy" -ForegroundColor Green

# Step 2: Verify assessment data loaded
Write-Host "`n[2/7] Verifying assessment data..." -ForegroundColor Yellow
$inventory = docker exec sahaaya-postgres-1 psql -U sahaaya -d sahaaya -t -A -c "SELECT COUNT(*), SUM(initial_quantity), SUM(available_quantity) FROM inventory WHERE sku_id BETWEEN 10001 AND 10050;" 2>&1 | Select-Object -Last 1
$parts = $inventory -split '\|'
Write-Host "  Positions: $($parts[0])" -ForegroundColor Cyan
Write-Host "  Total inventory: $($parts[1]) units" -ForegroundColor Cyan
Write-Host "  Available: $($parts[2]) units" -ForegroundColor Cyan

if ([int]$parts[1] -lt 1000) {
    Write-Host "ERROR: Insufficient inventory for 5000-workflow test" -ForegroundColor Red
    exit 1
}
Write-Host "✓ Sufficient inventory" -ForegroundColor Green

# Step 3: Capture pre-evaluation inventory snapshot
Write-Host "`n[3/7] Capturing pre-evaluation snapshot..." -ForegroundColor Yellow
docker exec sahaaya-postgres-1 psql -U sahaaya -d sahaaya -c "SELECT sku_id, node_id, initial_quantity, available_quantity, reserved_quantity, sold_quantity FROM inventory WHERE sku_id BETWEEN 10001 AND 10050 ORDER BY sku_id, node_id;" > "$OutputDir\pre-evaluation-inventory.txt"
Write-Host "✓ Snapshot saved to pre-evaluation-inventory.txt" -ForegroundColor Green

# Step 4: Run 5000-workflow evaluation with chaos
Write-Host "`n[4/7] Executing 5000-workflow evaluation (this will take 10-15 minutes)..." -ForegroundColor Yellow
$evalStart = Get-Date
.\run-evaluation.ps1 -TotalWorkflows 5000 -MaxConcurrency 50 2>&1 | Tee-Object -FilePath "$OutputDir\full-evaluation-output.txt"
$evalDuration = ((Get-Date) - $evalStart).TotalMinutes
Write-Host "✓ Evaluation completed in $([math]::Round($evalDuration, 1)) minutes" -ForegroundColor Green

# Step 5: Capture post-evaluation inventory snapshot
Write-Host "`n[5/7] Capturing post-evaluation snapshot..." -ForegroundColor Yellow
docker exec sahaaya-postgres-1 psql -U sahaaya -d sahaaya -c "SELECT sku_id, node_id, initial_quantity, available_quantity, reserved_quantity, sold_quantity FROM inventory WHERE sku_id BETWEEN 10001 AND 10050 ORDER BY sku_id, node_id;" > "$OutputDir\post-evaluation-inventory.txt"
Write-Host "✓ Snapshot saved to post-evaluation-inventory.txt" -ForegroundColor Green

# Step 6: Run invariant checker
Write-Host "`n[6/7] Running invariant checker..." -ForegroundColor Yellow
..\invariant-checker.ps1 2>&1 | Tee-Object -FilePath "$OutputDir\invariant-check-results.txt"

# Step 7: Generate summary report
Write-Host "`n[7/7] Generating assessment summary..." -ForegroundColor Yellow
$summary = @"
# Full Assessment Summary
Generated: $(Get-Date -Format "yyyy-MM-dd HH:mm:ss")

## Evaluation Parameters
- Total workflows: 5000
- Max concurrency: 50
- Chaos injection: SIGKILL at 50% progress
- Duration: $([math]::Round($evalDuration, 1)) minutes

## Results
See full-evaluation-output.txt for detailed results

## Inventory Verification
Pre-evaluation:  $(Get-Content "$OutputDir\pre-evaluation-inventory.txt" | Measure-Object -Line).Lines positions
Post-evaluation: $(Get-Content "$OutputDir\post-evaluation-inventory.txt" | Measure-Object -Line).Lines positions

## Invariant Check
See invariant-check-results.txt for detailed verification

## Files Generated
- pre-evaluation-inventory.txt: Initial inventory state
- full-evaluation-output.txt: Complete evaluation log
- post-evaluation-inventory.txt: Final inventory state
- invariant-check-results.txt: Invariant verification results
- assessment-summary.md: This file
"@

$summary | Out-File -FilePath "$OutputDir\assessment-summary.md" -Encoding UTF8
Write-Host "✓ Summary saved to assessment-summary.md" -ForegroundColor Green

Write-Host "`n=====================================" -ForegroundColor Cyan
Write-Host "    ASSESSMENT COMPLETE" -ForegroundColor Cyan
Write-Host "=====================================" -ForegroundColor Cyan
Write-Host "All results saved to: $OutputDir" -ForegroundColor Green
