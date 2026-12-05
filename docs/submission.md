# Local submission checklist

The official guidelines require a single project folder inside the named ZIP. Include the personally authored one-to-two-page design, source and automated tests, Compose deployment, and README covering usage, limits and next-week improvements. The Problem 1 brief also requires the private repository's genuine commit history as evidence. Keep that history available for review. The ZIP helper includes a read-only commit listing and omits Git internals.

1. Confirm your applicable deadline against the latest organizer communication. The printed guidelines say November 28, 2026 at 11 PM IST. The release instructions specify December 5, 2026 at 10 AM IST.
2. Review the code, benchmark, evaluation evidence and limitations. Review and record your own genuine changes in the private repository. The existing history has intervals longer than two hours. Preserve the recorded timestamps.
3. Personally write and export the design PDF. Verify its page count, diagrams, assumptions, consistency and failure reasoning. The factual design outline is available for reference.
4. From the repository root, recover the combined-run checker evidence if the original evaluation volumes still exist (see below). Run the packaging commands after supplying your name and reviewed design. The helper refuses to overwrite an existing archive. A missing combined-run independent report is explicitly disclosed, not silently treated as passing.
5. Inspect the listing and test the extracted folder. Verify the expected README, Maven wrapper, migrations, tests, provider, harness, diagrams, evidence, design and commit listing. Check for accidental credentials or private material.
6. The developer handles delivery through the organizer's approved channel.

```powershell
$fullName = Read-Host 'Full name for the submission filename'
$design = (Resolve-Path (Read-Host 'Path to your reviewed design PDF')).Path
$out = (Resolve-Path (Read-Host 'Existing output directory')).Path
python harness/package_submission.py --full-name "$fullName" --reviewed-design "$design" --output-dir "$out"
if ($LASTEXITCODE) { throw 'Packaging failed' }
$zip = Join-Path $out ($fullName + '_P1.zip')
tar -tf "$zip"
Get-FileHash -Algorithm SHA256 -LiteralPath "$zip"
$extract = Join-Path $env:TEMP ('sahaaya-submission-' + [guid]::NewGuid())
Expand-Archive -LiteralPath "$zip" -DestinationPath "$extract"
Push-Location (Join-Path $extract 'Sahaaya')
try {
    $env:COMPOSE_PROJECT_NAME = 'sahaaya-release-eval-' + (Get-Date -Format yyyyMMddHHmmss)
    $env:APP_PORT = '18095'
    $env:POSTGRES_HOST_PORT = '15445'
    docker compose config --quiet
    if ($LASTEXITCODE) { throw 'Compose validation failed' }
    docker compose up --build -d --wait
    if ($LASTEXITCODE) { throw 'Extracted deployment failed' }
    Invoke-RestMethod "http://127.0.0.1:$env:APP_PORT/actuator/health/readiness"
    docker compose ps
    docker compose stop
} finally {
    Pop-Location
    Remove-Item Env:COMPOSE_PROJECT_NAME, Env:APP_PORT, Env:POSTGRES_HOST_PORT -ErrorAction SilentlyContinue
}
```

Use free loopback ports for the extracted test. The archive allowlist omits local environment files, SQLite databases, volumes, compiled files, Python environments, IDE caches, private assessment PDFs, transient reports and Git metadata. The only PDF in the archive is the design explicitly supplied by the developer. No repository history or remote service is modified by packaging.


## Recover final combined-run evidence (local only)

The combined run is recorded under `docs/evaluation/28c480db31584d7ab4a310d2920e4270`. Its separate checkpoint and replay results are present. Its final independent checker file was not committed. If the original Compose project still exists, use its existing volumes; do not run the reset script.

```powershell
$env:COMPOSE_PROJECT_NAME = 'sahaaya-release-eval-20261205090600'
docker compose ps -a
# If PostgreSQL or the provider is stopped, start only those existing containers:
docker compose start postgres mock-payment-service
# Wait for both to be healthy; confirm the original project, not a new empty one.
python harness/assessment/check_invariants.py --output docs/evaluation/28c480db31584d7ab4a310d2920e4270/invariants.json
if ($LASTEXITCODE) { throw 'Independent checker failed; preserve its output' }
Remove-Item Env:COMPOSE_PROJECT_NAME -ErrorAction SilentlyContinue
```

Compare the recovered report's inventory and receipt counts with the original combined results (1,175 reservations, 961 paid, 214 declined, 239 available, 0 reserved, 961 sold). Only update the verification status after that comparison and zero violations. The packaging helper includes the recovered file if present. If the original volumes are unavailable, leave the combined independent result unverified and submit the preserved separate evidence honestly. The original project must not be recreated from empty data merely to generate a passing report.
