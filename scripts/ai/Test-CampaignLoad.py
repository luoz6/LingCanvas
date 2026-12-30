"""Local Compose only. Use expiring sessions for a throwaway channel and keep trade evidence."""
import argparse
import base64
import csv
import tempfile
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import hashlib
import heapq
import hmac
import http.client
import json
import os
from pathlib import Path
import random
import secrets
import subprocess
import threading
import time
from typing import NamedTuple
from urllib.parse import urlencode

import campaign_load_engine as f11_engine


ROOT = Path(__file__).resolve().parents[2]
COMPOSE = ["docker", "compose", "-f", str(ROOT / "deploy/ai/compose.yaml"), "--profile", "ai"]
THREAD = threading.local()
GATEWAY_PORT = 16085
CAMPAIGN_PORT = 16101


class PurchaseOutcome(NamedTuple):
    user: str
    request: str
    mode: str
    queue: str
    rejection: str
    reservation: str
    order: str
    order_ms: str
    reserve_ms: str


def compose(*args, data=None):
    return subprocess.run([*COMPOSE, *args], input=data, stdout=subprocess.PIPE,
                          check=True, cwd=ROOT).stdout.decode().rstrip("\r\n")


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


def call(method, path, headers=None, body=None, *, require_no_store=False):
    if not hasattr(THREAD, "connection"):
        THREAD.connection = http.client.HTTPConnection("127.0.0.1", GATEWAY_PORT, timeout=15)
    THREAD.connection.request(method, "/api/" + path, body, headers or {})
    response = THREAD.connection.getresponse()
    raw = response.read()
    THREAD.retry_after = response.headers.get("Retry-After", "")
    if require_no_store:
        directives = response.headers.get("Cache-Control", "").lower().split(",")
        if "no-store" not in {directive.strip() for directive in directives}:
            raise RuntimeError(f"Purchase status response lacks Cache-Control: no-store (HTTP {response.status})")
    try:
        body = json.loads(raw) if raw else None
    except ValueError:
        body = None
    return response.status, body


def queue_operation(campaign, action, key, method="POST", operation=None):
    connection = http.client.HTTPConnection("127.0.0.1", CAMPAIGN_PORT, timeout=15)
    try:
        connection.request(method, f"/internal/campaign-queue/{campaign}/{action}",
                           json.dumps(operation) if operation else None, headers={
            "Content-Type": "application/json",
            "X-AI-Internal": os.environ["AI_INTERNAL_KEY"],
            "X-Campaign-Ops-Key": os.environ[key],
        })
        response = connection.getresponse()
        raw = response.read()
        if response.status != 200:
            raise RuntimeError(f"Queue {action} failed for {campaign}: HTTP {response.status}")
        return json.loads(raw)
    finally:
        connection.close()


def queue_drained(campaign, epoch, remaining, active, environment, variant):
    pending = sql(f"""
        SELECT (SELECT COUNT(*) FROM ai_campaign_db.campaign_projection_task
                 WHERE campaign_id={campaign} AND state IN ('PENDING','RUNNING'))
             OR NOT EXISTS (
                 SELECT 1 FROM ai_campaign_db.campaign_admission_control a
                 LEFT JOIN ai_campaign_db.campaign_queue_bucket b USING(campaign_id,epoch)
                 WHERE a.campaign_id={campaign} AND a.epoch={epoch} AND a.queued=0
                 GROUP BY a.campaign_id,a.bucket_count
                 HAVING COUNT(b.bucket_no)=IF(a.bucket_count=1,0,a.bucket_count)
                    AND COALESCE(SUM(b.queued),0)=0);
    """)
    if pending != "0":
        return False
    keys = f"lc:{environment}:flash:v1:{{{campaign}}}:e:{epoch}:"
    commands = [("GET", "stock"), ("ZCARD", "pending"), ("HLEN", "users"), ("HLEN", "requests")]
    sample = compose("exec", "-T", "campaign-redis", "redis-cli", "--raw",
                     data="".join(f"{command} {keys}{key}\n" for command, key in commands).encode())
    # Durable releases keep their request binding. Only orphan aborts remove it.
    durable = active
    if variant == "candidate-b":
        durable = int(sql(f"SELECT COUNT(*) FROM ai_campaign_db.campaign_intent WHERE campaign_id={campaign}"))
    return sample.splitlines() == [str(remaining), "1", str(active + 1), str(durable + 1)]


@contextmanager
def broker_outage(enabled, resume_after=0):
    if not enabled and not resume_after:
        yield {}
        return
    compose("pause", "broker")
    started = time.monotonic()
    resume = threading.Event()
    summary = {}

    def restore():
        compose("unpause", "broker")
        resumed_at = time.monotonic()
        summary["pause_s"] = round(resumed_at - started, 2)
        broker = compose("ps", "-q", "broker")
        wait_for("broker health after unpause", lambda: subprocess.check_output(
            ["docker", "inspect", "--format", "{{.State.Health.Status}}", broker], text=True
        ).strip() == "healthy", timeout=60)
        summary["healthy_after_unpause_s"] = round(time.monotonic() - resumed_at, 2)

    if not resume_after:
        try:
            yield summary
        finally:
            restore()
        return

    def timed_restore():
        resume.wait(resume_after)
        restore()

    with ThreadPoolExecutor(max_workers=1) as executor:
        worker = executor.submit(timed_restore)
        try:
            yield summary
        finally:
            resume.set()
            worker.result()


def wait_for(description, fn, timeout=90):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        value = fn()
        if value:
            return value
        time.sleep(0.5)
    raise RuntimeError(f"Timed out waiting for {description}")


def p99(values):
    return percentile(values, 99)


def percentile(values, percent):
    ordered = sorted(values)
    return ordered[(percent * len(ordered) + 99) // 100 - 1] if ordered else None


def latency_summary(values):
    return {f"p{percent}": percentile(values, percent) for percent in (50, 95, 99)}


def row_lock_millis():
    return int(sql("SHOW GLOBAL STATUS LIKE 'Innodb_row_lock_time';").split("\t")[1])


def timer_sample(metric, tags=()):
    connection = http.client.HTTPConnection("127.0.0.1", CAMPAIGN_PORT, timeout=2)
    try:
        query = urlencode([("tag", tag) for tag in tags])
        connection.request("GET", f"/actuator/metrics/{metric}" + ("?" + query if query else ""))
        response = connection.getresponse()
        if response.status != 200:
            return None
        counts = {sample["statistic"]: sample["value"] for sample in json.load(response)["measurements"]}
        return counts["COUNT"], counts.get("TOTAL_TIME")
    except (OSError,http.client.HTTPException,KeyError,ValueError):
        return None
    finally:
        connection.close()


CAMPAIGN_TIMERS = {
    "pool_acquire": ("hikaricp.connections.acquire", ()),
    "confirm_delivery_age": ("ai.campaign.confirm.delivery.age", ()),
    "confirm_activity_wait": ("ai.campaign.confirm.wait", ()),
    "confirm_transaction": ("ai.campaign.confirm.transaction", ()),
    "confirm_commit": ("ai.campaign.confirm.commit", ()),
    "confirm_busy": ("ai.campaign.confirm.busy", ()),
    "confirm_redeliveries": ("ai.campaign.confirm.redeliveries", ()),
    "confirm_tx_rollback": ("ai.campaign.confirm.tx.rollback", ()),
    "confirm_outcome_unknown": ("ai.campaign.confirm.tx.outcome.unknown", ()),
    "confirm_admission_rejected": ("ai.campaign.confirm.tx.admission.rejected", ()),
    "confirm_rollback_first_impact": ("ai.campaign.confirm.rollback.first.impact", ()),
    "confirm_rollback_total_impact": ("ai.campaign.confirm.rollback.total.impact", ()),
    "confirm_quarantine_success": ("ai.campaign.confirm.quarantine.success", ()),
    "confirm_db_permit": ("ai.campaign.db.wait", ("work:CONFIRM",)),
    "confirm_stock_transaction": ("ai.campaign.confirm.stock", ()),
    "relay_claim_db": ("ai.outbox.db", ("phase:claim",)),
    "relay_start_db": ("ai.outbox.db", ("phase:start",)),
    "relay_finish_db": ("ai.outbox.db", ("phase:finish",)),
    "relay_claim_permit": ("ai.outbox.db.wait", ("phase:claim",)),
    "relay_start_permit": ("ai.outbox.db.wait", ("phase:start",)),
    "relay_finish_permit": ("ai.outbox.db.wait", ("phase:finish",)),
    "relay_confirm_publish": ("ai.outbox.publish", ("topic:confirm", "outcome:sent")),
    "relay_create_publish": ("ai.outbox.publish", ("topic:create", "outcome:sent")),
}


def sample_campaign_timers():
    return {name: timer_sample(*meter) for name, meter in CAMPAIGN_TIMERS.items()}


def timer_deltas(before, after):
    results = {}
    for name, end in after.items():
        if end is None:
            continue
        start = before[name] or (0, 0)
        if end[1] is None:
            results[name] = {"count": int(end[0] - start[0])}
        elif end[0] > start[0] and end[1] >= start[1]:
            count = int(end[0] - start[0])
            results[name] = {"count": count, "mean_ms": round((end[1] - start[1]) * 1000 / count, 3)}
    return results


def trade_stage_summary(campaign):
    rows = sql(f"""
        WITH trade_events AS (
            SELECT e.topic,e.event_id,e.state,e.attempts,e.lease_version,e.last_error,e.created_at,e.updated_at,
                   r.created_at AS business_created,c.processed_at AS consumed
              FROM ai_campaign_db.campaign_intent i
              JOIN ai_campaign_db.outbox_event e ON e.biz_id=CAST(i.purchase_no AS CHAR) AND e.topic='ai-campaign-confirm'
              LEFT JOIN ai_campaign_db.campaign_reservation r ON r.purchase_no=i.purchase_no
              LEFT JOIN ai_campaign_db.consumed_event c ON c.event_id=e.event_id AND c.consumer_group='campaign-confirm'
             WHERE i.campaign_id={campaign}
            UNION ALL
            SELECT e.topic,e.event_id,e.state,e.attempts,e.lease_version,e.last_error,e.created_at,e.updated_at,
                   o.created_at,c.processed_at
              FROM ai_campaign_db.campaign_reservation r
              JOIN ai_campaign_db.outbox_event e ON e.biz_id=CAST(r.purchase_no AS CHAR) AND e.topic='ai-order-create'
              LEFT JOIN ai_order_db.orders o ON o.purchase_no=r.purchase_no
              LEFT JOIN ai_order_db.consumed_event c ON c.event_id=e.event_id AND c.consumer_group='order-create'
             WHERE r.campaign_id={campaign}
        )
        SELECT topic,state,attempts,lease_version,COALESCE(last_error,'-'),
               IF(state='SENT' AND attempts=1 AND lease_version=1,
                  TIMESTAMPDIFF(MICROSECOND,created_at,updated_at) DIV 1000,NULL),
               TIMESTAMPDIFF(MICROSECOND,created_at,consumed) DIV 1000,
               IF(business_created>=consumed,TIMESTAMPDIFF(MICROSECOND,consumed,business_created) DIV 1000,NULL)
          FROM trade_events;
    """).splitlines()
    topics = {}
    for line in rows:
        topic, state, attempts, version, error, *stages = line.split("\t")
        item = topics.setdefault(topic, {"states": Counter(), "errors": Counter(), "retried": 0, "reclaimed": 0,
                                         "latencies": {"initial_send_recorded": [], "consume_recorded": [],
                                                       "consume_to_business_insert": []}})
        item["states"][state] += 1
        if error != "-":
            item["errors"][error] += 1
        item["retried"] += int(attempts) > 1
        item["reclaimed"] += int(version) > 1
        for samples, delay in zip(item["latencies"].values(), stages):
            if delay != "NULL":
                samples.append(int(delay))
    for item in topics.values():
        item["latency_ms"] = {name: {"samples": len(samples), **latency_summary(samples)}
                              for name, samples in item.pop("latencies").items()}
    return topics


def seed_create_probe(count, business_id):
    topic = "ai-order-create-probe"
    compose("exec", "-T", "broker", "sh", "mqadmin", "updateTopic", "-n", "namesrv:9876",
            "-b", "127.0.0.1:10911", "-t", topic, "-r", "2", "-w", "2", "-a", "+message.type=NORMAL")
    sql(f"""
        USE ai_campaign_db;
        START TRANSACTION;
        SELECT package_id,version,price_fen,credits INTO @package,@version,@price,@credits
          FROM credit_package WHERE status='ACTIVE' ORDER BY package_id LIMIT 1;
        SET @deadline = UTC_TIMESTAMP(3)+INTERVAL 2 MINUTE;
        INSERT INTO campaign(initial_mode,campaign_id,package_id,package_version,start_at,end_at,status,price_fen,total,available)
        VALUES ('MYSQL',{business_id},@package,@version,UTC_TIMESTAMP(3),@deadline,'DRAFT',@price,1,1);
        INSERT INTO purchase_request(purchase_no,user_id,request_id,payload_hash,order_type,package_id,snapshot,reservation_id)
        WITH RECURSIVE probes(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM probes WHERE n<{count})
        SELECT {business_id}+n,{business_id},CONCAT('relay-probe-',n),UNHEX(SHA2(CONCAT({business_id},'-',n),256)),
               'SECKILL',@package,JSON_OBJECT('packageId',CAST(@package AS CHAR),'packageVersion',@version,
                   'amountFen',@price,'credits',@credits,'campaignId','{business_id}'),{business_id}+n FROM probes;
        INSERT INTO campaign_reservation(reservation_id,purchase_no,campaign_id,user_id,status,released_at,create_by)
        SELECT reservation_id,purchase_no,{business_id},user_id,'RELEASED',UTC_TIMESTAMP(3),@deadline
          FROM purchase_request WHERE purchase_no BETWEEN {business_id+1} AND {business_id+count};
        INSERT INTO outbox_event(event_id,topic,biz_id,payload)
        SELECT UUID(),'{topic}',CAST(purchase_no AS CHAR),JSON_OBJECT('payload',JSON_OBJECT(
               'purchaseNo',CAST(purchase_no AS CHAR),'userId',CAST(user_id AS CHAR),'orderType','SECKILL',
               'snapshot',snapshot,'reservationId',CAST(reservation_id AS CHAR),
               'createBy',DATE_FORMAT(@deadline,'%Y-%m-%dT%H:%i:%s.%fZ')))
          FROM purchase_request WHERE purchase_no BETWEEN {business_id+1} AND {business_id+count};
        UPDATE outbox_event SET payload=JSON_SET(payload,'$.eventId',event_id,'$.schemaVersion',1,'$.bizId',biz_id,
               '$.traceId','relay-probe-{business_id}','$.occurredAt',DATE_FORMAT(UTC_TIMESTAMP(3),'%Y-%m-%dT%H:%i:%s.%fZ'))
         WHERE topic='{topic}' AND biz_id BETWEEN '{business_id+1}' AND '{business_id+count}';
        COMMIT;
    """)
    return f"topic='{topic}' AND biz_id BETWEEN '{business_id+1}' AND '{business_id+count}'"


def run_outbox_probe(count, purchase_policy=False):
    business_id = 700_000_000_000_000_000 + secrets.randbelow(90_000_000_000_000_000)
    where = seed_create_probe(count, business_id) if purchase_policy else f"topic='ai-v0-probe' AND biz_id='{business_id}'"
    if not purchase_policy:
        sql(f"""
        USE ai_campaign_db;
        START TRANSACTION;
        INSERT INTO outbox_event(event_id,topic,biz_id,payload)
        WITH RECURSIVE probes(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM probes WHERE n<{count})
        SELECT UUID(),'ai-v0-probe','{business_id}',JSON_OBJECT('probe',n) FROM probes;
        UPDATE outbox_event SET payload=JSON_OBJECT('eventId',event_id,'schemaVersion',1,'bizId',biz_id,
            'occurredAt',DATE_FORMAT(UTC_TIMESTAMP(3),'%Y-%m-%dT%H:%i:%s.%fZ'),
            'traceId','v81-relay-{business_id}','payload','outbox-probe') WHERE {where};
        COMMIT;
        """)

    def published():
        rows = sql(f"""
            SELECT state,attempts,lease_version,
                   TIMESTAMPDIFF(MICROSECOND,created_at,updated_at) DIV 1000,
                   TIMESTAMPDIFF(MICROSECOND,MIN(created_at) OVER (),updated_at) DIV 1000
              FROM ai_campaign_db.outbox_event WHERE {where};
        """).splitlines()
        results = [row.split("\t") for row in rows]
        if len(results) != count or any(row[0] == "FAILED" for row in results):
            raise RuntimeError(f"Unexpected Outbox probe state for {business_id}")
        return results if all(row[0] == "SENT" for row in results) else None

    results = wait_for(f"all Outbox probes {business_id}", published)
    elapsed_ms = max(int(row[4]) for row in results)
    print(json.dumps({"probe": str(business_id), "purchase_policy": purchase_policy, "sent": count, "elapsed_ms": elapsed_ms,
                      "sent_per_second": round(count * 1000 / max(1, elapsed_ms), 2),
                      "enqueue_to_ack_p99_ms": p99([int(row[3]) for row in results]),
                      "multiple_attempts": sum(int(row[1]) > 1 for row in results),
                      "additional_claims": sum(int(row[2]) > 1 for row in results)}), flush=True)


def fixed_arrivals(pool, submit, campaign, count, rate, workers):
    slots = threading.BoundedSemaphore(workers)
    started = time.perf_counter()
    scheduled = []
    missed = Counter()

    def arrive(index):
        try:
            return submit(index, campaign)
        finally:
            slots.release()

    for index in range(count):
        target = started + index / rate
        delay = target - time.perf_counter()
        if delay > 0:
            time.sleep(delay)
        if time.perf_counter() >= target + 1 / rate:
            missed["client_missed_tick"] += 1
        elif not slots.acquire(blocking=False):
            missed["client_saturated"] += 1
        else:
            scheduled.append(pool.submit(arrive,index))
    return [future.result() for future in scheduled], missed


@contextmanager
def live_status_polling(qps, fetch):
    if not qps:
        yield lambda *_: None, {}
        return

    ready = []
    changed = threading.Condition()
    stopped = False
    outcomes = Counter()
    windows = Counter()
    delays = []
    lags = []
    summary = {}

    def add(user, key, purchase):
        started = time.monotonic()
        with changed:
            if stopped:
                return
            heapq.heappush(ready, (started + random.uniform(0.3, 0.8), user, key, purchase, started + 30, 0))
            changed.notify()

    def poll():
        next_query = 0
        while True:
            with changed:
                if stopped:
                    return
                if not ready:
                    changed.wait()
                    continue
                due, user, key, purchase, expires, attempt = ready[0]
                wait = min(expires, max(due, next_query)) - time.monotonic()
                if wait > 0:
                    changed.wait(wait)
                    continue
                heapq.heappop(ready)
            started = time.monotonic()
            if started >= expires:
                outcomes["window_expired"] += 1
                continue
            status, state = fetch(user, key, purchase)
            next_query = started + 1 / qps
            elapsed = (time.monotonic() - started) * 1000
            delays.append(round(elapsed, 1))
            lags.append(round((started - due) * 1000, 1))
            windows[int(started)] += 1
            outcomes[f"http_{status}"] += 1
            if state in ("PAID", "CLOSED", "REJECTED"):
                continue
            ceiling = (1, 2, 4, 5)[min(attempt, 3)]
            delay = ceiling * random.uniform(0.5, 1)
            retry = THREAD.retry_after
            if retry.isdecimal() and int(retry) >= delay:
                delay = int(retry) + random.uniform(0, 0.5)
            with changed:
                heapq.heappush(ready, (time.monotonic() + delay, user, key, purchase, expires, attempt + 1))

    with ThreadPoolExecutor(max_workers=1) as executor:
        worker = executor.submit(poll)
        try:
            yield add, summary
        finally:
            with changed:
                stopped = True
                changed.notify()
            worker.result()
            summary.update({"qps_cap": qps, "outcomes": dict(outcomes), "max_queries_per_second": max(windows.values(), default=0),
                            "request_ms": latency_summary(delays), "client_schedule_delay_ms": latency_summary(lags),
                            "pending_on_stop": len(ready)})


@contextmanager
def monitor_order_backlog(campaign):
    stop = threading.Event()
    peaks = {"outbox_backlog_peak": 0, "outbox_oldest_ms_peak": 0, "outbox_samples": 0,
             "confirm_outbox_backlog_peak": 0, "confirm_outbox_oldest_ms_peak": 0}

    def poll():
        while not stop.is_set():
            rows = sql(f"""
                WITH campaign_events AS (
                    SELECT e.topic,e.created_at,e.state
                      FROM ai_campaign_db.campaign_reservation r JOIN ai_campaign_db.outbox_event e
                        ON e.topic='ai-order-create' AND e.biz_id=CAST(r.purchase_no AS CHAR)
                     WHERE r.campaign_id={campaign}
                    UNION ALL
                    SELECT e.topic,e.created_at,e.state
                      FROM ai_campaign_db.campaign_intent i JOIN ai_campaign_db.outbox_event e
                        ON e.topic='ai-campaign-confirm' AND e.biz_id=CAST(i.purchase_no AS CHAR)
                     WHERE i.campaign_id={campaign}
                )
                SELECT topic,COUNT(*),MAX(TIMESTAMPDIFF(MICROSECOND,created_at,UTC_TIMESTAMP(3)) DIV 1000)
                  FROM campaign_events WHERE state IN ('PENDING','SENDING') GROUP BY topic;
            """)
            for row in rows.splitlines():
                topic, count, age = row.split("\t")
                prefix = "confirm_" if topic == "ai-campaign-confirm" else ""
                count_key, age_key = prefix + "outbox_backlog_peak", prefix + "outbox_oldest_ms_peak"
                peaks[count_key] = max(peaks[count_key], int(count))
                peaks[age_key] = max(peaks[age_key], int(age))
            peaks["outbox_samples"] += 1
            stop.wait(1)

    with ThreadPoolExecutor(max_workers=1) as sampler:
        poller = sampler.submit(poll)
        try:
            yield peaks
        finally:
            stop.set()
            poller.result()


def jmeter_purchases(args, campaign, channel, users, headers, product, version, price, classify):
    # Keep short-lived fixture sessions out of process arguments, JTLs and the repo.
    java = Path(os.environ["JAVA_HOME"]) / "bin" / ("java.exe" if os.name == "nt" else "java")
    plan = Path(__file__).with_name("CampaignPurchase.jmx")
    with tempfile.TemporaryDirectory(prefix="campaign-jmeter-") as work:
        buyers = Path(work) / "buyers.csv"
        with buyers.open("w", encoding="ascii", newline="") as out:
            writer = csv.writer(out)
            for i in range(args.requests):
                writer.writerow((i, headers(users[i])["token"]))
        params = dict(buyers=buyers, workers=args.workers, qps=args.arrival_rate,
                      port=GATEWAY_PORT, activity=campaign, product=product, version=version,
                      price=price, channel=channel, sample_variables="idx,purchase,reason")
        cmd = [str(java), "-jar", str(args.jmeter.resolve()), "-n", "-t", str(plan.resolve()),
               "-l", "purchases.csv", "-j", "jmeter.log", *[f"-J{k}={v}" for k,v in params.items()]]
        subprocess.run(cmd, cwd=work, check=True, timeout=args.duration + 180)
        if " ERROR " in (Path(work) / "jmeter.log").read_text(encoding="utf-8", errors="replace"):
            raise RuntimeError("JMeter reported a test plan error")
        with (Path(work) / "purchases.csv").open(encoding="utf-8", newline="") as stream:
            samples = list(csv.DictReader(stream))
        if sorted(int(row["idx"]) for row in samples) != list(range(args.requests)):
            raise RuntimeError("Missing or repeated JMeter request index")
        results = []
        for row in samples:
            idx = int(row["idx"])
            status = int(row["responseCode"]) if row["responseCode"].isdecimal() else 0
            results.append(classify(status, {"purchaseNo": row["purchase"], "code": row["reason"]},
                                    int(row["elapsed"]), users[idx], f"load-{campaign}-{idx}"))
        first = min(int(r["timeStamp"]) for r in samples)
        last = max(int(r["timeStamp"]) for r in samples)
        completed = max(int(r["timeStamp"]) + int(r["elapsed"]) for r in samples)
        span = (last - first) / 1000
        print(json.dumps({"phase": "jmeter", "samples": len(samples), "send_span_s": span,
                          "actual_qps": round((len(samples)-1)/span,2) if span else None}), flush=True)
        # Exclude JVM startup and teardown while retaining any real post-response drain time.
        now, wall = time.perf_counter(), time.time()
        return results, now - (wall - first/1000), now - (wall - completed/1000)


def run(args):
    campaign = 800_000_000_000_000_000 + secrets.randbelow(90_000_000_000_000_000)
    restart_campaign = campaign + 1
    channel = f"v21{campaign}"
    secret = secrets.token_bytes(64)
    ttl = max(900, args.duration + 600)
    expires = int(time.time()) + ttl
    users = range(campaign + 100, campaign + 101 + args.requests + args.sold_out_probes)
    status, packages = call("GET", "packages")
    if status != 200 or not packages:
        raise RuntimeError("Local campaign catalog unavailable")
    package = packages[0]
    package_id, version, price = int(package["packageId"]), int(package["version"]), int(package["priceFen"])
    start_delay = 10 if args.mode == "REDIS_MQ" else -60
    end_delay = max(args.duration + 180, 600)
    sql(f"""
        INSERT INTO ai_local_auth.d_channel_data(id,code,token_secret)
        VALUES ({campaign},'{channel}','{base64.b64encode(secret).decode()}');
        INSERT INTO ai_campaign_db.campaign(initial_mode,campaign_id,package_id,package_version,start_at,end_at,status,price_fen,total,available)
        VALUES ('{args.mode}',{campaign},{package_id},{version},TIMESTAMPADD(SECOND,{start_delay},UTC_TIMESTAMP(3)),
            TIMESTAMPADD(SECOND,{end_delay},UTC_TIMESTAMP(3)),'ACTIVE',{price},{args.stock},{args.stock}),
          ('{args.mode if args.restart else "MYSQL"}',{restart_campaign},{package_id},{version},TIMESTAMPADD(SECOND,{start_delay},UTC_TIMESTAMP(3)),
            TIMESTAMPADD(SECOND,{end_delay},UTC_TIMESTAMP(3)),'ACTIVE',{price},1,1);
    """)
    prefix = args.redis_prefix
    try:
        def ready_epoch(activity):
            value = sql(f"""
                SELECT epoch FROM ai_campaign_db.campaign_runtime
                 WHERE campaign_id={activity} AND mode='REDIS_MQ' AND state='OPEN';
            """)
            return int(value) if value else None

        epoch = None
        if args.mode == "REDIS_MQ":
            epoch = wait_for("automatic Redis warmup", lambda: ready_epoch(campaign), timeout=30)
            if args.restart:
                wait_for("restart campaign warmup", lambda: ready_epoch(restart_campaign), timeout=30)
        payload = b"".join(redis_command("SETEX", f"{prefix}-user_login_{channel}_{user}", ttl,
                                          json.dumps({"id": str(user)})) for user in users)
        result = compose("exec", "-T", "redis", "redis-cli", "--pipe", data=payload)
        if "errors: 0" not in result:
            raise RuntimeError("Unable to install local test sessions")

        def headers(user, request=None):
            result = {"code": channel, "token": signed_session(user, secret, expires)}
            if request:
                result.update({"Content-Type": "application/json", "Idempotency-Key": request})
            return result

        def submit(index, activity, *, request_id=None, quoted_price=None):
            user = users[index]
            key = request_id if request_id is not None else f"load-{activity}-{index}"
            start = time.perf_counter()
            try:
                status, body = call("POST", "purchases", headers(user, key),
                                    json.dumps({"orderType": "SECKILL", "campaignId": str(activity),
                                                "packageId": str(package_id), "packageVersion": version,
                                                "campaignPriceFen": price if quoted_price is None else quoted_price}))
            except (OSError, http.client.HTTPException):
                THREAD.connection.close()
                status, body = 0, None
            elapsed = round((time.perf_counter() - start) * 1000, 1)
            result = classify(status, body, elapsed, user, key)
            if activity == campaign and result[0] == "accepted":
                schedule_poll(user, key, result[-1])
            return result

        def classify(status, body, elapsed, user, key):
            purchase = body.get("purchaseNo") if isinstance(body, dict) else None
            if status == 202 and isinstance(purchase, str) and purchase.isdecimal():
                return "accepted", elapsed, user, key, purchase
            code = body.get("code") if isinstance(body, dict) else None
            if status == 429:
                return "campaign_busy" if code == "CAMPAIGN_BUSY" else "gateway_busy", elapsed, user, key, None
            if status == 409 and code == "CAMPAIGN_SOLD_OUT":
                return "sold_out", elapsed, user, key, None
            if status == 503 and code == "CAMPAIGN_ADMISSION_UNAVAILABLE":
                return "admission_unavailable", elapsed, user, key, None
            reason = "unknown" if status in (0, 202, 502, 504) or code == "PURCHASE_RESULT_UNKNOWN" else f"http_{status}:{code}"
            return reason, elapsed, user, key, None

        def read_purchase(user, key, purchase):
            status, view = call("GET", f"purchases/{key}", headers(user), require_no_store=True)
            if status in (429, 503):
                return None
            if status != 200 or not view or view.get("purchaseNo") != purchase or view.get("requestId") != key:
                raise RuntimeError(f"Purchase {purchase} cannot be queried by its original request key: HTTP {status}")
            return view

        live_terminals = {}
        live_terminal_times = {}

        def poll_purchase(user, key, purchase):
            status, view = call("GET", f"purchases/{key}", headers(user), require_no_store=True)
            if status in (429, 503):
                return status, None
            if status != 200 or not view or view.get("purchaseNo") != purchase or view.get("requestId") != key:
                raise RuntimeError(f"Live poll failed for purchase {purchase}: HTTP {status}")
            if (args.live_terminal_probes and view["orderStatus"] == "PENDING_PAYMENT"
                    and purchase not in live_terminals and len(live_terminals) < 2):
                action, expected = ("payments", 200) if not live_terminals else ("cancel", 202)
                retry_after = THREAD.retry_after
                sent_at = round(time.perf_counter() - started, 2)
                result, _ = call("POST", f"orders/{int(view['orderNo'])}/{action}", headers(user))
                THREAD.retry_after = retry_after
                if result != expected:
                    raise RuntimeError(f"Live {action} failed for purchase {purchase}: HTTP {result}")
                live_terminals[purchase] = action
                live_terminal_times[action] = sent_at
            return status, view["orderStatus"]

        def drained_purchases():
            result = sql(f"""
                SELECT p.purchase_no,p.user_id,p.request_id,p.admission_mode,COALESCE(i.state,'-'),
                       COALESCE(i.reason,'-'),COALESCE(r.status,'-'),COALESCE(o.status,'-'),
                       TIMESTAMPDIFF(MICROSECOND,COALESCE(i.accepted_at,p.created_at),o.created_at) DIV 1000,
                       TIMESTAMPDIFF(MICROSECOND,COALESCE(i.accepted_at,p.created_at),r.created_at) DIV 1000
                  FROM ai_campaign_db.purchase_request p
                  LEFT JOIN ai_campaign_db.campaign_intent i USING(purchase_no)
                  LEFT JOIN ai_campaign_db.campaign_reservation r USING(purchase_no)
                  LEFT JOIN ai_order_db.orders o USING(purchase_no)
                 WHERE p.user_id BETWEEN {users[0]} AND {users[args.requests-1]}
                   AND p.request_id LIKE 'load-{campaign}-%';
            """).splitlines()
            rows = {}
            for line in result:
                number, *columns = line.split("\t")
                rows[number] = PurchaseOutcome(*columns)
            for number, (user, key) in accepted_numbers.items():
                if number not in rows or rows[number][:3] != (str(user), key, args.mode):
                    raise RuntimeError(f"Accepted purchase {number} missing or mismatched in MySQL")
            for number, outcome in rows.items():
                if outcome.mode != args.mode:
                    raise RuntimeError(f"Purchase {number} routed to {outcome.mode}")
                if outcome.queue == "REJECTED":
                    if outcome.rejection == "-" or outcome.reservation != "-" or outcome.order != "-":
                        raise RuntimeError(f"Rejected purchase {number} has invalid trade state")
                    continue
                if (epoch and outcome.queue != "CONFIRMED") or outcome.reservation == "-" or outcome.order == "-":
                    return None
            return (rows,)

        if epoch:
            wait_for("campaign opening", lambda: sql(f"""
                SELECT start_at<=UTC_TIMESTAMP(3) FROM ai_campaign_db.campaign WHERE campaign_id={campaign};
            """) == "1", timeout=20)

        lock_start = row_lock_millis()
        timers_before = sample_campaign_timers()
        with broker_outage(args.expire_in_queue, args.broker_pause_seconds) as broker_summary, \
                monitor_order_backlog(campaign) as backlog, \
                live_status_polling(args.live_poll_qps, poll_purchase) as (schedule_poll, live_poll_summary):
            if args.jmeter:
                results, started, admitted_at = jmeter_purchases(
                    args, campaign, channel, users, headers, package_id, version, price, classify)
                missed = Counter()
            else:
                started = time.perf_counter()
                with ThreadPoolExecutor(max_workers=args.workers) as pool:
                    if args.arrival_rate:
                        results, missed = fixed_arrivals(pool,submit,campaign,args.requests,args.arrival_rate,args.workers)
                    else:
                        results = list(pool.map(lambda i: submit(i, campaign), range(args.requests)))
                        missed = Counter()
                admitted_at = time.perf_counter()
            totals = Counter(row[0] for row in results)
            accepted = [row for row in results if row[0] == "accepted"]
            accepted_numbers = {number: (user, key) for _, _, user, key, number in accepted}
            if len(accepted_numbers) != len(accepted):
                raise RuntimeError("Distinct fixture requests shared a purchase number")
            print(json.dumps({"phase": "http", "mode": args.mode, "campaign": str(campaign),
                              "responses": totals, "sent_requests": len(results), **missed}), flush=True)
            if args.expire_in_queue:
                if len(accepted) != args.requests:
                    raise RuntimeError("Queue expiry probe did not accept every fixture request")
                for _, _, user, key, purchase in accepted:
                    view = read_purchase(user, key, purchase)
                    if not view or view["orderStatus"] != "QUEUED" or view["orderNo"]:
                        raise RuntimeError("Queue expiry probe could not observe QUEUED during the outage")
                print(json.dumps({"phase": "broker_paused", "campaign": str(campaign),
                                  "gateway_queued_lookups": len(accepted)}), flush=True)
            rows, = wait_for("purchase outcomes", drained_purchases)
            orders_ready_at = time.perf_counter()
        orders = {number for number, outcome in rows.items() if outcome.order != "-"}
        order_delays = [int(rows[number].order_ms) for number in orders]
        reserve_delays = [int(outcome.reserve_ms) for outcome in rows.values() if outcome.reserve_ms != "NULL"]
        rejections = Counter(outcome.rejection for outcome in rows.values() if outcome.queue == "REJECTED")
        if args.expire_in_queue and (orders or rejections != {"QUEUE_EXPIRED": args.requests}):
            raise RuntimeError(f"Unexpected outcomes after broker outage: {rejections}")
        if args.expire_in_queue:
            # Send the retained message body through the isolated broker after the deadline.
            purchase = accepted[0][-1]
            event_id, body = sql(f"""
                SELECT event_id,payload FROM ai_campaign_db.outbox_event
                 WHERE topic='ai-campaign-confirm' AND biz_id='{purchase}';
            """).split("\t", 1)
            if str(json.loads(body)["eventId"]) != event_id:
                raise RuntimeError("Stored confirmation envelope does not match the outbox event")
            compose("exec", "-T", "broker", "sh", "mqadmin", "sendMessage", "-n", "namesrv:9876",
                    "-t", "ai-campaign-confirm", "-k", purchase, "-p", body)
            wait_for("broker delivery of the expired confirmation", lambda: sql(f"""
                SELECT COUNT(*) FROM ai_campaign_db.consumed_event
                 WHERE consumer_group='campaign-confirm' AND event_id='{event_id}';
            """) == "1")
            if drained_purchases() != (rows,):
                raise RuntimeError("Late confirmation changed the expired purchase outcomes")
            print(json.dumps({"phase": "late_confirmation", "campaign": str(campaign),
                              "event_id": event_id, "purchase": purchase, "order_created": False}), flush=True)
        elapsed = round(admitted_at-started,2)
        lock_millis = row_lock_millis() - lock_start
        timers = timer_deltas(timers_before, sample_campaign_timers())
        def inventory_snapshot():
            total, remaining, reserved, sold, released, active_users = map(int, sql(f"""
            SELECT c.total,c.available,COUNT(CASE WHEN r.status='RESERVED' THEN 1 END),
                   COUNT(CASE WHEN r.status='SOLD' THEN 1 END),
                   COUNT(CASE WHEN r.status='RELEASED' THEN 1 END),
                   COUNT(DISTINCT CASE WHEN r.status IN ('RESERVED','SOLD') THEN r.user_id END)
              FROM ai_campaign_db.campaign c
              LEFT JOIN ai_campaign_db.campaign_reservation r USING(campaign_id)
             WHERE c.campaign_id={campaign} GROUP BY c.campaign_id,c.total,c.available;
            """).split("\t"))
            if (remaining < 0 or remaining + reserved + sold != total or total != args.stock
                    or reserved + sold + released != len(orders) or active_users != reserved + sold):
                raise RuntimeError("Inventory or active users do not reconcile")
            if epoch and not queue_drained(campaign, epoch, remaining, active_users, args.ai_env, args.variant):
                return None
            return {"remaining": remaining, "reserved": reserved, "sold": sold, "released": released}

        inventory = wait_for("stock, bindings and projection drain", inventory_snapshot)
        print(json.dumps({"mode": args.mode, "campaign": str(campaign), "requests": args.requests, "workers": args.workers,
                          "offered_qps": args.arrival_rate, "offer_duration_s": args.duration if args.arrival_rate else None,
                          "sent_requests": len(results), **missed,
                          **{key: totals[key] for key in ("accepted", "gateway_busy", "campaign_busy", "sold_out")},
                          "offered_acceptance_ratio": round(len(accepted)/args.requests,4),
                          **inventory, "elapsed_s": elapsed, "responses": totals,
                          "durable_purchases": len(rows), "durable_without_202": len(rows.keys() - accepted_numbers.keys()),
                          "queue_rejections": rejections, "order_states": Counter(rows[number].order for number in orders),
                          "mysql_global_row_lock_wait_ms": lock_millis,
                          "campaign_pool_acquire_mean_ms": timers.get("pool_acquire", {}).get("mean_ms"),
                          "campaign_timers": timers, "trade_event_stages": trade_stage_summary(campaign),
                          "live_status_polls": live_poll_summary,
                          "broker_outage": broker_summary,
                          "live_terminal_request_at_s": live_terminal_times,
                          **backlog, "orders_confirmed": len(orders), "order_drain_s": round(orders_ready_at-admitted_at,2),
                          "orders_per_second_with_drain": round(len(orders)/max(0.001,orders_ready_at-started),2),
                          "acceptance_p99_ms": p99([row[1] for row in accepted]),
                          "rejection_p99_ms": {reason: p99([row[1] for row in results if row[0] == reason])
                                               for reason in ("gateway_busy", "campaign_busy", "sold_out")},
                          "admission_ms": {reason: latency_summary([row[1] for row in results if row[0] == reason])
                                           for reason in totals},
                          "reservation_ms": latency_summary(reserve_delays),
                          "order_create_ms": latency_summary(order_delays)}), flush=True)

        if args.sold_out_probes:
            if inventory["remaining"] != 0:
                raise RuntimeError("Sold-out probes require the initial load to exhaust inventory")
            if args.stock == 1 and len(accepted) == 1:
                _, _, user, request_id, purchase = accepted[0]
                index = user - users[0]
                replay = submit(index, campaign)
                repriced = submit(index, campaign, request_id=request_id, quoted_price=price + 1)
                crossed = submit(index, restart_campaign, request_id=request_id)
                duplicate = submit(index, campaign, request_id=request_id + "-duplicate")
                if (replay[0] != "accepted" or replay[-1] != purchase
                        or repriced[0] != "http_409:IDEMPOTENCY_CONFLICT"
                        or crossed[0] != "http_409:IDEMPOTENCY_CONFLICT"
                        or duplicate[0] != "http_409:ALREADY_RESERVED"):
                    raise RuntimeError(f"Unexpected replay results: {replay[0]}, {repriced[0]}, {crossed[0]}, {duplicate[0]}")
                if sql(f"SELECT COUNT(*) FROM ai_campaign_db.purchase_request WHERE user_id={user};") != "1":
                    raise RuntimeError("Replay probes created a second purchase for the same user")
                print(json.dumps({"phase": "idempotency", "mode": args.mode, "campaign": str(campaign),
                                  "same_purchase": purchase, "same_key_changed_quote": repriced[0],
                                  "same_key_other_campaign": crossed[0], "new_key_same_user": duplicate[0]}), flush=True)
            probes = range(args.requests + 1, len(users))
            with ThreadPoolExecutor(max_workers=args.workers) as pool:
                sold_out = list(pool.map(lambda index: submit(index, campaign), probes))
            counts = Counter(row[0] for row in sold_out)
            print(json.dumps({"phase": "sold_out", "mode": args.mode, "campaign": str(campaign),
                              "responses": counts, "sold_out_ms": latency_summary(
                                  [row[1] for row in sold_out if row[0] == "sold_out"])}), flush=True)
            if not counts["sold_out"] or counts.keys() - {"sold_out", "gateway_busy", "campaign_busy"}:
                raise RuntimeError("Unexpected results on sold-out campaign")
            if sql(f"SELECT COUNT(*) FROM ai_campaign_db.purchase_request "
                   f"WHERE user_id BETWEEN {users[probes.start]} AND {users[-1]};") != "0":
                raise RuntimeError("Sold-out probes persisted a purchase")

        if args.pause:
            ops_key = "AI_CAMPAIGN_OPS_KEY"
            previous = queue_operation(campaign, "rebuild", ops_key, method="GET")
            paused = queue_operation(campaign, "pause", ops_key, operation={
                "expectedEpoch": previous["epoch"], "expectedVersion": previous["version"],
                "operator": "local-load-probe", "reason": "V8.6 admission rollback rehearsal",
            })
            if paused["state"] != "PAUSED" or paused["epoch"] != str(epoch):
                raise RuntimeError("Pause did not retain the original queue epoch")
            attempted = submit(args.requests, campaign)
            if attempted[0] != "admission_unavailable":
                raise RuntimeError(f"Paused queue returned {attempted[0]} for a new request")
            if sql(f"SELECT mode FROM ai_campaign_db.campaign_runtime WHERE campaign_id={campaign};") != "REDIS_MQ":
                raise RuntimeError("Pause changed the original campaign admission mode")
            if sql(f"SELECT COUNT(*) FROM ai_campaign_db.purchase_request WHERE user_id={users[args.requests]};") != "0":
                raise RuntimeError("Paused queue persisted the new request")
            if accepted:
                first_user = accepted[0][2]
                replay = submit(first_user - users[0], campaign)
                if replay[0] != "accepted" or replay[-1] != accepted[0][-1]:
                    raise RuntimeError("Paused queue could not replay an accepted request")
            print(json.dumps({"phase": "paused", "mode": args.mode, "campaign": str(campaign),
                              "epoch": str(epoch), "rebuild_id": paused["rebuildId"],
                              "replay_verified": bool(accepted), "new_purchase": attempted[0]}), flush=True)

        payable = []
        for _, _, user, key, purchase in accepted:
            view = wait_for(f"gateway lookup {purchase}", lambda: read_purchase(user, key, purchase), timeout=15)
            if rows[purchase].queue == "REJECTED":
                if view["orderStatus"] != "REJECTED" or view["rejectionCode"] != rows[purchase].rejection:
                    raise RuntimeError(f"Rejected purchase {purchase} returned the wrong status")
            elif view["orderStatus"] == "PENDING_PAYMENT" and purchase not in live_terminals:
                payable.append((user, key, purchase, int(view["orderNo"])))
            time.sleep(1 / args.lookup_qps)
        print(json.dumps({"gateway_202_lookups": len(accepted), "payable_at_lookup": len(payable)}), flush=True)
        if totals["unknown"] or any(reason.startswith("http_") for reason in totals):
            raise RuntimeError("Run contained ambiguous or unexpected HTTP responses")

        def verify_payment(purchase):
            wait_for("one grant and sale", lambda: sql(f"""
                SELECT COUNT(*) FROM ai_campaign_db.campaign_reservation r
                  JOIN ai_order_db.orders o USING(purchase_no)
                  JOIN ai_creation_db.credit_ledger l ON l.biz_id=o.order_no AND l.biz_type='ORDER' AND l.action='GRANT'
                 WHERE r.purchase_no={int(purchase)} AND r.status='SOLD' AND o.fulfillment_status='GRANTED';
            """) == "1", timeout=180)

        def verify_cancel(purchase):
            wait_for("sample cancellation releases stock", lambda: sql(f"""
                SELECT COUNT(*) FROM ai_campaign_db.campaign_reservation r
                  JOIN ai_order_db.orders o USING(purchase_no)
                 WHERE r.purchase_no={int(purchase)} AND r.status='RELEASED' AND o.status='CLOSED';
            """) == "1", timeout=180)

        def sample_payment(user, key, purchase):
            view = wait_for(f"payable purchase {purchase}", lambda: read_purchase(user, key, purchase), timeout=15)
            if not view["orderNo"]:
                raise RuntimeError("Gateway cannot read the accepted order")
            order = int(view["orderNo"])
            start = time.perf_counter()
            status, _ = call("POST", f"orders/{order}/payments", headers(user))
            if status != 200:
                raise RuntimeError(f"Mock payment failed: {status}")
            verify_payment(purchase)
            return round(time.perf_counter() - start, 2)

        payment_seconds = None
        live_terminal_ms = {}
        if args.live_terminal_probes:
            if set(live_terminals.values()) != {"payments", "cancel"}:
                raise RuntimeError("Both terminal actions must be accepted during the live polling window")
            for purchase, action in live_terminals.items():
                if action == "payments":
                    verify_payment(purchase)
                    sale, grant = sql(f"""
                        SELECT TIMESTAMPDIFF(MICROSECOND,o.paid_at,f.created_at) DIV 1000,
                               TIMESTAMPDIFF(MICROSECOND,o.paid_at,l.created_at) DIV 1000
                          FROM ai_order_db.orders o
                          JOIN ai_campaign_db.campaign_stock_flow f USING(reservation_id)
                          JOIN ai_creation_db.credit_ledger l ON l.biz_id=o.order_no
                         WHERE o.purchase_no={int(purchase)} AND f.operation='SELL'
                           AND l.biz_type='ORDER' AND l.action='GRANT';
                    """).split("\t")
                    live_terminal_ms.update({"payment_to_sale": int(sale), "payment_to_grant": int(grant)})
                else:
                    verify_cancel(purchase)
                    live_terminal_ms["closed_message_to_release"] = int(sql(f"""
                        SELECT TIMESTAMPDIFF(MICROSECOND,e.created_at,f.created_at) DIV 1000
                          FROM ai_order_db.orders o
                          JOIN ai_order_db.outbox_event e ON e.topic='ai-order-closed' AND e.biz_id=CAST(o.order_no AS CHAR)
                          JOIN ai_campaign_db.campaign_stock_flow f USING(reservation_id)
                         WHERE o.purchase_no={int(purchase)} AND f.operation='RELEASE';
                    """))
            paid, cancelled = 1, 1
        else:
            paid, cancelled = int(bool(payable)), int(len(payable) > 1)
            if paid:
                payment_seconds = sample_payment(*payable[0][:3])
                print("PASS: gateway payment, RocketMQ sale and one credit grant", flush=True)
            if cancelled:
                user, _, purchase, order = payable[1]
                status, _ = call("POST", f"orders/{order}/cancel", headers(user))
                if status != 202:
                    raise RuntimeError(f"Sample cancellation failed: HTTP {status}")
                verify_cancel(purchase)
        print(json.dumps({"phase": "after_terminal_probes", "mode": args.mode, "campaign": str(campaign),
                          "paid_and_granted": paid, "payment_to_sale_and_grant_s": payment_seconds,
                          "cancelled": cancelled,
                          "live_terminal_ms": live_terminal_ms,
                          **wait_for("stock after payment and cancellation", inventory_snapshot)}), flush=True)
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
                compose("start", "--wait", "--wait-timeout", "60", "order", "campaign")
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


def run_segmented(args):
    """V9.2 Stage F11 time-segmented soak & mixed-load runner with streaming JSONL, independent schedulers,
    chunked ledger reconciliation, and explicit natural-expiry verification."""
    capacity_meta = f11_engine.validate_capacity_guard(
        stock=args.stock,
        planned_requests=args.requests,
        max_holds_limit=args.max_holds_limit,
        allow_exceed_max_holds=args.allow_exceed_max_holds,
    )
    rng = random.Random(args.seed)
    campaign = 800_000_000_000_000_000 + rng.randrange(90_000_000_000_000_000)
    channel = f"v92{campaign}"
    secret = secrets.token_bytes(64)
    ttl = max(1800, args.duration + args.post_load_observe_seconds + 900)
    expires = int(time.time()) + ttl
    base_user_id = campaign + 100
    windows = f11_engine.plan_windows(
        arrival_rate=args.arrival_rate,
        duration_s=args.duration,
        window_seconds=args.window_seconds,
        base_user_id=base_user_id,
        campaign_id=campaign,
    )

    status, packages = call("GET", "packages")
    if status != 200 or not packages:
        raise RuntimeError("Local campaign catalog unavailable")
    package = packages[0]
    package_id, version, price = int(package["packageId"]), int(package["version"]), int(package["priceFen"])
    start_delay = 10 if args.mode == "REDIS_MQ" else -60
    end_delay = max(args.duration + args.post_load_observe_seconds + 600, 900)
    sql(f"""
        INSERT INTO ai_local_auth.d_channel_data(id,code,token_secret)
        VALUES ({campaign},'{channel}','{base64.b64encode(secret).decode()}');
        INSERT INTO ai_campaign_db.campaign(initial_mode,campaign_id,package_id,package_version,start_at,end_at,status,price_fen,total,available)
        VALUES ('{args.mode}',{campaign},{package_id},{version},TIMESTAMPADD(SECOND,{start_delay},UTC_TIMESTAMP(3)),
            TIMESTAMPADD(SECOND,{end_delay},UTC_TIMESTAMP(3)),'ACTIVE',{price},{args.stock},{args.stock});
    """)
    prefix = args.redis_prefix
    installed_ranges = []

    def install_window_sessions(window):
        payload = b"".join(
            redis_command("SETEX", f"{prefix}-user_login_{channel}_{uid}", ttl, json.dumps({"id": str(uid)}))
            for uid in range(window.user_start, window.user_end_exclusive)
        )
        res = compose("exec", "-T", "redis", "redis-cli", "--pipe", data=payload)
        if "errors: 0" not in res:
            raise RuntimeError(f"Unable to install Redis sessions for window {window.window_index}")
        installed_ranges.append((window.user_start, window.user_end_exclusive))

    def headers(user, request=None):
        result = {"code": channel, "token": signed_session(user, secret, expires)}
        if request:
            result.update({"Content-Type": "application/json", "Idempotency-Key": request})
        return result

    def classify_tuple(http_status, body):
        purchase = body.get("purchaseNo") if isinstance(body, dict) else None
        if http_status == 202 and isinstance(purchase, str) and purchase.isdecimal():
            return "accepted", purchase
        code = body.get("code") if isinstance(body, dict) else None
        if http_status == 429:
            return ("campaign_busy" if code == "CAMPAIGN_BUSY" else "gateway_busy"), None
        if http_status == 409 and code == "CAMPAIGN_SOLD_OUT":
            return "sold_out", None
        if http_status == 503:
            return "admission_unavailable", None
        reason = "unknown" if http_status in (0, 202, 502, 504) or code == "PURCHASE_RESULT_UNKNOWN" else f"http_{http_status}:{code}"
        return reason, None

    try:
        epoch = None
        if args.mode == "REDIS_MQ":
            def ready_epoch():
                value = sql(f"""
                    SELECT epoch FROM ai_campaign_db.campaign_runtime
                     WHERE campaign_id={campaign} AND mode='REDIS_MQ' AND state='OPEN';
                """)
                return int(value) if value else None
            epoch = wait_for("automatic Redis warmup", ready_epoch, timeout=30)
            wait_for("campaign opening", lambda: sql(f"""
                SELECT start_at<=UTC_TIMESTAMP(3) FROM ai_campaign_db.campaign WHERE campaign_id={campaign};
            """) == "1", timeout=20)

        use_terminal = (args.pay_ratio > 0.0 or args.cancel_ratio > 0.0)
        planner = f11_engine.TerminalActionPlanner(
            args.pay_ratio, args.cancel_ratio, args.natural_expiry_ratio, seed=args.seed
        )

        with f11_engine.JsonlStreamWriter(args.output_jsonl) as writer:
            def do_pay(user_id, _key, _pno, order_no):
                t0 = time.perf_counter()
                try:
                    st, _ = call("POST", f"orders/{int(order_no)}/payments", headers(user_id))
                except (OSError, http.client.HTTPException):
                    THREAD.connection.close()
                    st = 0
                return st, round((time.perf_counter() - t0) * 1000, 1)

            def do_cancel(user_id, _key, _pno, order_no):
                t0 = time.perf_counter()
                try:
                    st, _ = call("POST", f"orders/{int(order_no)}/cancel", headers(user_id))
                except (OSError, http.client.HTTPException):
                    THREAD.connection.close()
                    st = 0
                return st, round((time.perf_counter() - t0) * 1000, 1)

            terminal_scheduler = f11_engine.TerminalActionScheduler(
                planner=planner,
                qps=args.terminal_qps,
                workers=args.terminal_workers,
                pay_fn=do_pay,
                cancel_fn=do_cancel,
                writer=writer,
            )
            if use_terminal:
                terminal_scheduler.start()

            def do_poll(user_id, req_key, purchase_no):
                try:
                    st, view = call("GET", f"purchases/{req_key}", headers(user_id), require_no_store=True)
                except (OSError, http.client.HTTPException):
                    THREAD.connection.close()
                    return 0, None, None, ""
                retry_after = getattr(THREAD, "retry_after", "")
                if st != 200 or not isinstance(view, dict):
                    return st, None, None, retry_after
                return st, view.get("orderStatus"), view.get("orderNo"), retry_after

            def on_payable(user_id, req_key, purchase_no, order_no, _obs_t):
                if use_terminal:
                    terminal_scheduler.assign_and_submit(user_id, req_key, purchase_no, order_no)

            poll_scheduler = f11_engine.LiveLookupScheduler(
                qps=args.live_poll_qps,
                workers=args.live_poll_workers,
                fetch_fn=do_poll,
                on_payable=on_payable,
                seed=args.seed,
                writer=writer,
            )
            poll_scheduler.start()

            def do_submit(_idx, user_id, req_key):
                t0 = time.perf_counter()
                try:
                    st, body = call(
                        "POST",
                        "purchases",
                        headers(user_id, req_key),
                        json.dumps({
                            "orderType": "SECKILL",
                            "campaignId": str(campaign),
                            "packageId": str(package_id),
                            "packageVersion": version,
                            "campaignPriceFen": price,
                        }),
                    )
                except (OSError, http.client.HTTPException):
                    THREAD.connection.close()
                    st, body = 0, None
                elapsed_ms = round((time.perf_counter() - t0) * 1000, 1)
                reason, purchase_no = classify_tuple(st, body)
                return reason, elapsed_ms, purchase_no

            lock_start = row_lock_millis()
            timers_before = sample_campaign_timers()
            with monitor_order_backlog(campaign) as backlog, broker_outage(False, args.broker_pause_seconds) as outage:
                arrival_result = f11_engine.run_segmented_arrivals(
                    windows=windows,
                    arrival_rate=args.arrival_rate,
                    workers=args.workers,
                    submit_fn=do_submit,
                    prepare_window_fn=install_window_sessions,
                    on_accepted=lambda att: poll_scheduler.schedule(att.user_id, att.request_id, att.purchase_no, att.submit_mono_s),
                    writer=writer,
                )
                # Wait for all accepted intents/orders to drain before closing poll & terminal schedulers.
                def orders_drained():
                    pending = sql(f"""
                        SELECT COUNT(*) FROM ai_campaign_db.campaign_intent
                         WHERE campaign_id={campaign} AND state='QUEUED';
                    """)
                    if pending != "0":
                        return False
                    missing_orders = sql(f"""
                        SELECT COUNT(*) FROM ai_campaign_db.campaign_reservation r
                          LEFT JOIN ai_order_db.orders o USING(purchase_no)
                         WHERE r.campaign_id={campaign} AND o.order_no IS NULL;
                    """)
                    return missing_orders == "0"

                wait_for("segmented order creation drain", orders_drained, timeout=max(120, args.duration))
                orders_ready_at = time.perf_counter()

            # Drain all pending live-lookup polls before stopping so last-window orders are observed & assigned!
            polls_drained = poll_scheduler.drain_pending(timeout_s=max(35.0, float(args.window_seconds)))
            live_poll_summary = poll_scheduler.stop()
            terminal_summary = terminal_scheduler.drain_and_close() if use_terminal else None
            if not polls_drained:
                raise RuntimeError("Lookup drain timed out; round incomplete")

            if args.post_load_observe_seconds > 0:
                time.sleep(args.post_load_observe_seconds)

            lock_millis = row_lock_millis() - lock_start
            timers = timer_deltas(timers_before, sample_campaign_timers())
            available_stock = int(sql(f"SELECT available FROM ai_campaign_db.campaign WHERE campaign_id={campaign};"))

            def iter_ledger_chunks():
                chunk_size = args.ledger_chunk_size
                total_users = args.requests
                for offset in range(0, total_users, chunk_size):
                    u_start = base_user_id + offset
                    u_end = base_user_id + min(total_users, offset + chunk_size) - 1
                    raw_lines = sql(f"""
                        SELECT p.purchase_no, p.user_id, p.request_id, p.admission_mode,
                               COALESCE(i.state,'-'), COALESCE(i.reason,'-'),
                               COALESCE(CAST(r.reservation_id AS CHAR),''), COALESCE(r.status,''),
                               COALESCE(CAST(r.user_id AS CHAR),''), COALESCE(CAST(r.order_no AS CHAR),''),
                               COALESCE((SELECT COUNT(*) FROM ai_campaign_db.campaign_stock_flow f WHERE f.reservation_id=r.reservation_id AND f.operation='RESERVE'), 0),
                               COALESCE((SELECT COUNT(*) FROM ai_campaign_db.campaign_stock_flow f WHERE f.reservation_id=r.reservation_id AND f.operation='SELL'), 0),
                               COALESCE((SELECT COUNT(*) FROM ai_campaign_db.campaign_stock_flow f WHERE f.reservation_id=r.reservation_id AND f.operation='RELEASE'), 0),
                               COALESCE(CAST(o.order_no AS CHAR),''), COALESCE(o.status,''),
                               COALESCE(CAST(o.user_id AS CHAR),''), COALESCE(CAST(o.reservation_id AS CHAR),''),
                               COALESCE(o.amount_fen,-1), COALESCE(o.credits,-1), COALESCE(o.fulfillment_status,''),
                               COALESCE(pay.status,''), COALESCE(pay.amount_fen,-1),
                               COALESCE((SELECT COUNT(*) FROM ai_creation_db.credit_ledger l WHERE l.biz_type='ORDER' AND l.biz_id=o.order_no AND l.action='GRANT'), 0),
                               COALESCE((SELECT CAST(MIN(l.user_id) AS CHAR) FROM ai_creation_db.credit_ledger l WHERE l.biz_type='ORDER' AND l.biz_id=o.order_no AND l.action='GRANT'), ''),
                               COALESCE((SELECT SUM(l.delta_available) FROM ai_creation_db.credit_ledger l WHERE l.biz_type='ORDER' AND l.biz_id=o.order_no AND l.action='GRANT'), -1),
                               TIMESTAMPDIFF(MICROSECOND, COALESCE(i.accepted_at,p.created_at), o.created_at) DIV 1000,
                               TIMESTAMPDIFF(MICROSECOND, COALESCE(i.accepted_at,p.created_at), r.created_at) DIV 1000,
                               (SELECT TIMESTAMPDIFF(MICROSECOND, o.paid_at, MIN(l.created_at)) DIV 1000
                                  FROM ai_creation_db.credit_ledger l
                                 WHERE l.biz_type='ORDER' AND l.biz_id=o.order_no AND l.action='GRANT' AND o.paid_at IS NOT NULL),
                               (SELECT TIMESTAMPDIFF(MICROSECOND, o.paid_at, MIN(f.created_at)) DIV 1000
                                  FROM ai_campaign_db.campaign_stock_flow f
                                 WHERE f.reservation_id=r.reservation_id AND f.operation='SELL' AND o.paid_at IS NOT NULL),
                               (SELECT TIMESTAMPDIFF(MICROSECOND, o.paid_at, MIN(oc.processed_at)) DIV 1000
                                  FROM ai_creation_db.outbox_event ge
                                  JOIN ai_order_db.consumed_event oc
                                    ON oc.consumer_group='order-fulfillment' AND oc.event_id=ge.event_id
                                 WHERE ge.topic='ai-credit-granted' AND ge.biz_id=CAST(o.order_no AS CHAR) AND o.paid_at IS NOT NULL),
                               COALESCE((SELECT oe.reason FROM ai_order_db.order_exception oe WHERE oe.order_no=o.order_no ORDER BY oe.exception_id DESC LIMIT 1), ''),
                               COALESCE((SELECT oe.status FROM ai_order_db.order_exception oe WHERE oe.order_no=o.order_no ORDER BY oe.exception_id DESC LIMIT 1), '')
                          FROM ai_campaign_db.purchase_request p
                          LEFT JOIN ai_campaign_db.campaign_intent i USING(purchase_no)
                          LEFT JOIN ai_campaign_db.campaign_reservation r USING(purchase_no)
                          LEFT JOIN ai_order_db.orders o USING(purchase_no)
                          LEFT JOIN ai_pay_db.payment pay ON pay.order_no=o.order_no
                         WHERE p.user_id BETWEEN {u_start} AND {u_end}
                           AND p.request_id LIKE 'load-{campaign}-%';
                    """).splitlines()
                    rows_out = []
                    for line in raw_lines:
                        cols = line.split("\t")
                        if len(cols) != 32:
                            raise RuntimeError(f"Expected 32 ledger columns, received {len(cols)} (chunk offset {offset})")
                        rows_out.append(f11_engine.LedgerRow(
                            purchase_no=cols[0], user_id=cols[1], request_id=cols[2], admission_mode=cols[3],
                            intent_state=cols[4], intent_reason=cols[5],
                            reservation_id=cols[6] or None, reservation_status=cols[7] or None,
                            reservation_user_id=cols[8] or None, reservation_order_no=cols[9] or None,
                            reserve_flows=int(cols[10]), sell_flows=int(cols[11]), release_flows=int(cols[12]),
                            order_no=cols[13] or None, order_status=cols[14] or None,
                            order_user_id=cols[15] or None, order_reservation_id=cols[16] or None,
                            order_amount_fen=None if int(cols[17]) < 0 else int(cols[17]),
                            order_credits=None if int(cols[18]) < 0 else int(cols[18]),
                            fulfillment_status=cols[19] or None,
                            payment_status=cols[20] or None,
                            payment_amount_fen=None if int(cols[21]) < 0 else int(cols[21]),
                            grant_count=int(cols[22]), grant_user_id=cols[23] or None,
                            grant_credits=None if int(cols[24]) < 0 else int(cols[24]),
                            order_create_ms=None if cols[25] == "NULL" else int(cols[25]),
                            reserve_ms=None if cols[26] == "NULL" else int(cols[26]),
                            paid_to_grant_ms=None if cols[27] == "NULL" else int(cols[27]),
                            paid_to_sell_ms=None if cols[28] == "NULL" else int(cols[28]),
                            paid_to_fulfilled_ms=None if cols[29] == "NULL" else int(cols[29]),
                            order_exception_reason=cols[30] or None,
                            order_exception_status=cols[31] or None,
                        ))
                    yield rows_out

            ledger = f11_engine.verify_segmented_ledger(
                expected_mode=args.mode,
                stock_total=args.stock,
                available_stock=available_stock,
                accepted_purchases=arrival_result["accepted_purchases"],
                terminal_assignments=terminal_scheduler.assignments if use_terminal else {},
                chunk_iter=iter_ledger_chunks(),
                require_natural_expiry_converged=args.require_natural_expiry_converged,
                require_all_orders_assigned=(use_terminal or args.require_natural_expiry_converged),
                writer=writer,
            )
            if use_terminal:
                terminal_summary = terminal_scheduler.summary(confirmed_orders_total=ledger["orders_confirmed"])
            drain_s = round(max(0.0, orders_ready_at - arrival_result["admitted_mono_s"]), 2)
            total_span_s = max(0.001, orders_ready_at - arrival_result["started_mono_s"])
            accepted_cnt = arrival_result["responses"].get("accepted", 0)
            final_summary = {
                "segmented": True,
                "variant": args.variant,
                "project": args.project,
                "broker_outage": outage,
                "contaminated": bool(args.broker_pause_seconds),
                "seed": args.seed,
                "mode": args.mode,
                "campaign": str(campaign),
                "requests": arrival_result["planned"],
                "sent_requests": arrival_result["sent"],
                "not_sent_requests": arrival_result["not_sent"],
                "missed": arrival_result["missed"],
                "workers": args.workers,
                "offered_qps": args.arrival_rate,
                "offer_duration_s": args.duration,
                "window_seconds": args.window_seconds,
                "capacity": capacity_meta,
                "accepted": accepted_cnt,
                "gateway_busy": arrival_result["responses"].get("gateway_busy", 0),
                "campaign_busy": arrival_result["responses"].get("campaign_busy", 0),
                "sold_out": arrival_result["responses"].get("sold_out", 0),
                "admission_unavailable": arrival_result["responses"].get("admission_unavailable", 0),
                "offered_acceptance_ratio": round(accepted_cnt / arrival_result["planned"], 4) if arrival_result["planned"] else None,
                "sent_acceptance_ratio": round(accepted_cnt / arrival_result["sent"], 4) if arrival_result["sent"] else None,
                "elapsed_s": arrival_result["elapsed_s"],
                "order_drain_s": drain_s,
                "orders_confirmed": ledger["orders_confirmed"],
                "orders_per_second_with_drain": round(ledger["orders_confirmed"] / total_span_s, 2),
                "responses": arrival_result["responses"],
                "admission_ms": arrival_result["admission_ms"],
                "session_prepare_ms": arrival_result["session_prepare_ms"],
                "order_create_ms": ledger["order_create_ms"],
                "reservation_ms": ledger["reservation_ms"],
                "inventory": ledger["inventory"],
                "coverage": ledger["coverage"],
                "fulfillment": ledger["fulfillment"],
                "order_states": ledger["order_states"],
                "queue_rejections": ledger["queue_rejections"],
                "natural_expiry": ledger["natural_expiry"],
                "ledger_ok": ledger["ok"],
                "ledger_anomalies": ledger["anomalies_sample"],
                "live_status_polls": live_poll_summary,
                "terminal_actions": terminal_summary,
                "mysql_global_row_lock_wait_ms": lock_millis,
                "campaign_timers": timers,
                "windows": arrival_result["windows"],
                **backlog,
            }
            writer.write("final_summary", final_summary)
            print(json.dumps(final_summary, ensure_ascii=False), flush=True)
            if not ledger["ok"]:
                raise RuntimeError(f"Segmented ledger verification failed with {ledger['anomaly_count']} anomaly(ies)")
    finally:
        sql(f"DELETE FROM ai_local_auth.d_channel_data WHERE id={campaign} AND code='{channel}';")
        compose("exec", "-T", "redis", "redis-cli", "UNLINK", f"{prefix}-channel_data_{channel}")
        for u_start, u_end in installed_ranges:
            for offset in range(u_start, u_end, 5000):
                batch_end = min(u_end, offset + 5000)
                payload = b"".join(redis_command("UNLINK", f"{prefix}-user_login_{channel}_{uid}") for uid in range(offset, batch_end))
                compose("exec", "-T", "redis", "redis-cli", "--pipe", data=payload)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--requests", type=int)
    parser.add_argument("--stock", type=int)
    parser.add_argument("--jmeter", type=Path, help="ApacheJMeter.jar for a fixed-rate local purchase run (requires JAVA_HOME)")
    parser.add_argument("--workers", type=int, default=32)
    parser.add_argument("--redis-prefix", default="lingcanvas")
    parser.add_argument("--variant", choices=("benchmark-a", "control-b-only", "candidate-b"), default="candidate-b")
    parser.add_argument("--ai-env", default=os.getenv("AI_ENV", "local"), help="Campaign Redis namespace (AI_ENV)")
    parser.add_argument("--restart", action="store_true")
    parser.add_argument("--mode", choices=("MYSQL", "REDIS_MQ"), default="REDIS_MQ")
    parser.add_argument("--compose-file", type=Path, action="append",
                        help="Docker Compose file(s) in overlay order (repeatable for isolated overlays)")
    parser.add_argument("--env-file", type=Path)
    parser.add_argument("--project")
    parser.add_argument("--gateway-port", type=int, default=GATEWAY_PORT)
    parser.add_argument("--campaign-port", type=int, default=CAMPAIGN_PORT)
    parser.add_argument("--lookup-qps", type=int, default=50)
    parser.add_argument("--live-poll-qps", type=int, default=0,
                        help="cap progress queries during the purchase load, using per-purchase backoff")
    parser.add_argument("--live-terminal-probes", action="store_true",
                        help="pay and cancel one order each during the live polling window")
    parser.add_argument("--sold-out-probes", type=int, default=0, metavar="COUNT")
    parser.add_argument("--pause", action="store_true", help="pause local REDIS_MQ admissions before terminal probes")
    parser.add_argument("--expire-in-queue", action="store_true",
                        help="pause the isolated broker until accepted requests expire in the queue")
    parser.add_argument("--broker-pause-seconds", type=int, default=0,
                        help="pause the isolated broker at the start of a fixed-rate run and resume during load")
    probes = parser.add_mutually_exclusive_group()
    probes.add_argument("--outbox-probes", type=int, choices=range(1, 1001), metavar="1..1000",
                        help="publish a batch of general local probe messages")
    probes.add_argument("--order-create-probes", type=int, choices=range(1, 1001), metavar="1..1000",
                        help="exercise purchase dispatch and deadlines on a separate local topic")
    parser.add_argument("--arrival-rate", type=int, metavar="QPS", help="submit at a fixed offered arrival rate")
    parser.add_argument("--duration", type=int, default=60, metavar="SECONDS")
    # V9.2 Stage F11 time-segmented soak, streaming JSONL, independent lookup & pay/cancel/natural-expiry flags
    parser.add_argument("--segmented", action="store_true",
                        help="enable F11 time-segmented generation, streaming JSONL, chunked ledger check and independent schedulers")
    parser.add_argument("--window-seconds", type=int, default=60, metavar="SECONDS",
                        help="time window length for segmented generation and session batching (default 60)")
    parser.add_argument("--seed", type=int, default=20261229, help="deterministic RNG seed for segmented runs")
    parser.add_argument("--output-jsonl", type=Path, help="stream F11 per-window/purchase/poll/terminal/ledger events to JSONL")
    parser.add_argument("--live-poll-workers", type=int, default=8, help="worker threads for independent live lookup scheduler (1..64)")
    parser.add_argument("--pay-ratio", type=float, default=0.0, help="proportion of created orders assigned to simulated payment (0..1)")
    parser.add_argument("--cancel-ratio", type=float, default=0.0, help="proportion of created orders assigned to active cancel (0..1)")
    parser.add_argument("--natural-expiry-ratio", type=float, default=1.0,
                        help="proportion of created orders left for natural expiry (0..1)")
    parser.add_argument("--terminal-qps", type=int, default=100, help="QPS cap for independent pay/cancel terminal scheduler")
    parser.add_argument("--terminal-workers", type=int, default=8, help="worker threads for independent pay/cancel scheduler")
    parser.add_argument("--post-load-observe-seconds", type=int, default=0,
                        help="extra observation wait after load/drain (e.g. 900s for 15-minute payment window convergence)")
    parser.add_argument("--require-natural-expiry-converged", action="store_true",
                        help="assert every natural-expiry order reached CLOSED + RELEASED by ledger check time")
    parser.add_argument("--ledger-chunk-size", type=int, default=5000, help="rows per chunk during segmented SQL ledger reconciliation")
    parser.add_argument("--max-holds-limit", type=int, default=10000,
                        help="configured AI_CAMPAIGN_MAX_HOLDS boundary for capacity-protection guard check")
    parser.add_argument("--allow-exceed-max-holds", action="store_true",
                        help="explicitly acknowledge running above default 10,000 holds limit (must match raised config or rotation)")
    options = parser.parse_args()
    if options.jmeter and (not options.arrival_rate or not options.jmeter.is_file() or not os.getenv("JAVA_HOME")
                           or options.live_poll_qps or options.broker_pause_seconds or options.expire_in_queue
                           or options.order_create_probes or options.outbox_probes or options.segmented):
        parser.error("JMeter requires JAVA_HOME, an existing jar and --arrival-rate without live polling, outages, probes or --segmented")
    if min(options.lookup_qps, options.gateway_port, options.campaign_port) < 1:
        parser.error("Ports and lookup QPS must be positive")
    live_poll_cap = 500 if options.segmented else 100
    if not 0 <= options.live_poll_qps <= live_poll_cap:
        parser.error(f"Require 0 <= live poll QPS <= {live_poll_cap}")
    if options.live_terminal_probes and (not options.live_poll_qps or options.expire_in_queue or options.sold_out_probes):
        parser.error("Live terminal probes require polling and are incompatible with expiry and sold-out probes")
    if options.pause and (options.mode != "REDIS_MQ" or not os.environ.get("AI_INTERNAL_KEY")
                          or not os.environ.get("AI_CAMPAIGN_OPS_KEY")):
        parser.error("--pause requires REDIS_MQ and the local campaign operations key")
    if not 0 <= options.sold_out_probes <= 10000:
        parser.error("Require 0 <= sold-out probes <= 10000")
    if options.compose_file:
        COMPOSE[:] = ["docker", "compose", "--profile", "auth", "--profile", "ai"]
        for cf in options.compose_file:
            COMPOSE.extend(["-f", str(cf.resolve())])
    if options.env_file:
        COMPOSE.extend(["--env-file", str(options.env_file.resolve())])
    if options.project:
        COMPOSE.extend(["--project-name", options.project])
    GATEWAY_PORT = options.gateway_port
    CAMPAIGN_PORT = options.campaign_port
    if options.outbox_probes is not None or options.order_create_probes is not None:
        run_outbox_probe(options.outbox_probes or options.order_create_probes,options.order_create_probes is not None)
        raise SystemExit(0)
    if options.arrival_rate is not None:
        if options.requests is not None or options.arrival_rate < 1 or options.duration < 1:
            parser.error("Fixed-rate runs require a positive rate and duration and omit --requests")
        options.requests = options.arrival_rate * options.duration
        if options.stock is None:
            options.stock = options.requests
    else:
        options.requests = 10000 if options.requests is None else options.requests
        options.stock = 1000 if options.stock is None else options.stock
    if options.broker_pause_seconds and (
            not options.project or not options.compose_file or options.mode != "REDIS_MQ" or not options.arrival_rate
            or not 1 <= options.broker_pause_seconds < min(options.duration, 61) or options.expire_in_queue
            or options.restart or options.pause or options.sold_out_probes):
        parser.error("A timed broker pause requires isolated REDIS_MQ fixed-rate load, a pause shorter than the run "
                     "(1..60 seconds), and no other fault options")
    if options.segmented:
        if options.expire_in_queue or options.restart or options.pause or options.sold_out_probes or options.live_terminal_probes:
            parser.error("Segmented runs do not support legacy probes, restart, pause or queue expiry")
        if options.ledger_chunk_size < 1 or options.post_load_observe_seconds < 0 or options.terminal_qps < 1:
            parser.error("Invalid ledger chunk size, observation time or terminal QPS")
        if options.arrival_rate is None:
            parser.error("--segmented requires --arrival-rate and --duration")
        if not (1 <= options.stock <= options.requests <= 500000 and 1 <= options.workers <= 256):
            parser.error("Segmented mode requires 1 <= stock <= requests <= 500000 and 1 <= workers <= 256")
        if not (1 <= options.window_seconds <= 300 and 1 <= options.live_poll_workers <= 64 and 1 <= options.terminal_workers <= 64):
            parser.error("Invalid segmented window or scheduler worker bounds")
        if abs((options.pay_ratio + options.cancel_ratio + options.natural_expiry_ratio) - 1.0) > 1e-6:
            parser.error("--pay-ratio + --cancel-ratio + --natural-expiry-ratio must sum to 1.0")
        if (options.pay_ratio > 0 or options.cancel_ratio > 0) and options.live_poll_qps <= 0:
            parser.error("Active pay/cancel ratios require --live-poll-qps > 0 to observe orderNo")
        try:
            f11_engine.validate_capacity_guard(
                stock=options.stock,
                planned_requests=options.requests,
                max_holds_limit=options.max_holds_limit,
                allow_exceed_max_holds=options.allow_exceed_max_holds,
            )
        except ValueError as cap_err:
            parser.error(str(cap_err))
        run_segmented(options)
        raise SystemExit(0)
    if not (1 <= options.stock <= options.requests <= 30000 and 1 <= options.workers <= 128):
        parser.error("Require 1 <= stock <= requests <= 30000 and 1 <= workers <= 128")
    if options.expire_in_queue and (options.mode != "REDIS_MQ" or not options.project or not options.compose_file
                                    or options.requests != options.stock or options.requests > 10
                                    or options.arrival_rate or options.sold_out_probes or options.pause or options.restart):
        parser.error("Queue expiry requires an explicit isolated project and Compose file, REDIS_MQ, "
                     "matching stock and requests (1..10), and no other load or fault options")
    run(options)
