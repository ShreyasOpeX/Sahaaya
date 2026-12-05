param([string]$OutputFile)
$ErrorActionPreference = "Stop"
$arguments = @("$PSScriptRoot/check_invariants.py")
if ($OutputFile) { $arguments += @("--output", $OutputFile) }
& python @arguments
exit $LASTEXITCODE
