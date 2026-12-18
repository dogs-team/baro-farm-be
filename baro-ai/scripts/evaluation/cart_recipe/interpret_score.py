"""Offline paired evaluation. Labels never go to the provider."""
from collections import Counter
import json
from math import ceil
from statistics import median
import subprocess
import sys
from tempfile import TemporaryDirectory

from .interpret import MODELS, java, order, message, variants
from .phase2 import RUNS, CATALOG, SET, catalog_lock, digest, load, read, write
from .phase2_score import groups


def validate(cmd, rows, queries):
    records = [json.dumps(dict(raw=r['raw'], query=queries[r['caseId']])) for r in rows if r['raw']]
    output = subprocess.check_output(cmd+['validate'], input='\n'.join(records)+'\n', text=True)
    checks = [s == 'validation=true' for s in output.splitlines() if s.startswith('validation=')]
    if len(checks) != len(records):
        raise ValueError('validator missing rows')
    checks = iter(checks)
    return [next(checks) if r['raw'] else False for r in rows]


def summarize(rows):
    latencies = sorted(r['ms'] for r in rows)
    repeated = {}
    for row in rows:
        repeated.setdefault(row['caseId'], []).append(row['terms'])
    return dict(n=len(rows), errors=sum(not r['raw'] for r in rows),
                required=sum(r['correct'][0] for r in rows), excluded=sum(r['correct'][1] for r in rows),
                expected=[sum(r['expected'][i] for r in rows) for i in (0,1)],
                extra=[sum(r['extra'][i] for r in rows) for i in (0,1)],
                exact=sum(r['exact'] for r in rows), valid=sum(r['valid'] for r in rows),
                exactValid=sum(r['exact'] and r['valid'] for r in rows),
                under3=sum(r['exact'] and r['valid'] and r['ms']<=3000 for r in rows),
                slow=sum(r['ms']>3000 for r in rows),
                same=sum(a==b and a is not None for a,b in repeated.values()),
                median=median(latencies), p95=latencies[ceil(len(rows)*.95)-1],
                usd=round(sum(r['usd'] for r in rows),6),
                tokens=sum(r.get('usage',{}).get('total_tokens',0) for r in rows))


def score(folder):
    plan,rows = read(folder/'plan.json'),read(folder/'rows.json')
    if read(folder/'complete.json') != dict(plan=digest(plan),rows=digest(rows)):
        raise ValueError('changed run')
    dev = load('dev')
    labels = {l['caseId']:l for l in load('dev-labels')}
    data = read(CATALOG)
    if catalog_lock(data)!=read(SET/'lock.json')['catalog'] or digest(dev)!=plan['dev']:
        raise ValueError('snapshot changed')
    queries = {c['caseId']:c['body']['query'] for c in dev}
    if [(r['caseId'],r['repeat'],r['arm']) for r in rows] != order(queries):
        raise ValueError('incomplete experiment')
    aliases = {term:g[0] for g in data['names'] for term in g}
    with TemporaryDirectory() as work:
        cmd = java(work)
        base = json.loads(subprocess.check_output(cmd,text=True).splitlines()[-1])
        prompts = variants(base['prompt'])
        if plan['schema']!=base['schema'] or any(plan['inputs'][c['caseId']] != [
                message(c,data['product'],p) for p in prompts] or
                labels[c['caseId']]['inputHash']!=digest(c) for c in dev):
            raise ValueError('prompt, schema or reference changed')
        checks = validate(cmd,rows,queries)
    for r,valid in zip(rows,checks,strict=True):
        if r['model']!=MODELS[int(r['arm'] in 'CD')] or r.get('returnedModel',r['model'])!=r['model']:
            raise ValueError('model mismatch')
        label = labels[r['caseId']]
        expected = groups(label,label,aliases)
        raw = r['raw']
        actual = groups(raw,label,aliases) if raw else (set(),set())
        r.update(terms=[sorted(a) for a in actual] if raw else None, valid=valid,
                 exact=bool(raw) and actual==expected, expected=list(map(len,expected)),
                 correct=[len(a&b) for a,b in zip(actual,expected)],
                 extra=[len(a-b) for a,b in zip(actual,expected)])
    result = {k:summarize([r for r in rows if r['arm']==k]) for k in 'ABCD'}
    return dict(summary=result, labels=digest(labels), rows=rows)


if __name__=='__main__':
    if len(sys.argv)!=2 or not sys.argv[1].isalnum():
        raise SystemExit('run name required')
    folder = RUNS/sys.argv[1]
    report = score(folder)
    write(folder/'replay.json', report)
    print(report['summary'])
