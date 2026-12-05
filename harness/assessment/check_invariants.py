"""Final-state checks on an isolated, initially unsold assessment fixture."""
import argparse
from collections import Counter
import json
from pathlib import Path

import release_db as db


def check():
    violations = {}
    checks = {
        "stock_balance": "select 1 from inventory where initial_quantity<>available_quantity+reserved_quantity+sold_quantity",
        "negative_stock": "select 1 from inventory where least(initial_quantity,available_quantity,reserved_quantity,sold_quantity,safety_stock)<0",
        "safety_stock": "select 1 from inventory where available_quantity<safety_stock",
        "active_ownership": """select 1 from inventory i where reserved_quantity<>(select coalesce(sum(l.quantity),0)
            from reservation_line l join reservation r on r.id=l.reservation_id
            where r.status in ('HELD','CHECKOUT_IN_PROGRESS') and (l.sku_id,l.node_id)=(i.sku_id,i.node_id))""",
        "sold_ownership": """select 1 from inventory i where sold_quantity<>(select coalesce(sum(l.quantity),0)
            from order_line l join customer_order o on o.id=l.order_id
            where o.status='CONFIRMED' and (l.sku_id,l.node_id)=(i.sku_id,i.node_id))""",
        "terminal_lifecycle": """select 1 from customer_order o join reservation r on r.id=o.reservation_id
            left join checkout_saga s on s.id=o.id where s.id is null or s.state<>o.status
            or r.status<>case when o.status='CONFIRMED' then 'CONFIRMED' else 'RELEASED' end""",
        "duplicate_orders": "select reservation_id from customer_order group by reservation_id having count(*)>1",
        "unfinished_claims": "select 1 from idempotency_record where execution_status<>'COMPLETED'",
        "successful_checkout_responses": """select 1 from idempotency_record k left join customer_order o on o.id=k.saga_id
            where k.operation_scope='CHECKOUT' and k.http_status=201 and
            (o.status is distinct from 'CONFIRMED' or convert_from(k.response_body,'UTF8')::jsonb->>'orderId'
             is distinct from o.id::text)""",
        "orphan_ownership_lines": """select 1 from reservation_line l left join reservation r on r.id=l.reservation_id
            left join inventory i using(sku_id,node_id) where r.id is null or i.node_id is null""",
        "orphan_order_lines": """select 1 from order_line l left join customer_order o on o.id=l.order_id
            left join inventory i using(sku_id,node_id) where o.id is null or i.node_id is null""",
        "unresolved_orders": "select 1 from customer_order where status='PENDING'",
        "unresolved_stock": "select 1 from inventory where reserved_quantity<>0",
        "cart_coverage": """select * from (select o.id,l.sku_id,sum(l.quantity) from customer_order o join reservation_line l
            on l.reservation_id=o.reservation_id where o.status='CONFIRMED' group by o.id,l.sku_id
            except select order_id,sku_id,sum(quantity) from order_line group by order_id,sku_id) missing
            union all select * from (select order_id,sku_id,sum(quantity) from order_line group by order_id,sku_id
            except select o.id,l.sku_id,sum(l.quantity) from customer_order o join reservation_line l on
            l.reservation_id=o.reservation_id where o.status='CONFIRMED' group by o.id,l.sku_id) extra""",
    }
    for name, query in checks.items():
        violations[name] = int(db.sql(f"select count(*) from ({query}) v"))
    receipts = db.receipts()
    charges = {r["key"]: r for r in receipts if r["kind"] == "charges"}
    refunds = {r["original_key"]: r for r in receipts if r["kind"] == "refunds"}
    sagas = db.rows("""select s.id,s.state,s.charge_key,s.refund_key,o.total_amount_minor_units amount,o.currency
                       from checkout_saga s join customer_order o on s.id=o.id""")
    violations["duplicate_charge_keys"] = sum(r["kind"] == "charges" for r in receipts) - len(charges)
    violations["duplicate_full_refunds"] = sum(r["kind"] == "refunds" for r in receipts) - len(refunds)
    keys = {s["charge_key"] for s in sagas}
    violations["unowned_receipts"] = len((charges.keys() | refunds.keys()) - keys)
    violations["payment_mismatches"] = 0
    for s in sagas:
        charge, refund = charges.get(s["charge_key"], {}), refunds.get(s["charge_key"])
        expected = "DECLINED" if s["state"] == "PAYMENT_DECLINED" else "PAID"
        valid = (charge.get("status"), charge.get("amount"), charge.get("currency")) == (expected, s["amount"], s["currency"])
        if s["state"] == "COMPENSATED":
            valid = valid and refund and (refund["status"], refund["key"], refund["amount"], refund["currency"]) == (
                "REFUNDED", s["refund_key"], s["amount"], s["currency"])
        else:
            valid = valid and refund is None
        violations["payment_mismatches"] += int(not valid)
    return dict(project=db.project(), inventory=db.snapshot(), violations=violations,
                provider_receipts=dict(Counter(r["status"] for r in receipts)),
                saga_states=dict(Counter(s["state"] for s in sagas)))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    result = check()
    report = json.dumps(result, indent=2)
    if args.output:
        args.output.write_text(report)
    print(report)
    raise SystemExit(int(any(result["violations"].values())))
