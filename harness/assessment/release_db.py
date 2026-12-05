"""Local, isolated assessment deployment queries."""
import json
import os
import re
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def command(*args, data=None):
    result = subprocess.run(args, input=data, text=True, encoding="utf-8", capture_output=True,
                            timeout=90, cwd=ROOT)
    if result.returncode:
        raise RuntimeError(result.stderr.strip() or str(args[:3]))
    return result.stdout.strip()


def project():
    value = os.environ.get("COMPOSE_PROJECT_NAME", "")
    if not re.fullmatch(r"sahaaya-release-eval-[0-9]+", value):
        raise ValueError("Use a dedicated sahaaya-release-eval-<digits> Compose project")
    return value


def compose(*args, data=None):
    return command("docker", "compose", "-p", project(), *args, data=data)


def sql(statement):
    return compose("exec", "-T", "postgres", "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
                   "-U", "sahaaya", "-d", "sahaaya", data=statement)


def rows(query):
    return json.loads(sql(f"SELECT coalesce(json_agg(q),'[]') FROM ({query}) q"))


def receipts():
    code = """import sqlite3,json
db=sqlite3.connect('file:/data/operations.sqlite3?mode=ro',uri=True)
db.row_factory=sqlite3.Row
print(json.dumps([dict(r) for r in db.execute('select * from operation order by kind,key')]))"""
    return json.loads(compose("exec", "-T", "mock-payment-service", "python", "-", data=code))


def snapshot():
    return rows("""select (select count(*) from sku) skus,
        (select count(*) from fulfilment_node where type='WAREHOUSE') warehouses,
        (select count(*) from fulfilment_node where type='STORE') stores,
        count(*) positions, count(distinct i.node_id) stocked_nodes,
        count(distinct i.node_id) filter (where n.type='STORE') stocked_stores,
        sum(initial_quantity) initial, sum(available_quantity) available, sum(safety_stock) safety,
        sum(reserved_quantity) reserved, sum(sold_quantity) sold
        from inventory i join fulfilment_node n on n.id=i.node_id""")[0]


def checkpoint(killed_at):
    """Read a new database snapshot at or just after the six-minute deadline."""
    sql(f"""select pg_sleep(greatest(0,extract(epoch from
        (timestamptz '{killed_at.isoformat()}' + interval '6 minutes' - clock_timestamp()))))""")
    return rows("""select clock_timestamp() observed_at, sum(reserved_quantity) reserved,
        count(*) filter(where initial_quantity<>available_quantity+reserved_quantity+sold_quantity) imbalances,
        count(*) filter(where available_quantity<safety_stock or least(available_quantity,
            reserved_quantity,sold_quantity)<0) floor_violations from inventory""")[0]


def seed():
    if receipts():
        raise ValueError("Provider already contains assessment history. Create a fresh project.")
    fixture = (ROOT / "harness/assessment/assessment-data.sql").read_text()
    # Only a new project may accept this insert-only fixture.
    if any(line.strip() and not line.startswith(("--", "INSERT INTO ")) for line in fixture.splitlines()):
        raise ValueError("Unexpected statement in fixture")
    sql("""BEGIN;
        LOCK TABLE sku, fulfilment_node, inventory, reservation, customer_order, idempotency_record IN EXCLUSIVE MODE;
        DO $$ BEGIN IF EXISTS (select 1 from sku union all select 1 from fulfilment_node
        union all select 1 from reservation union all select 1 from idempotency_record)
        THEN RAISE EXCEPTION 'Assessment database contains history'; END IF; END $$;
        """ + fixture + """
        DO $$ BEGIN IF (select row(count(*),sum(initial_quantity),sum(safety_stock),sum(available_quantity),
          sum(reserved_quantity),sum(sold_quantity)) <> row(count(*),1200::bigint,25::bigint,1200::bigint,0::bigint,0::bigint)
          from inventory) OR (select count(*) from sku)<>50 OR
          (select count(*) from fulfilment_node where type='WAREHOUSE')<>5 OR
          (select count(*) from fulfilment_node where type='STORE')<>200 THEN
          RAISE EXCEPTION 'Unexpected fixture dimensions'; END IF; END $$;
        COMMIT;""")
    print(json.dumps(snapshot()))


if __name__ == "__main__":
    seed()
