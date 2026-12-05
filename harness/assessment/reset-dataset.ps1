# Insert the assessment fixture only into a fresh, dedicated Compose project.
$ErrorActionPreference = "Stop"
& python "$PSScriptRoot/release_db.py"
exit $LASTEXITCODE
