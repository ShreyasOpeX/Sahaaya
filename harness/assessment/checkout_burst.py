"""Prepare real holds and release all competing checkout requests together."""
import asyncio
import json
import time

import release_db as db


async def prepare(harness):
    capacities = db.rows("""select sku_id, sum(available_quantity-safety_stock) capacity
        from inventory group by sku_id order by sku_id""")
    requests = [(row["sku_id"], j) for row in capacities for j in range(row["capacity"])]
    reservations = []
    harness.phase = "prepare"

    async def worker():
        while requests:
            sku, j = requests.pop()
            key = f"prep-{harness.run_id}-{sku}-{j}"
            payload = json.dumps({"lines": [{"skuId": sku, "quantity": 1}]}).encode()
            reply = await harness.post("/reservations", key, payload)
            if not reply or reply.status != 201:
                raise RuntimeError("Failed to acquire a genuine one-unit assessment hold")
            reservations.append(json.loads(reply.body)["reservationId"])
    await asyncio.gather(*(worker() for _ in range(50)))
    if len(reservations) != 1175:
        raise ValueError("Unexpected number of one-unit holds")
    harness.phase = "workload"
    return sorted(reservations)


async def execute(harness, reservations):
    gate = asyncio.Event()

    async def checkout(index):
        await gate.wait()
        start = time.monotonic()
        status, body = await harness.operation("/checkout", f"burst-{harness.run_id}-{index}", {
            "reservationId": reservations[index % len(reservations)],
            "destination": {"latitude": 12.9716, "longitude": 77.5946}})
        result = "confirmed" if status == 201 and body.get("status") == "CONFIRMED" else body.get("code")
        if result not in ("confirmed", "PAYMENT_DECLINED", "RESERVATION_ALREADY_OWNED", "FULFILMENT_COMPENSATED"):
            result = "technical_failure"
        harness.count[result] += 1
        harness.count["workflows_completed"] += 1
        harness.latency["workflow"].append(time.monotonic()-start)
    tasks = [asyncio.create_task(checkout(i)) for i in range(harness.a.workflows)]
    await asyncio.sleep(0)
    gate.set()
    await asyncio.gather(*tasks)
