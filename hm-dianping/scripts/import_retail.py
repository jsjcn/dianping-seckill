"""Import only into the named disposable benchmark database on loopback port 13316."""
import json
import pathlib
import subprocess

root = pathlib.Path(__file__).resolve().parents[1]
container = 'hmdp-p0p1-mysql'
info = json.loads(subprocess.check_output(['docker', 'inspect', container], text=True))[0]
bindings = info['HostConfig']['PortBindings']['3306/tcp']
if bindings != [{'HostIp': '127.0.0.1', 'HostPort': '13316'}]:
    raise SystemExit('Refusing import: unexpected test-container binding')
command = ['docker', 'exec', '-i', '-e', 'MYSQL_PWD=hmdp_test_only', container,
           'mysql', '-uroot', '--default-character-set=utf8mb4']
with (root / 'benchmark/data/retail.sql').open('rb') as sql:
    subprocess.run(command, stdin=sql, check=True, timeout=240)
result = subprocess.check_output(command + ['-N', '-e',
    'SELECT COUNT(*),COUNT(DISTINCT sku),COUNT(DISTINCT customer_id) FROM hmdp_benchmark.retail_event;'], text=True)
(root / 'benchmark/results/import-counts.tsv').write_text(result, encoding='utf-8')
print(result)
