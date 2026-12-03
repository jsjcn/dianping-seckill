"""Prepare the licensed UCI trace, preserving raw data separately from benchmark scenarios.

No production credentials: import SQL targets only hmdp_benchmark on the test container.
"""
import csv
import hashlib
import json
import pathlib
import zipfile
from collections import Counter

import openpyxl

ROOT = pathlib.Path(__file__).resolve().parents[1]
DATA = ROOT / 'benchmark' / 'data'
archive = DATA / 'online-retail.zip'
with zipfile.ZipFile(archive) as zipped:
    name = next(n for n in zipped.namelist() if n.endswith('.xlsx'))
    with zipped.open(name) as src, (DATA / 'Online Retail.xlsx').open('wb') as dst:
        import shutil
        shutil.copyfileobj(src, dst)

book = openpyxl.load_workbook(DATA / 'Online Retail.xlsx', read_only=True, data_only=True)
rows = book.active.iter_rows(values_only=True)
header = next(rows)
counts = Counter()
total = 0
eligible = 0
customers = set()

def sql(value):
    if value is None:
        return 'NULL'
    if isinstance(value, (int, float)):
        return str(value)
    if hasattr(value, 'strftime'):
        value = value.strftime('%Y-%m-%d %H:%M:%S')
    # Hex UTF-8 literals do not depend on sql_mode or shell escaping.
    return "CONVERT(X'%s' USING utf8mb4)" % str(value).encode('utf-8').hex()

with (DATA / 'retail.sql').open('w', encoding='utf-8') as output, (DATA / 'retail-events.csv').open('w', newline='', encoding='utf-8') as events:
    output.write('CREATE DATABASE IF NOT EXISTS hmdp_benchmark CHARACTER SET utf8mb4;\nUSE hmdp_benchmark;\n')
    output.write('CREATE TABLE IF NOT EXISTS retail_event (source_row INT PRIMARY KEY, invoice VARCHAR(32), sku VARCHAR(32), description TEXT, quantity INT, occurred_at DATETIME, unit_price DECIMAL(16,4), customer_id BIGINT NULL, country VARCHAR(64), KEY idx_sku(sku), KEY idx_customer(customer_id)) ENGINE=InnoDB;\n')
    writer = csv.writer(events)
    writer.writerow(['source_row', 'customer_id', 'sku', 'occurred_at'])
    batch = []
    for row in rows:
        total += 1
        invoice, sku, description, quantity, date, price, customer, country = row
        values = [total, str(invoice), str(sku), description, quantity, date, price,
                  int(customer) if customer is not None else None, country]
        batch.append('(' + ','.join(sql(v) for v in values) + ')')
        if customer is not None and quantity and quantity > 0 and price and price > 0 and not str(invoice).upper().startswith('C'):
            eligible += 1
            counts[str(sku)] += 1
            customers.add(int(customer))
            writer.writerow([total, int(customer), str(sku), date.isoformat()])
        if len(batch) == 1000:
            output.write('REPLACE INTO retail_event VALUES ' + ','.join(batch) + ';\n')
            batch.clear()
    if batch:
        output.write('REPLACE INTO retail_event VALUES ' + ','.join(batch) + ';\n')
book.close()
metadata = {
    'source': 'https://archive.ics.uci.edu/dataset/352/online+retail',
    'citation': 'Chen, D. (2015). Online Retail. UCI. DOI:10.24432/C5BW33',
    'license': 'CC BY 4.0',
    'archive_sha256': hashlib.sha256(archive.read_bytes()).hexdigest(),
    'raw_rows': total, 'eligible_positive_customer_events': eligible,
    'eligible_customers': len(customers), 'eligible_skus': len(counts),
    'top20': counts.most_common(20),
    'limitations': 'Historical retail transactions, not flash-sale arrival logs. Concurrency, inventory, and time compression are synthetic experimental controls. Missing customers and returns remain in the raw table but are excluded from purchase replay.'
}
(DATA / 'provenance.json').write_text(json.dumps(metadata, ensure_ascii=False, indent=2), encoding='utf-8')
print(json.dumps(metadata, ensure_ascii=False, indent=2))
