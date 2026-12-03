"""Run one owned test process with host-resource aborts; never terminate unrelated processes."""
import argparse
import csv
import json
import pathlib
import subprocess
import shutil
import time

import psutil

parser = argparse.ArgumentParser()
parser.add_argument('--timeout', type=int, default=600)
parser.add_argument('--min-free-gib', type=float, default=4)
parser.add_argument('--label', default='run')
parser.add_argument('command', nargs=argparse.REMAINDER)
args = parser.parse_args()
command = args.command[1:] if args.command[:1] == ['--'] else args.command
root = pathlib.Path(__file__).resolve().parents[1]
results = root / 'benchmark/results'
results.mkdir(parents=True, exist_ok=True)
if not command:
    raise SystemExit('Missing command')
if psutil.virtual_memory().available < args.min_free_gib * 1024**3:
    raise SystemExit('Insufficient free memory before start')
if shutil.disk_usage(root).free < 10 * 1024**3:
    raise SystemExit('Less than 10 GiB free disk')
started = time.monotonic()
reason = None
hot_samples = 0
with (results / (args.label + '.log')).open('w', encoding='utf-8') as log, (results / (args.label + '-resources.csv')).open('w', newline='') as resource:
    writer = csv.writer(resource)
    writer.writerow(['elapsed_s', 'host_cpu_percent', 'free_memory_gib', 'owned_process_rss_mib'])
    process = subprocess.Popen(command, cwd=root, stdout=log, stderr=subprocess.STDOUT)
    while process.poll() is None:
        cpu = psutil.cpu_percent(interval=1)
        free = psutil.virtual_memory().available / 1024**3
        elapsed = time.monotonic() - started
        rss = 0
        try:
            owned = psutil.Process(process.pid)
            for child in [owned] + owned.children(recursive=True):
                try:
                    rss += child.memory_info().rss
                except psutil.NoSuchProcess:
                    pass
        except psutil.NoSuchProcess:
            pass
        writer.writerow([round(elapsed, 2), cpu, round(free, 3), round(rss / 1024**2, 2)])
        resource.flush()
        hot_samples = hot_samples + 1 if cpu >= 90 else 0
        if free < args.min_free_gib or hot_samples >= 30 or elapsed > args.timeout:
            reason = 'resource/time guard: free=%.2fGiB cpu=%.1f elapsed=%.1fs' % (free, cpu, elapsed)
            try:
                owned = psutil.Process(process.pid)
                children = owned.children(recursive=True)
                for child in reversed(children):
                    try:
                        child.kill()
                    except psutil.NoSuchProcess:
                        pass
                owned.kill()
            except psutil.NoSuchProcess:
                pass
            process.wait(timeout=15)
            break
status = {'returncode': process.returncode, 'abort_reason': reason, 'elapsed_seconds': time.monotonic() - started, 'command': command}
(results / (args.label + '-status.json')).write_text(json.dumps(status, indent=2), encoding='utf-8')
print(json.dumps(status, indent=2))
raise SystemExit(process.returncode if reason is None else 2)
