import argparse
import datetime as dt
import json
import os
from pathlib import Path
import subprocess
import time
import urllib.request

import psutil


HERE = Path(__file__).resolve().parent
COMPOSE = ["docker", "compose", "-f", str(HERE / "compose.yaml")]
BASE = "http://127.0.0.1:18180"
ZONE = dt.timezone(dt.timedelta(hours=8))
EXECUTABLE = HERE / "load.exe"
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def run(*command, data=None):
    proc = subprocess.run(command, input=data, capture_output=True, timeout=45)
    stdout = proc.stdout.decode("utf-8", "replace")
    if proc.returncode:
        raise RuntimeError(proc.stderr.decode("utf-8", "replace") + stdout)
    return stdout.strip()


def redis(*command):
    return run(*COMPOSE, "exec", "-T", "redis", "redis-cli", "--raw", *command)


def mysql(query):
    return run(
        *COMPOSE, "exec", "-T", "mysql", "sh", "-c",
        'MYSQL_PWD="$MYSQL_PASSWORD" mysql -h 127.0.0.1 -u "$MYSQL_USER" -D hmdp -Nse "$1"',
        "mysql", query,
    )


def seed_sessions(users):
    def resp(*parts):
        values = [str(part).encode("ascii") for part in parts]
        return (f"*{len(values)}\r\n".encode("ascii") + b"".join(
            f"\u0024{len(value)}\r\n".encode("ascii") + value + b"\r\n" for value in values
        ))

    data = bytearray()
    for i in range(1, users + 1):
        key = f"login:token:20261130-0000-4000-8000-{i:012x}"
        data.extend(resp("HSET", key, "id", i))
        data.extend(resp("EXPIRE", key, 7200))
    output = run(*COMPOSE, "exec", "-T", "redis", "redis-cli", "--pipe", data=data)
    if f"errors: 0, replies: {2 * users}" not in output:
        raise RuntimeError(output)


def create_voucher(stock, label):
    now = dt.datetime.now(ZONE)
    fields = {
        "shopId": 1, "title": "HTTP QPS " + label, "subTitle": "benchmark",
        "rules": "Isolated load test", "payValue": 100, "actualValue": 200, "status": 1, "stock": stock,
        "beginTime": (now - dt.timedelta(minutes=1)).replace(tzinfo=None).isoformat(timespec="seconds"),
        "endTime": (now + dt.timedelta(hours=2)).replace(tzinfo=None).isoformat(timespec="seconds"),
    }
    request = urllib.request.Request(BASE + "/api/voucher/seckill", data=json.dumps(fields).encode(),
                                     headers={"Content-Type": "application/json"})
    with opener.open(request, timeout=10) as response:
        body = json.load(response)
    if body.get("success") is not True:
        raise RuntimeError(f"Voucher creation failed: {body}")
    voucher_id = int(body["data"])
    for _ in range(20):
        if redis("GET", f"seckill:v2:stock:{voucher_id}") == str(stock):
            return voucher_id
        time.sleep(.5)
    raise RuntimeError(f"Voucher {voucher_id} was not published to Redis")


def check_isolated_stack():
    port = run(*COMPOSE, "port", "web", "80")
    if port != "127.0.0.1:18180":
        raise RuntimeError(f"Unexpected benchmark address: {port}")
    if redis("ZCARD", "seckill:v2:pending") != "0":
        raise RuntimeError("The isolated stack still has pending orders")
    with opener.open(BASE + "/api/shop-type/list", timeout=5) as response:
        if json.load(response).get("success") is not True:
            raise RuntimeError("Unexpected health response")
    container_ids = run(*COMPOSE, "ps", "-q").splitlines()
    containers = json.loads(run("docker", "inspect", *container_ids))
    expected = {"mysql", "redis", "web", "business", "gate"}
    settings = {}
    for container in containers:
        labels = container["Config"]["Labels"]
        name = labels.get("com.docker.compose.service")
        if labels.get("com.docker.compose.project") != "hmdp-http-qps-20261130" or name not in expected:
            raise RuntimeError("Benchmark containers are outside the dedicated Compose project")
        host = container["HostConfig"]
        settings[name] = {
            "image": container["Image"], "cpus": host["NanoCpus"] / 1_000_000_000,
            "memory_bytes": host["Memory"],
        }
    if set(settings) != expected:
        raise RuntimeError("Unexpected benchmark services")
    return settings


def guarded_load(voucher, rate, seconds, concurrency):
    subprocess_args = [
        str(EXECUTABLE), "-voucher", str(voucher), "-rate", str(rate),
        "-seconds", str(seconds), "-concurrency", str(concurrency),
    ]
    with subprocess.Popen(subprocess_args, stdout=subprocess.PIPE, stderr=subprocess.PIPE) as child:
        host_samples = []
        deadline = time.monotonic() + seconds + 20
        while True:
            memory = psutil.virtual_memory().available
            host_samples.append({"available_bytes": memory, "cpu_percent": psutil.cpu_percent()})
            if memory < 1.25 * 1024 ** 3 or time.monotonic() > deadline:
                child.kill()
                child.communicate()
                raise RuntimeError("Benchmark stopped by the host resource or time guard")
            try:
                payload, errors = child.communicate(timeout=.5)
                break
            except subprocess.TimeoutExpired:
                continue
        if child.returncode:
            raise RuntimeError(errors.decode("utf-8", "replace"))
    return json.loads(payload), host_samples


def audit(voucher, stock, accepted):
    for _ in range(20):
        if redis("ZCARD", "seckill:v2:pending") == "0":
            break
        time.sleep(.5)
    db_stock, orders, unique_users, synced, requests = map(int, mysql(f"""
        SELECT stock,
               (SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id = {voucher} AND status = 1),
               (SELECT COUNT(DISTINCT user_id) FROM tb_voucher_order WHERE voucher_id = {voucher} AND status = 1),
               (SELECT COUNT(*) FROM tb_seckill_request WHERE voucher_id = {voucher}
                  AND state = 'SUCCESS' AND redis_synced = 1),
               (SELECT COUNT(*) FROM tb_seckill_request WHERE voucher_id = {voucher})
        FROM tb_seckill_voucher WHERE voucher_id = {voucher}""").split())
    redis_stock = int(redis("GET", f"seckill:v2:stock:{voucher}"))
    pending = int(redis("ZCARD", "seckill:v2:pending"))
    stream_pending = int(redis("XPENDING", "stream.orders.v2", "orders-v2").splitlines()[0])
    dead = int(redis("XLEN", "stream.orders.v2.dead"))
    return {
        "initial_stock": stock, "mysql_stock": db_stock, "redis_stock": redis_stock, "orders_after_drain": orders,
        "distinct_users_with_order": unique_users, "synced_successes": synced, "request_rows": requests,
        "redis_inflight_after_drain": pending, "stream_pending_after_drain": stream_pending, "dead_stream_total": dead,
        "stock_conserved": db_stock == redis_stock and stock == db_stock + orders,
        "accepted_and_synced_match": accepted == orders == unique_users == synced == requests,
        "fully_drained": pending == stream_pending == 0,
    }


def main():
    parser = argparse.ArgumentParser(description="Authenticated HTTP benchmark on the isolated test stack")
    parser.add_argument("stages", nargs="+", metavar="QPS:SECONDS")
    parser.add_argument("--label", required=True)
    parser.add_argument("--concurrency", type=int, default=256)
    parser.add_argument("--max-start-time-wait", type=int)
    args = parser.parse_args()
    if not args.label.replace("-", "").isalnum():
        parser.error("label may contain letters, digits and hyphens")
    stages = [tuple(map(int, spec.split(":"))) for spec in args.stages]
    if any(not (1 <= rate <= 10000 and 1 <= seconds <= 120) for rate, seconds in stages):
        parser.error("expected 1..10000 QPS and 1..120 seconds")
    if not EXECUTABLE.is_file():
        parser.error("build load.go as load.exe first")
    settings = check_isolated_stack()
    seed_sessions(max(rate * seconds for rate, seconds in stages))
    rows = {
        "label": args.label, "endpoint": "POST " + BASE + "/api/voucher-order/seckill/{id}",
        "stack": settings, "mysql_durability": mysql("SELECT @@innodb_flush_log_at_trx_commit, @@sync_binlog, @@log_bin"),
        "redis_persistence": redis("CONFIG", "GET", "appendonly", "appendfsync").splitlines(),
        "host_logical_cpus": psutil.cpu_count(), "host_total_memory_bytes": psutil.virtual_memory().total,
        "max_client_inflight": args.concurrency, "runs": [],
    }
    output = HERE / (args.label + ".json")
    for index, (rate, seconds) in enumerate(stages, start=1):
        print(f"Starting {rate} QPS for {seconds}s", flush=True)
        stock = rate * seconds + 100
        voucher = create_voucher(stock, f"{args.label}-{index}")
        if redis("ZCARD", "seckill:v2:pending") != "0":
            raise RuntimeError("Prior benchmark stage did not drain")
        redis("DEL", "seckill:gateway:bucket")
        if args.max_start_time_wait is not None:
            quiet_deadline = time.monotonic() + 70
            while True:
                sockets = run(*COMPOSE, "exec", "-T", "web", "cat", "/proc/net/sockstat").split()
                open_time_wait = int(sockets[sockets.index("tw") + 1])
                if open_time_wait <= args.max_start_time_wait:
                    break
                if time.monotonic() > quiet_deadline:
                    raise RuntimeError(f"Nginx still has {open_time_wait} sockets in TIME_WAIT")
                time.sleep(2)
        else:
            open_time_wait = None
        result, samples = guarded_load(voucher, rate, seconds, args.concurrency)
        result["nginx_time_wait_sockets_at_start"] = open_time_wait
        result["host_samples"] = samples
        result["audit"] = audit(voucher, stock, result["counts"].get("accepted", 0))
        rows["runs"].append(result)
        temporary = output.with_suffix(".json.tmp")
        temporary.write_text(json.dumps(rows, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        os.replace(temporary, output)

        print(f'{rate:>5} offered | {result["response_qps_in_window"]:>8.2f} HTTP/s | '
              f'{result["accepted_qps_in_window"]:>7.2f} accepted/s | p99 {result["http_latency"]["p99_ms"]:.2f} ms | '
              f'{result["counts"]} | drops {result["generator_dropped"]} | audit {result["audit"]}', flush=True)
        if not all(result["audit"][field] for field in ("stock_conserved", "accepted_and_synced_match", "fully_drained")):
            raise RuntimeError("Order and inventory audit failed")


if __name__ == "__main__":
    main()
