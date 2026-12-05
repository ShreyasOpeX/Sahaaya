#!/usr/bin/env pwsh
# Phase 5.3 Completion Verification Script

Write-Host "=== SAHAAYA PHASE 5.3 COMPLETION VERIFICATION ===" -ForegroundColor Cyan
Write-Host ""

$allGood = $true

# 1. Check modified files
Write-Host "[1/6] Checking modified files..." -ForegroundColor Yellow
$modified = @(
    "harness/assessment/run-evaluation.ps1",
    "README.md",
    "docs/final-implementation-report.md"
)

foreach ($f in $modified) {
    if (Test-Path $f) {
        Write-Host "  ✓ $f" -ForegroundColor Green
    } else {
        Write-Host "  ✗ $f MISSING" -ForegroundColor Red
        $allGood = $false
    }
}

# 2. Check new files
Write-Host "`n[2/6] Checking new files..." -ForegroundColor Yellow
$new = @(
    "harness/assessment/run-full-assessment.ps1",
    "docs/design-worksheet.md",
    "docs/evaluation/phase-5.3-progress-report.md",
    "docs/evaluation/phase-5.3-completion-summary.md"
)

foreach ($f in $new) {
    if (Test-Path $f) {
        $size = (Get-Item $f).Length / 1KB
        Write-Host "  ✓ $f ($([math]::Round($size, 1))KB)" -ForegroundColor Green
    } else {
        Write-Host "  ✗ $f MISSING" -ForegroundColor Red
        $allGood = $false
    }
}

# 3. Check replay fix
Write-Host "`n[3/6] Verifying replay fix..." -ForegroundColor Yellow
$content = Get-Content "harness/assessment/run-evaluation.ps1" -Raw
if ($content -match '\$resId = \$checkoutKeyMap\[\$key\]') {
    Write-Host "  ✓ Replay fix applied" -ForegroundColor Green
} else {
    Write-Host "  ✗ Replay fix not found" -ForegroundColor Red
    $allGood = $false
}

# 4. Check README diagrams
Write-Host "`n[4/6] Checking README Mermaid diagrams..." -ForegroundColor Yellow
$readme = Get-Content "README.md" -Raw
$mermaidCount = ([regex]::Matches($readme, '```mermaid')).Count
if ($mermaidCount -ge 2) {
    Write-Host "  ✓ $mermaidCount Mermaid diagram(s) found" -ForegroundColor Green
} else {
    Write-Host "  ✗ Insufficient diagrams ($mermaidCount/2)" -ForegroundColor Red
    $allGood = $false
}

# 5. Check containers
Write-Host "`n[5/6] Checking container health..." -ForegroundColor Yellow
try {
    $containers = docker ps --filter "name=sahaaya" --format "{{.Names}}: {{.Status}}"
    if ($containers) {
        $healthy = ($containers | Select-String "healthy").Count
        Write-Host "  ℹ $healthy containers healthy" -ForegroundColor Cyan
    } else {
        Write-Host "  ⚠ No containers running" -ForegroundColor Yellow
    }
} catch {
    Write-Host "  ⚠ Could not check containers" -ForegroundColor Yellow
}

# 6. Summary
Write-Host "`n[6/6] Pending manual tasks:" -ForegroundColor Yellow
Write-Host "  -> Execute: cd harness/assessment; .\run-evaluation.ps1 -TotalWorkflows 5000 -MaxConcurrency 50" -ForegroundColor Cyan
Write-Host "  -> Execute: cd harness; .\invariant-checker.ps1" -ForegroundColor Cyan
Write-Host "  -> Git commit all changes" -ForegroundColor Cyan
Write-Host "  -> Update README with actual evaluation metrics" -ForegroundColor Cyan

Write-Host "`n========================================" -ForegroundColor Cyan
if ($allGood) {
    Write-Host "✓ ALL CHECKS PASSED" -ForegroundColor Green
    Write-Host "Ready for developer manual execution" -ForegroundColor Green
} else {
    Write-Host "✗ SOME CHECKS FAILED" -ForegroundColor Red
    Write-Host "Review errors above" -ForegroundColor Red
}
Write-Host "========================================" -ForegroundColor Cyan
