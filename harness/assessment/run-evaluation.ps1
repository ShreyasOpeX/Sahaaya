# Compatibility entry point; use the isolated asynchronous evaluation runner.
param(
    [int]$TotalWorkflows = 5000,
    [int]$MaxConcurrency = 200,
    [string]$NginxUrl,
    [switch]$SkipChaos
)
$ErrorActionPreference = 'Stop'
if ($NginxUrl) { throw 'The isolated runner discovers its proxy port from Compose; set APP_PORT before starting the dedicated project.' }
$argsForRunner = @{ Workflows = $TotalWorkflows; Concurrency = $MaxConcurrency }
if (-not $SkipChaos) { $argsForRunner.Chaos = $true }
& "$PSScriptRoot/run-full-assessment.ps1" @argsForRunner
exit $LASTEXITCODE
