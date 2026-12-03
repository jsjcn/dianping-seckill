"""Compare gateway policies on the dedicated Compose stack, using the same authenticated HTTP load."""
import argparse
from datetime import datetime
import json
import math
from pathlib import Path
import subprocess
import sys
import time

HERE = Path(__file__).resolve().parent
HTTP = HERE.parent / "http-qps"
sys.path.insert(0, str(HTTP))
import run as httpbench  # reuse the HTTP generator, voucher/session setup and inventory audit

COMPOSE = ["docker", "compose", "-p", "hmdp-gateway-bench", "-f", str(HTTP / "compose.yaml"),
           "-f", str(HERE / "compose.yaml")]
httpbench.COMPOSE = COMPOSE
ROOT = HERE.parents[2]
CONFIG = (ROOT / "docker/nginx.conf").read_text(encoding="utf-8")
RATE, SECONDS = 120, 16


def select_policy(mode):
    config = CONFIG
    if mode == "off":
        config = config.replace("auth_request /_seckill_gate;", "auth_request off;")
    elif mode in ("fixed", "fixed40"):
        config = config.replace("http://gate:8094/check", f"http://{mode}:8094/check")
    httpbench.run(*COMPOSE, "exec", "-T", "web", "sh", "-ec",
                  "cat > /etc/nginx/conf.d/default.conf && nginx -t && nginx -s reload",
                  data=config.encode())
    time.sleep(.4)


def admin(sql):
    return httpbench.run(*COMPOSE, "exec", "-T", "mysql", "sh", "-c",
                         'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot -D hmdp -Nse "$1"', "mysql", sql)


def prepare():
    if httpbench.run(*COMPOSE, "port", "web", "80") != "127.0.0.1:18180":
        raise RuntimeError("Start the dedicated gateway benchmark project first")
    admin("""CREATE TABLE IF NOT EXISTS gate_bench_window (voucher BIGINT PRIMARY KEY, since DATETIME(3), until_at DATETIME(3));
        CREATE TABLE IF NOT EXISTS gate_bench_done (id BIGINT PRIMARY KEY, voucher BIGINT, latency_ms BIGINT);
        DROP TRIGGER IF EXISTS gate_bench_delay;
        CREATE TRIGGER gate_bench_delay BEFORE INSERT ON tb_voucher_order FOR EACH ROW
        SET @gate_bench_sleep = IF(EXISTS (SELECT 1 FROM gate_bench_window
            WHERE voucher=NEW.voucher_id AND SYSDATE(3) BETWEEN since AND until_at), SLEEP(0.025), 0);
        DROP TRIGGER IF EXISTS gate_bench_record;
        CREATE TRIGGER gate_bench_record AFTER UPDATE ON tb_seckill_request FOR EACH ROW
        INSERT IGNORE INTO gate_bench_done SELECT NEW.id, NEW.voucher_id,
            ROUND(UNIX_TIMESTAMP(SYSDATE(3))*1000)-NEW.accepted_at
            WHERE OLD.redis_synced=0 AND NEW.redis_synced=1 AND NEW.state='SUCCESS'""")
    httpbench.seed_sessions(RATE * SECONDS)


def measure(mode, rate, seconds, slowdown):
    if httpbench.redis("ZCARD", "seckill:v2:pending") != "0":
        raise RuntimeError("Previous stage still has pending orders")
    select_policy(mode)
    stock = rate * seconds + 100
    voucher = httpbench.create_voucher(stock, mode)
    for db in ("0", "1", "2"):
        httpbench.redis("-n", db, "DEL", "seckill:gateway:bucket")
    sample_cmd = [*COMPOSE, "exec", "-T", "redis", "redis-cli", "--raw", "-r", str((seconds + 2) * 20),
                  "-i", "0.05", "ZCARD", "seckill:v2:pending"]
    with subprocess.Popen(sample_cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True) as sampler:
        if slowdown:
            httpbench.mysql(f"""INSERT INTO gate_bench_window VALUES ({voucher},
                NOW(3) + INTERVAL 3 SECOND, NOW(3) + INTERVAL 10 SECOND)""")
        result = json.loads(httpbench.run(str(httpbench.EXECUTABLE), "-voucher", str(voucher), "-rate", str(rate),
                                          "-seconds", str(seconds), "-concurrency", "256"))
        samples, errors = sampler.communicate(timeout=10)
        if sampler.returncode:
            raise RuntimeError(errors)
    peak = max(int(v) for v in samples.splitlines())
    accepted = result["counts"].get("accepted", 0)
    denied = result["counts"].get("http_429", 0)
    assert accepted + denied == rate * seconds and result["generator_dropped"] == 0, result
    audit = httpbench.audit(voucher, stock, accepted)
    assert all(audit[k] for k in ("fully_drained", "stock_conserved", "accepted_and_synced_match")), audit
    audit_text = httpbench.run(*COMPOSE, "exec", "-T", "business", "sh", "-c",
                               'cat /tmp/gate-audit/access_log.*.log')
    hits = sum(line.startswith(f"POST /voucher-order/seckill/{voucher} ") for line in audit_text.splitlines())
    assert hits == accepted, (hits, accepted)
    latencies = sorted(map(int, httpbench.mysql(
        f"SELECT latency_ms FROM gate_bench_done WHERE voucher={voucher}").splitlines()))
    assert len(latencies) == accepted and min(latencies) >= 0
    window = httpbench.mysql(f"SELECT UNIX_TIMESTAMP(since),UNIX_TIMESTAMP(until_at) FROM gate_bench_window WHERE voucher={voucher}")
    start = datetime.fromisoformat(result["started_utc"].replace("Z", "+00:00")).timestamp()
    return dict(mode=mode, offered=rate*seconds, voucher=voucher, rate=rate, seconds=seconds, accepted=accepted,
                gateway_429=denied, java_received=hits, sampled_peak_pending=peak,
                result_p99_ms=latencies[math.ceil(.99*len(latencies))-1], within_1s=sum(v <= 1000 for v in latencies),
                http_p99_ms=result["http_latency"]["p99_ms"], per_second=result["per_second"],
                slow_window_seconds=[round(float(t)-start, 2) for t in window.split()], audit=audit)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--rounds", type=int, choices=range(1, 6), default=3)
    args = parser.parse_args()
    prepare()
    rows = []
    try:
        for mode in ("off", "adaptive"):
            rows.append(measure(mode, 40, 5, False))
        modes = ["off", "fixed", "adaptive"]
        for n in range(args.rounds):
            for mode in modes[n % 3:] + modes[:n % 3]:
                row = measure(mode, RATE, SECONDS, True)
                rows.append(row)
                print(mode, {k: row[k] for k in ("accepted","gateway_429","sampled_peak_pending","result_p99_ms","within_1s")}, flush=True)
        # A low fixed rate matches the slow database but also caps throughput after recovery.
        for _ in range(args.rounds):
            rows.append(measure("fixed40", RATE, SECONDS, True))
        (HERE / "results.json").write_text(json.dumps(rows, indent=2) + "\n", encoding="utf-8")
    finally:
        select_policy("adaptive")


if __name__ == "__main__":
    main()
