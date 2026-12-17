"""Local Compose only. Use expiring sessions for a throwaway channel and keep trade evidence."""
import argparse
import base64
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import hashlib
import hmac
import http.client
import json
from pathlib import Path
import secrets
import subprocess
import threading
import time


ROOT = Path(__file__).resolve().parents[2]
COMPOSE = ["docker", "compose", "-f", str(ROOT / "deploy/ai/compose.yaml"), "--profile", "ai"]
THREAD = threading.local()


def compose(*args, data=None):
    return subprocess.run([*COMPOSE, *args], input=data, stdout=subprocess.PIPE,
                          check=True, cwd=ROOT).stdout.decode().strip()


def sql(query):
    return compose("exec", "-T", "mysql", "sh", "-c",
                   "MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot -BN", data=query.encode())


def b64(data):
    return base64.urlsafe_b64encode(data).decode().rstrip("=")


def signed_session(user, secret, expires):
    header = b64(b'{"alg":"HS256"}')
    claims = b64(json.dumps({"sub": json.dumps({"userId": str(user)}),
                              "exp": expires}, separators=(",", ":")).encode())
    message = f"{header}.{claims}"
    return message + "." + b64(hmac.new(secret, message.encode(), hashlib.sha256).digest())


def redis_command(*parts):
    encoded = [str(part).encode() for part in parts]
    return f"*{len(encoded)}\r\n".encode() + b"".join(
        f"${len(data)}\r\n".encode() + data + b"\r\n" for data in encoded)


def call(method, path, headers=None, body=None):
    if not hasattr(THREAD, "connection"):
        THREAD.connection = http.client.HTTPConnection("127.0.0.1", 16085, timeout=15)
    THREAD.connection.request(method, "/api/" + path, body, headers or {})
    response = THREAD.connection.getresponse()
    raw = response.read()
    return response.status, json.loads(raw) if raw else None


def wait_for(description, fn, timeout=90):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        value = fn()
        if value:
            return value
        time.sleep(0.5)
    raise RuntimeError(f"Timed out waiting for {description}")


def p99(values):
    values = sorted(values)
    return values[(99 * len(values) + 99) // 100 - 1] if values else None


def row_lock_millis():
    return int(sql("SHOW GLOBAL STATUS LIKE 'Innodb_row_lock_time';").split("\t")[1])


def run(args):
    campaign = 800_000_000_000_000_000 + secrets.randbelow(90_000_000_000_000_000)
    restart_campaign = campaign + 1
    channel = f"v21{campaign}"
    secret = secrets.token_bytes(64)
    expires = int(time.time()) + 900
    users = [campaign + 100 + i for i in range(args.requests + 1)]
    status, packages = call("GET", "packages")
    if status != 200 or not packages:
        raise RuntimeError("Local campaign catalog unavailable")
    package = packages[0]
    package_id, version, price = int(package["packageId"]), int(package["version"]), int(package["priceFen"])
    sql(f"""
        INSERT INTO ai_local_auth.d_channel_data(id,code,token_secret)
        VALUES ({campaign},'{channel}','{base64.b64encode(secret).decode()}');
        INSERT INTO ai_campaign_db.campaign(campaign_id,package_id,package_version,start_at,end_at,status,price_fen,total,available)
        VALUES ({campaign},{package_id},{version},UTC_TIMESTAMP(3)-INTERVAL 1 MINUTE,
            UTC_TIMESTAMP(3)+INTERVAL 10 MINUTE,'ACTIVE',{price},{args.stock},{args.stock}),
          ({restart_campaign},{package_id},{version},UTC_TIMESTAMP(3)-INTERVAL 1 MINUTE,
            UTC_TIMESTAMP(3)+INTERVAL 10 MINUTE,'ACTIVE',{price},1,1);
    """)
    prefix = args.redis_prefix
    try:
        payload = b"".join(redis_command("SETEX", f"{prefix}-user_login_{channel}_{user}", 900,
                                          json.dumps({"id": str(user)})) for user in users)
        result = compose("exec", "-T", "redis", "redis-cli", "--pipe", data=payload)
        if "errors: 0" not in result:
            raise RuntimeError("Unable to install local test sessions")

        def headers(user, request=None):
            result = {"code": channel, "token": signed_session(user, secret, expires)}
            if request:
                result.update({"Content-Type": "application/json", "Idempotency-Key": request})
            return result

        def submit(index, activity):
            user = users[index]
            key = f"load-{activity}-{index}"
            start = time.perf_counter()
            status, body = call("POST", "purchases", headers(user, key),
                                json.dumps({"orderType": "SECKILL", "campaignId": str(activity),
                                            "packageId": str(package_id), "packageVersion": version,
                                            "campaignPriceFen": price}))
            elapsed = round((time.perf_counter() - start) * 1000, 1)
            if status == 202:
                return "accepted", elapsed, user, key, body["purchaseNo"]
            code = body.get("code") if isinstance(body, dict) else None
            if status == 429:
                return "redis_busy" if code == "CAMPAIGN_BUSY" else "gateway_busy", elapsed, user, key, None
            if status == 409 and code == "CAMPAIGN_SOLD_OUT":
                return "sold_out", elapsed, user, key, None
            raise RuntimeError(f"Unexpected response: http={status}, code={code}")

        lock_start = row_lock_millis()
        started = time.perf_counter()
        with ThreadPoolExecutor(max_workers=args.workers) as pool:
            results = list(pool.map(lambda i: submit(i, campaign), range(args.requests)))
        totals = Counter(row[0] for row in results)
        accepted = [row for row in results if row[0] == "accepted"]
        if not accepted or len(accepted) > args.stock:
            raise RuntimeError(f"Unexpected admissions: {totals}")
        elapsed = round(time.perf_counter() - started, 2)
        lock_millis = row_lock_millis() - lock_start

        def order_delays():
            result = sql(f"""
                SELECT TIMESTAMPDIFF(MICROSECOND,p.created_at,o.created_at) DIV 1000
                  FROM ai_campaign_db.campaign_reservation r
                  JOIN ai_campaign_db.purchase_request p USING(purchase_no)
                  JOIN ai_order_db.orders o USING(purchase_no)
                 WHERE r.campaign_id={campaign} AND o.status='PENDING_PAYMENT';
            """).splitlines()
            return [int(row) for row in result] if len(result) == len(accepted) else None

        delays = wait_for("all accepted orders", order_delays)
        remaining = int(sql(f"SELECT available FROM ai_campaign_db.campaign WHERE campaign_id={campaign};"))
        if remaining + len(accepted) != args.stock:
            raise RuntimeError("Inventory does not reconcile")
        print(json.dumps({"campaign": str(campaign), "requests": args.requests, "workers": args.workers,
                          **{key: totals[key] for key in ("accepted", "gateway_busy", "redis_busy", "sold_out")},
                          "remaining": remaining, "elapsed_s": elapsed,
                          "mysql_global_row_lock_wait_ms": lock_millis,
                          "acceptance_p99_ms": p99([row[1] for row in accepted]),
                          "order_create_p99_ms": p99(delays)}), flush=True)

        def sample_payment(user, key, purchase):
            status, view = call("GET", f"purchases/{key}", headers(user))
            if status != 200 or view["purchaseNo"] != purchase or not view["orderNo"]:
                raise RuntimeError("Gateway cannot read the accepted order")
            order = int(view["orderNo"])
            status, _ = call("POST", f"orders/{order}/payments", headers(user))
            if status != 200:
                raise RuntimeError(f"Mock payment failed: {status}")
            wait_for("one grant and sale", lambda: sql(f"""
                SELECT COUNT(*) FROM ai_campaign_db.campaign_reservation r
                  JOIN ai_order_db.orders o USING(purchase_no)
                  JOIN ai_creation_db.credit_ledger l ON l.biz_id=o.order_no AND l.biz_type='ORDER' AND l.action='GRANT'
                 WHERE r.purchase_no={int(purchase)} AND r.status='SOLD' AND o.fulfillment_status='GRANTED';
            """) == "1")

        sample_payment(*accepted[0][2:])
        print("PASS: gateway payment, RocketMQ sale and one credit grant", flush=True)
        if args.restart:
            try:
                compose("stop", "order")
                pending = submit(args.requests, restart_campaign)
                if pending[0] != "accepted":
                    raise RuntimeError("Could not accept the restart purchase")
                purchase = int(pending[-1])
                wait_for("sent CREATE while Order is offline", lambda: sql(
                    f"SELECT state FROM ai_campaign_db.outbox_event WHERE topic='ai-order-create' AND biz_id='{purchase}';") == "SENT")
                original_event = sql(
                    f"SELECT event_id FROM ai_campaign_db.outbox_event WHERE topic='ai-order-create' AND biz_id='{purchase}';")
                compose("stop", "campaign")
            finally:
                compose("up", "-d", "--wait", "--no-deps", "order", "campaign")
            wait_for("order after restart", lambda: sql(
                f"SELECT status FROM ai_order_db.orders WHERE purchase_no={purchase};") == "PENDING_PAYMENT")
            sample_payment(*pending[2:])
            if sql(f"SELECT event_id FROM ai_campaign_db.outbox_event WHERE topic='ai-order-create' AND biz_id='{purchase}';") != original_event:
                raise RuntimeError("Restart recovery created a new CREATE event")
            print("PASS: accepted purchase survives Campaign and Order stop and restart", flush=True)
    finally:
        sql(f"DELETE FROM ai_local_auth.d_channel_data WHERE id={campaign} AND code='{channel}';")
        keys = [f"{prefix}-channel_data_{channel}", *(f"{prefix}-user_login_{channel}_{user}" for user in users)]
        compose("exec", "-T", "redis", "redis-cli", "--pipe",
                data=b"".join(redis_command("UNLINK", key) for key in keys))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--requests", type=int, default=10000)
    parser.add_argument("--stock", type=int, default=1000)
    parser.add_argument("--workers", type=int, default=32)
    parser.add_argument("--redis-prefix", default="lingcanvas")
    parser.add_argument("--restart", action="store_true")
    options = parser.parse_args()
    if not (1 <= options.stock <= options.requests <= 10000 and 1 <= options.workers <= 128):
        parser.error("Require 1 <= stock <= requests <= 10000 and 1 <= workers <= 128")
    run(options)
