# Smoke Test Results

**Date:** 2026-12-05  
**Workload:** 50 workflows, concurrency 10  
**Duration:** 46 seconds

## Results

- **Total workflows:** 50
- **Successful reservations:** 50 (100%)
- **Checkout attempts:** 50
- **Confirmed orders:** 39 (78%)
- **Payment declined:** 11 (22%)
- **Pending/failed:** 0
- **Throughput:** ~1.1 workflows/second

## Observations

✅ All reservations succeeded  
✅ Checkouts processed  
✅ Payment declines handled correctly  
✅ No pending or failed states  
⚠️ Idempotency replay verification needs implementation fix

## Next Steps

- Fix replay verification logic
- Execute full 5,000-workflow evaluation
- Inject SIGKILL chaos during full run
- Verify 6-minute checkpoint
- Run comprehensive invariant checker
