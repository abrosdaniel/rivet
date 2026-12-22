"""Controlled EXPLAIN/latency comparison using a temporary table on a test PostgreSQL."""
import argparse
import json
import os
from pathlib import Path
import platform
import statistics
import subprocess


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--psql', default='psql')
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--rows', type=int, default=100000, help='Rows in each of the pending/delivered cohorts')
    args = parser.parse_args()
    if not 1000 <= args.rows <= 1000000:
        parser.error('--rows must be between 1000 and 1000000')
    if not os.environ.get('PGDATABASE', '').startswith('rivet_'):
        parser.error('Choose an explicit isolated rivet_* test database with PGDATABASE')
    queries = {
        'full-delete': 'DELETE FROM outbox_probe WHERE delivered AND created<10000000',
        'bounded-existing-index': 'DELETE FROM outbox_probe e USING (SELECT id FROM outbox_probe WHERE delivered AND created<10000000 ORDER BY created,id LIMIT 256 FOR UPDATE SKIP LOCKED) expired WHERE e.id=expired.id',
    }
    queries['bounded-partial-index'] = queries['bounded-existing-index']
    sql = f"""
CREATE TEMP TABLE outbox_probe(id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,topic TEXT NOT NULL,entity TEXT NOT NULL,recipient TEXT NOT NULL,created BIGINT NOT NULL,delivered BOOLEAN NOT NULL DEFAULT FALSE);
CREATE INDEX outbox_pending ON outbox_probe(id) WHERE NOT delivered;
CREATE INDEX outbox_expiry ON outbox_probe(created);
INSERT INTO outbox_probe(topic,entity,recipient,created,delivered)
 SELECT 'notifications','','',n,n>{args.rows} FROM generate_series(1,{args.rows * 2}) n;
ANALYZE outbox_probe;
"""
    for name, query in queries.items():
        if name == 'bounded-partial-index':
            sql += 'CREATE INDEX outbox_delivered ON outbox_probe(created,id) WHERE delivered; ANALYZE outbox_probe;\n'
        for iteration in range(4):
            sql += f'\\echo CASE {name} {iteration}\nBEGIN;\nEXPLAIN (ANALYZE,BUFFERS,FORMAT JSON) {query};\nROLLBACK;\n'
    # Capture only public environment information; never write connection settings/passwords.
    sql += "\\echo SERVER\nSELECT version();\n"
    result = subprocess.run([args.psql, '-X', '-q', '-A', '-t', '-v', 'ON_ERROR_STOP=1'], input=sql, text=True,
                            capture_output=True, check=True, timeout=180)
    samples = []
    for chunk in result.stdout.split('CASE ')[1:]:
        header, body = chunk.split('\n', 1)
        name, iteration = header.split()
        plan, _ = json.JSONDecoder().raw_decode(body.lstrip())
        samples.append(dict(case=name, iteration=int(iteration), warmup=iteration == '0', plan=plan[0]))
    medians = {name: statistics.median(s['plan']['Execution Time'] for s in samples
                                     if s['case'] == name and not s['warmup']) for name in queries}
    value = dict(dataset='temporary table; oldest pending rows precede expired delivered rows',
                 rowsPerCohort=args.rows, repetitions=3, os=platform.platform(),
                 postgres=result.stdout.split('SERVER\n', 1)[1].strip(),
                 medianExecutionMs=medians, samples=samples)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(value, indent=2) + '\n')
    print(json.dumps(medians))


if __name__ == '__main__':
    main()
