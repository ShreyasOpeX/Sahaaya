# Verification harness

Run the release assessment from the repository root using the dedicated Compose project instructions in the README. The release runner seeds an empty project, performs live HTTP workflows, injects SIGKILL, compares original terminal replies and checks PostgreSQL and SQLite independently. Run `checkout_burst.py` in a separate fresh project for simultaneous checkout contention.

The Java benchmark exercises quantity-aware allocation against the nearest-node baseline and a small-instance oracle. The mock provider runs as its own HTTP process in Compose. The older PowerShell cross-replica, recovery and load scripts target development fixtures on the default deployment. Use the isolated Python runner for release evidence. [Assessment commands](../README.md#assessment-dataset-and-harness-execution)
