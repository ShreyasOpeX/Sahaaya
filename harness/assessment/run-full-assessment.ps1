param([int]$Workflows = 5000, [int]$Concurrency = 200, [switch]$Chaos, [switch]$CheckoutBurst)
$ErrorActionPreference = "Stop"
if ($env:COMPOSE_PROJECT_NAME -notmatch '^sahaaya-release-eval-[0-9]+$') {
    throw "Set a fresh assessment Compose project name before running."
}
& "$PSScriptRoot/reset-dataset.ps1"
if ($LASTEXITCODE) { exit $LASTEXITCODE }
$arguments = @("$PSScriptRoot/run_evaluation.py", "--workflows", $Workflows, "--concurrency", $Concurrency, "--replays", 500)
if ($Chaos) { $arguments += "--chaos" }
if ($CheckoutBurst) { $arguments += "--checkout-burst" }
& python @arguments
exit $LASTEXITCODE
