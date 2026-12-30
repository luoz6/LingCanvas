"""Inspect end-to-end UTC stage timeline for one or more purchase_no records across all four AI schemas.

Read-only diagnostic tool for V9.2 Stage A03. Business IDs stay in controlled output only (never metric tags).
"""
import argparse
from datetime import datetime
import json
import subprocess
import sys


DEFAULT_COMPOSE = ["docker", "compose", "-f", "deploy/ai/compose.yaml", "--profile", "ai"]


def run_sql_compose(compose_cmd, query):
    out = subprocess.check_output(
        [*compose_cmd, "exec", "-T", "mysql", "sh", "-c",
         "MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot -BN --default-character-set=utf8mb4"],
        input=query.encode("utf-8"),
    )
    return out.decode("utf-8").strip()


def run_sql_container(container, user, password, query):
    out = subprocess.check_output(
        ["docker", "exec", "-i", "-e", f"MYSQL_PWD={password}", container,
         "mysql", f"-u{user}", "-BN", "--default-character-set=utf8mb4"],
        input=query.encode("utf-8"),
    )
    return out.decode("utf-8").strip()


def run_sql_direct(host, port, user, password, query):
    cmd = ["mysql", f"-h{host}", f"-P{port}", f"-u{user}", "-BN", "--default-character-set=utf8mb4"]
    env = {"MYSQL_PWD": password}
    import os
    merged = os.environ.copy()
    merged.update(env)
    out = subprocess.check_output(cmd, input=query.encode("utf-8"), env=merged)
    return out.decode("utf-8").strip()


def parse_ts(value):
    if not value or value == "NULL":
        return None
    for fmt in ("%Y-%m-%d %H:%M:%S.%f", "%Y-%m-%d %H:%M:%S"):
        try:
            return datetime.strptime(value, fmt)
        except ValueError:
            continue
    return None


def diff_ms(start, end):
    t1, t2 = parse_ts(start), parse_ts(end)
    if t1 is None or t2 is None:
        return None
    return round((t2 - t1).total_seconds() * 1000.0, 3)


def inspect_purchase(query_fn, purchase_no):
    if not str(purchase_no).isdigit():
        raise ValueError(f"Invalid purchase_no: {purchase_no}")
    pno = int(purchase_no)
    sql = f"""
    SELECT
        p.purchase_no,
        p.user_id,
        p.request_id,
        p.admission_mode,
        COALESCE(i.campaign_id, r.campaign_id, 0),
        COALESCE(i.reservation_id, p.reservation_id, 0),
        COALESCE(i.state, '-'),
        COALESCE(i.reason, '-'),
        COALESCE(i.accepted_at, p.created_at),
        COALESCE(ce_out.event_id, '-'),
        COALESCE(ce_out.state, '-'),
        COALESCE(ce_out.attempts, 0),
        ce_out.created_at,
        ce_out.updated_at,
        cc.processed_at,
        r.status,
        r.created_at,
        COALESCE(r.order_no, 0),
        COALESCE(oc_out.event_id, '-'),
        COALESCE(oc_out.state, '-'),
        COALESCE(oc_out.attempts, 0),
        oc_out.created_at,
        oc_out.updated_at,
        oc_con.processed_at,
        COALESCE(o.order_no, 0),
        COALESCE(o.status, '-'),
        COALESCE(o.fulfillment_status, '-'),
        o.created_at,
        o.paid_at,
        pay.status,
        pay.created_at,
        pay.updated_at,
        pc_out.created_at,
        pc_out.updated_at,
        op_out.created_at,
        op_out.updated_at,
        fsell.created_at,
        frel.created_at,
        gl.created_at,
        gr_out.created_at,
        gr_out.updated_at,
        of_con.processed_at
    FROM ai_campaign_db.purchase_request p
    LEFT JOIN ai_campaign_db.campaign_intent i ON i.purchase_no = p.purchase_no
    LEFT JOIN ai_campaign_db.outbox_event ce_out
           ON ce_out.topic = 'ai-campaign-confirm' AND ce_out.biz_id = CAST(p.purchase_no AS CHAR)
    LEFT JOIN ai_campaign_db.consumed_event cc
           ON cc.consumer_group = 'campaign-confirm' AND cc.event_id = ce_out.event_id
    LEFT JOIN ai_campaign_db.campaign_reservation r ON r.purchase_no = p.purchase_no
    LEFT JOIN ai_campaign_db.outbox_event oc_out
           ON oc_out.topic = 'ai-order-create' AND oc_out.biz_id = CAST(p.purchase_no AS CHAR)
    LEFT JOIN ai_order_db.consumed_event oc_con
           ON oc_con.consumer_group = 'order-create' AND oc_con.event_id = oc_out.event_id
    LEFT JOIN ai_order_db.orders o ON o.purchase_no = p.purchase_no
    LEFT JOIN ai_pay_db.payment pay ON pay.order_no = o.order_no
    LEFT JOIN ai_pay_db.outbox_event pc_out
           ON pc_out.topic = 'ai-payment-confirmed' AND pc_out.biz_id = CAST(o.order_no AS CHAR)
    LEFT JOIN ai_order_db.outbox_event op_out
           ON op_out.topic = 'ai-order-paid' AND op_out.biz_id = CAST(o.order_no AS CHAR)
    LEFT JOIN ai_campaign_db.campaign_stock_flow fsell
           ON fsell.reservation_id = r.reservation_id AND fsell.operation = 'SELL'
    LEFT JOIN ai_campaign_db.campaign_stock_flow frel
           ON frel.reservation_id = r.reservation_id AND frel.operation = 'RELEASE'
    LEFT JOIN ai_creation_db.credit_ledger gl
           ON gl.biz_type = 'ORDER' AND gl.biz_id = o.order_no AND gl.action = 'GRANT'
    LEFT JOIN ai_creation_db.outbox_event gr_out
           ON gr_out.topic = 'ai-credit-granted' AND gr_out.biz_id = CAST(o.order_no AS CHAR)
    LEFT JOIN ai_order_db.consumed_event of_con
           ON of_con.consumer_group = 'order-fulfillment' AND of_con.event_id = gr_out.event_id
    WHERE p.purchase_no = {pno}
    LIMIT 1;
    """
    raw = query_fn(sql)
    if not raw:
        return {"purchaseNo": str(pno), "found": False}
    cols = raw.splitlines()[0].split("\t")
    (
        purchase, user_id, req_id, mode, campaign_id, res_id, intent_state, intent_reason, accepted_at,
        ce_id, ce_state, ce_attempts, ce_created, ce_updated, confirm_consumed,
        res_status, res_created, bound_order_no,
        oc_id, oc_state, oc_attempts, oc_created, oc_updated, order_consumed,
        order_no, order_status, fulfill_status, order_created, paid_at,
        pay_status, pay_created, pay_updated,
        pc_created, pc_updated, op_created, op_updated,
        sold_at, released_at, grant_at, gr_created, gr_updated, fulfill_consumed,
    ) = cols

    events = {
        "accepted_at": None if accepted_at == "NULL" else accepted_at,
        "confirm_outbox_created": None if ce_created == "NULL" else ce_created,
        "confirm_outbox_updated": None if ce_updated == "NULL" else ce_updated,
        "confirm_consumed_at": None if confirm_consumed == "NULL" else confirm_consumed,
        "reservation_created_at": None if res_created == "NULL" else res_created,
        "order_create_outbox_created": None if oc_created == "NULL" else oc_created,
        "order_create_outbox_updated": None if oc_updated == "NULL" else oc_updated,
        "order_create_consumed_at": None if order_consumed == "NULL" else order_consumed,
        "order_created_at": None if order_created == "NULL" else order_created,
        "payment_created_at": None if pay_created == "NULL" else pay_created,
        "payment_confirmed_outbox_created": None if pc_created == "NULL" else pc_created,
        "payment_confirmed_outbox_updated": None if pc_updated == "NULL" else pc_updated,
        "order_paid_at": None if paid_at == "NULL" else paid_at,
        "order_paid_outbox_created": None if op_created == "NULL" else op_created,
        "order_paid_outbox_updated": None if op_updated == "NULL" else op_updated,
        "stock_sold_at": None if sold_at == "NULL" else sold_at,
        "stock_released_at": None if released_at == "NULL" else released_at,
        "credit_granted_at": None if grant_at == "NULL" else grant_at,
        "grant_receipt_outbox_created": None if gr_created == "NULL" else gr_created,
        "grant_receipt_outbox_updated": None if gr_updated == "NULL" else gr_updated,
        "order_fulfillment_consumed_at": None if fulfill_consumed == "NULL" else fulfill_consumed,
    }
    stage_ms = {
        "accept_to_confirm_outbox_sent_ms": diff_ms(accepted_at, ce_updated) if ce_state == "SENT" else None,
        "accept_to_confirm_consumed_ms": diff_ms(accepted_at, confirm_consumed),
        "accept_to_reserved_ms": diff_ms(accepted_at, res_created),
        "reserved_to_create_outbox_sent_ms": diff_ms(res_created, oc_updated) if oc_state == "SENT" else None,
        "accept_to_order_created_ms": diff_ms(accepted_at, order_created),
        "pay_to_order_paid_ms": diff_ms(pay_created, paid_at),
        "order_paid_to_paid_outbox_sent_ms": diff_ms(paid_at, op_updated),
        "order_paid_to_stock_sold_ms": diff_ms(paid_at, sold_at),
        "order_paid_to_credit_granted_ms": diff_ms(paid_at, grant_at),
        "credit_granted_to_order_fulfilled_ms": diff_ms(grant_at, fulfill_consumed),
        "pay_to_full_fulfillment_ms": diff_ms(pay_created, fulfill_consumed),
    }
    return {
        "found": True,
        "identity": {
            "purchaseNo": purchase,
            "userId": user_id,
            "requestId": req_id,
            "admissionMode": mode,
            "campaignId": None if campaign_id == "0" else campaign_id,
            "reservationId": None if res_id == "0" else res_id,
            "orderNo": None if order_no == "0" else order_no,
            "boundOrderNo": None if bound_order_no == "0" else bound_order_no,
            "confirmEventId": None if ce_id == "-" else ce_id,
            "orderCreateEventId": None if oc_id == "-" else oc_id,
        },
        "states": {
            "intent": intent_state,
            "intentReason": None if intent_reason == "-" else intent_reason,
            "confirmOutbox": f"{ce_state}(attempts={ce_attempts})",
            "reservation": None if res_status == "NULL" else res_status,
            "orderCreateOutbox": f"{oc_state}(attempts={oc_attempts})",
            "order": order_status,
            "fulfillment": fulfill_status,
            "payment": None if pay_status == "NULL" else pay_status,
        },
        "timestamps_utc": events,
        "stage_deltas_ms": stage_ms,
        "sample_count": 1,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("purchase_nos", nargs="+", help="One or more decimal purchase_no values")
    parser.add_argument("--compose-file", action="append", help="Compose files in overlay order (repeatable)")
    parser.add_argument("--project")
    parser.add_argument("--env-file")
    parser.add_argument("--mysql-container", help="Run mysql client inside a specific Docker container ID/name")
    parser.add_argument("--mysql-host")
    parser.add_argument("--mysql-port", type=int, default=3306)
    parser.add_argument("--mysql-user", default="root")
    parser.add_argument("--mysql-password")
    args = parser.parse_args()

    if args.mysql_container:
        if args.mysql_password is None:
            parser.error("--mysql-password is required with --mysql-container")
        query_fn = lambda q: run_sql_container(args.mysql_container, args.mysql_user, args.mysql_password, q)
    elif args.mysql_host:
        if args.mysql_password is None:
            parser.error("--mysql-password is required with --mysql-host")
        query_fn = lambda q: run_sql_direct(args.mysql_host, args.mysql_port, args.mysql_user, args.mysql_password, q)
    else:
        compose = ["docker", "compose", "--profile", "auth"]
        for path in args.compose_file or ["deploy/ai/compose.yaml"]:
            compose.extend(["-f", path])
        if args.env_file:
            compose.extend(["--env-file", args.env_file])
        if args.project:
            compose.extend(["--project-name", args.project])
        compose.extend(["--profile", "ai"])
        query_fn = lambda q: run_sql_compose(compose, q)

    results = [inspect_purchase(query_fn, pno) for pno in args.purchase_nos]
    output = results[0] if len(results) == 1 else {"sample_count": len(results), "timelines": results}
    print(json.dumps(output, indent=2, ensure_ascii=False))


if __name__ == "__main__":
    main()
