# Verification harness

Run the release assessment from the repository root using the dedicated Compose project instructions in the README. The release runner seeds an empty project, performs live HTTP workflows, injects SIGKILL, compares original terminal replies and checks PostgreSQL and SQLite independently. For a combined burst, use `run-full-assessment.ps1 -Workflows 5000 -Concurrency 5000 -CheckoutBurst -Chaos` in a separate fresh project. `checkout_burst.py` is a module, not a standalone runner.

The Java benchmark exercises quantity-aware allocation against the nearest-node baseline and a small-instance oracle. The mock provider runs as its own HTTP process in Compose. The older PowerShell cross-replica and recovery scripts target development fixtures. The legacy load entry point now delegates to the isolated Python runner. Use the isolated Python runner for release evidence. [Assessment commands](../README.md#assessment-dataset-and-harness-execution)
