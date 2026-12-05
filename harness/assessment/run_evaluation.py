"""Exercise an isolated Compose deployment through NGINX."""
import argparse
import asyncio
from collections import Counter, defaultdict
from dataclasses import dataclass
from datetime import datetime, timezone
import json
import hashlib
import math
import random
import re
import time
from uuid import uuid4

import aiohttp
import release_db as db
import checkout_burst
from check_invariants import check


@dataclass(frozen=True)
class Reply:
    status: int
    body: bytes
    content_type: str
    location: str | None


@dataclass(frozen=True)
class Operation:
    path: str
    key: str
    payload: bytes
    reply: Reply


def utc():
    return datetime.now(timezone.utc)


def stamp():
    return utc().isoformat()


def effects():
    counts = db.rows("""select (select count(*) from reservation) reservations,
        (select count(*) from customer_order) orders, (select count(*) from checkout_saga) sagas,
        (select count(*) from idempotency_record) claims""")[0]
    counts["provider"] = dict(Counter(r["status"] for r in db.receipts()))
    counts["inventory"] = db.snapshot()
    return counts


class Evaluation:
    def __init__(self, args, session, url):
        self.a, self.http, self.url = args, session, url
        self.run_id = uuid4().hex
        self.originals = []
        self.count = Counter()
        self.active = Counter()
        self.peak = Counter()
        self.latency = defaultdict(list)
        self.phase = "workload"
        self.kill = {}
        self.replay = {}
        self.rng = random.Random(args.seed)
        self.victim = None

    async def post(self, path, key, payload):
        tag = self.phase + path
        for attempt in range(20):
            start = time.monotonic()
            self.count[tag + "_calls"] += 1
            for scope in (tag, self.phase):
                self.active[scope] += 1
                self.peak[scope] = max(self.peak[scope], self.active[scope])
            try:
                async with self.http.post(self.url + path, data=payload, headers={
                        "Content-Type": "application/json", "Idempotency-Key": key},
                        allow_redirects=False) as resp:
                    body = await resp.read()
                    self.count[f"{tag}_http_{resp.status}"] += 1
                    if resp.status < 500 and resp.status != 429:
                        return Reply(resp.status, body, resp.headers.get("Content-Type"),
                                     resp.headers.get("Location"))
            except (aiohttp.ClientError, asyncio.TimeoutError):
                self.count[tag + "_transport_errors"] += 1
            finally:
                for scope in (tag, self.phase):
                    self.active[scope] -= 1
                self.latency[tag].append(time.monotonic() - start)
            if attempt < 19:
                await asyncio.sleep(min(4, 0.2 * 2**attempt))
        self.count[tag + "_exhausted"] += 1
        return None

    async def operation(self, path, key, data):
        payload = json.dumps(data, separators=(",", ":")).encode()
        reply = await self.post(path, key, payload)
        if reply:
            self.originals.append(Operation(path, key, payload, reply))
            return reply.status, json.loads(reply.body)
        return 0, {}

    async def worker(self, queue):
        while queue:
            i, sku, qty = queue.pop()
            key = f"{self.run_id}-{i}"
            start = time.monotonic()
            status, body = await self.operation("/reservations", "r-" + key,
                                                {"lines": [{"skuId": sku, "quantity": qty}]})
            if status == 201:
                self.count["reservations_created"] += 1
                status, body = await self.operation("/checkout", "c-" + key, {
                    "reservationId": body["reservationId"],
                    "destination": {"latitude": 12.9716, "longitude": 77.5946}})
                result = "confirmed" if status == 201 and body.get("status") == "CONFIRMED" else body.get("code")
                if result not in ("confirmed", "PAYMENT_DECLINED", "FULFILMENT_COMPENSATED"):
                    result = "technical_failure"
            else:
                result = "OUT_OF_STOCK" if status == 409 and body.get("code") == "OUT_OF_STOCK" else "technical_failure"
            self.count[result] += 1
            self.count["workflows_completed"] += 1
            self.latency["workflow"].append(time.monotonic() - start)

    async def chaos(self, workers):
        while not workers.done():
            await asyncio.sleep(.25)
            if self.count["workflows_completed"] < self.a.workflows // 2 or self.active["workload/checkout"] < 2:
                continue
            logs = await asyncio.to_thread(db.compose, "logs", "--no-log-prefix", "--tail", "1200", "nginx")
            hosts = sorted(set(re.findall(r"POST /(?:reservations|checkout) (?:201|402|409|503) upstream=([\d.]+):8080", logs)))
            if len(hosts) < 2:
                continue
            active = await asyncio.to_thread(db.rows, """select id,charge_key,state,fence,lease_owner from checkout_saga
                  where state not in ('CONFIRMED','COMPENSATED','PAYMENT_DECLINED') order by id""")
            if not active or not self.active["workload/checkout"]:
                continue
            victim = db.compose("ps", "-q", "inventory-service-1")
            progress = self.count["workflows_completed"]
            self.victim = victim
            await asyncio.to_thread(db.command, "docker", "kill", "--signal=KILL", victim)
            finish = db.command("docker", "inspect", "--format", "{{.State.FinishedAt}}", victim)
            killed_at = datetime.fromisoformat(finish.replace("Z", "+00:00"))
            self.kill = dict(replica="inventory-service-1", container=victim, terminated_at=finish,
                             workflows_completed_before_kill=progress, active_sagas_before_kill=active, upstream_ips_before_kill=hosts)
            print("SIGKILL", finish, "pending sagas", len(active), flush=True)
            await asyncio.sleep(max(0, 355 - (utc() - killed_at).total_seconds()))
            # Host, Docker and PostgreSQL clocks can differ slightly. Wait on the
            # database clock before opening the inventory snapshot.
            point = await asyncio.to_thread(db.checkpoint, killed_at)
            self.kill["checkpoint"] = point
            self.kill["elapsed_seconds"] = (datetime.fromisoformat(point["observed_at"]) - killed_at).total_seconds()
            (self.output_path / "checkpoint.json").write_text(json.dumps(dict(point, elapsed_seconds=self.kill["elapsed_seconds"], termination=finish), indent=2))
            original = {r["id"]: r for r in active}
            current = [r for r in db.rows("select id,charge_key,state,fence from checkout_saga") if r["id"] in original]
            self.kill["outcomes_before_replica_restart"] = dict(Counter(r["state"] for r in current))
            self.kill["same_charge_key"] = sum(r["charge_key"] == original[r["id"]]["charge_key"] for r in current)
            self.kill["higher_fence"] = sum(r["fence"] > original[r["id"]]["fence"] for r in current)
            self.kill["victim_running_at_checkpoint"] = db.command("docker", "inspect", "--format", "{{.State.Running}}", victim)
            print("Six-minute checkpoint", point, flush=True)
            return
        raise RuntimeError("No verified active two-replica checkout window")

    async def run(self):
        initial = effects()
        if initial["reservations"] or initial["claims"] or initial["provider"] or initial["inventory"]["initial"] != 1200:
            raise ValueError("Assessment requires a freshly seeded empty deployment")
        prefix = self.a.output_dir / self.run_id
        prefix.mkdir(parents=True)
        self.output_path = prefix
        (prefix / "initial.json").write_text(json.dumps(dict(summary=initial, positions=db.rows(
            "select * from inventory order by sku_id,node_id")), indent=2))
        # Observe actual payment uncertainty, including short-lived transitions between polls.
        db.sql("""create table assessment_unknown (id uuid primary key);
            create function assessment_note_unknown() returns trigger language plpgsql as $$
            begin insert into assessment_unknown values(new.id) on conflict do nothing; return new; end $$;
            create trigger assessment_note_unknown after update of state on checkout_saga
            for each row when (new.state='PAYMENT_UNKNOWN') execute function assessment_note_unknown();""")
        # Two consecutive demand waves keep genuine checkout work active at the midpoint.
        queue = []
        for i in range(self.a.workflows):
            first_sku = 10001 if i < self.a.workflows // 2 else 10026
            queue.append((i, self.rng.randrange(first_sku, first_sku + 25), self.rng.randint(1, 3)))
        queue.reverse()
        reservations = await checkout_burst.prepare(self) if self.a.checkout_burst else []
        start = time.monotonic()
        if self.a.checkout_burst:
            workers = asyncio.create_task(checkout_burst.execute(self, reservations))
        else:
            workers = asyncio.gather(*(self.worker(queue) for _ in range(self.a.concurrency)))
        chaos = asyncio.create_task(self.chaos(workers)) if self.a.chaos else None
        try:
            await workers
            duration = time.monotonic() - start
            print("Workflows finished", dict(self.count), flush=True)
            (prefix / "workload.json").write_text(json.dumps(dict(counts=self.count, workload_seconds=duration)))
            if chaos:
                await chaos
            before = effects()
            self.phase = "replay"
            sample = self.rng.sample(self.originals, self.a.replays)
            async def replay(op):
                return op.reply == await self.post(op.path, op.key, op.payload)
            results = await asyncio.gather(*(replay(op) for op in sample))
            matches = sum(results)
            evidence = [dict(path=op.path, key=op.key, payload=json.loads(op.payload), status=op.reply.status,
                             sha256=hashlib.sha256(op.reply.body).hexdigest(), matched=matched,
                             content_type=op.reply.content_type, location=op.reply.location)
                        for op, matched in zip(sample, results)]
            (prefix / "replay.json").write_text(json.dumps(evidence))
            after = effects()
            self.replay = dict(sample=len(sample), matches=matches, before=before, after=after,
                               endpoints=dict(Counter(op.path for op in sample)))
            percentiles = {}
            for label, values in self.latency.items():
                values.sort()
                percentiles[label] = {f"p{p}_ms": round(1000 * values[math.ceil(len(values)*p/100)-1], 2)
                                      for p in (50, 95, 99)}
            report = dict(run_id=self.run_id, project=db.project(), configured_concurrency=self.a.concurrency,
                          checkout_burst=self.a.checkout_burst, prepared_holds=len(reservations),
                          workflows=self.a.workflows, workload_seconds=duration, throughput=self.a.workflows/duration,
                          peak_client_requests=self.peak, peak_headers_sent_awaiting_response=wire_peak, metrics=self.count, latency=percentiles, chaos=self.kill,
                          ambiguous_sagas=int(db.sql("select count(*) from assessment_unknown")), replay=self.replay,
                          duration_including_checkpoint_and_replay=time.monotonic()-start)
            (prefix / "results.json").write_text(json.dumps(report, indent=2))
            invariants = check()
            (prefix / "invariants.json").write_text(json.dumps(invariants, indent=2))
            print(prefix, "matches", matches, "violations", sum(invariants["violations"].values()), flush=True)
            return (not any(invariants["violations"].values()) and matches == self.a.replays and before == after and not self.count["technical_failure"]
                    and (not chaos or (self.kill["checkpoint"]["reserved"] == 0
                         and self.kill["checkpoint"]["imbalances"] == 0
                         and self.kill["checkpoint"]["floor_violations"] == 0
                         and 360 <= self.kill["elapsed_seconds"] <= 365
                         and self.kill["victim_running_at_checkpoint"] == "false"
                         and self.kill["same_charge_key"] == len(self.kill["active_sagas_before_kill"])
                         and set(self.kill["outcomes_before_replica_restart"]) <=
                         {"CONFIRMED", "PAYMENT_DECLINED", "COMPENSATED"})))
        finally:
            if self.victim:
                await asyncio.to_thread(db.command, "docker", "start", self.victim)


wire_peak = Counter()


async def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--workflows", type=int, default=5000)
    parser.add_argument("--concurrency", type=int, default=200)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--chaos", action="store_true")
    parser.add_argument("--checkout-burst", action="store_true", help="Prepare one-unit holds, then fire concurrent distinct checkout keys")
    parser.add_argument("--replays", type=int, default=500)
    parser.add_argument("--output-dir", type=db.Path, default=db.ROOT / "docs/evaluation")
    args = parser.parse_args()
    if args.workflows < 1 or args.concurrency < 1 or not 0 <= args.replays <= args.workflows:
        parser.error("Require positive workflow and concurrency counts, and replays between zero and workflows")
    if args.checkout_burst and args.concurrency != args.workflows:
        parser.error("For the literal burst, match concurrency to the number of checkout attempts")
    port = db.compose("port", "nginx", "8080")
    if not port.startswith("127.0.0.1:"):
        raise ValueError("Assessment proxy must bind to loopback")
    trace = aiohttp.TraceConfig()
    outstanding = Counter()

    async def sent(session, ctx, params):
        ctx.scope = (runner.phase, runner.phase + params.url.path)
        for scope in ctx.scope:
            outstanding[scope] += 1
            wire_peak[scope] = max(wire_peak[scope], outstanding[scope])

    async def finished(session, ctx, params):
        for scope in getattr(ctx, "scope", ()):
            outstanding[scope] -= 1
        ctx.scope = ()

    trace.on_request_headers_sent.append(sent)
    trace.on_request_end.append(finished)
    trace.on_request_exception.append(finished)
    async with aiohttp.ClientSession(trace_configs=[trace], connector=aiohttp.TCPConnector(limit=args.concurrency),
                                     timeout=aiohttp.ClientTimeout(total=35)) as session:
        runner = Evaluation(args, session, "http://" + port)
        return await runner.run()


if __name__ == "__main__":
    raise SystemExit(0 if asyncio.run(main()) else 1)
