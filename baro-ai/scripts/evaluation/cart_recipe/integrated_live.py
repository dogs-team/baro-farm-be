"""Replay locked v3 carts through the integrated HTTP endpoint. Explicit paid opt-in only."""
from time import monotonic
from uuid import uuid4
import argparse
import os

from .paid import authorize
from .app import application, PORT
from .evidence import ROOT, SET, RUNS, read, write, digest, load
from .replay import disposable, prepare
from .run import SHOP, LocalApi, enrich, shopping_sql, PaidGuard
from .snapshot import snapshot, catalog_lock

OUT = RUNS / 'integrated-live'


def plan(cases):
    from .app import fingerprint
    jar, = (ROOT/'build/libs').glob('baro-ai-*.jar')
    return dict(inputs={s:digest(c) for s,c in cases.items()}, repeats=2,
                catalog=read(SET/'lock.json')['catalog'], build=fingerprint(jar))


def capture(folder, splits, ceiling, budget, stub=None):
    if not stub and not os.getenv('OPENAI_API_KEY'):
        raise ValueError('missing key')
    if folder.exists():
        raise FileExistsError(folder)
    cases = {s: load(s) for s in splits}
    approved = None if stub else plan(cases)
    permit = None if stub else authorize('integrated/'+folder.name, approved)
    data = snapshot()
    if catalog_lock(data) != read(SET/'lock.json')['catalog']:
        raise ValueError('catalog drift')
    folder.mkdir(parents=True, exist_ok=False)
    write(folder/'plan.json', dict(inputs={s:digest(c) for s,c in cases.items()},
          catalog=catalog_lock(data), ceiling=ceiling, budget=budget, paid=not stub))
    guard = PaidGuard()
    calls = spend = 0
    with application(folder/'app', data['meta']['version'], stub,
                     approved_build=None if stub else approved['build']):
        for split, group in cases.items():
            rows = []
            for c in group:
                api = LocalApi()
                with disposable(api, shopping_sql, SHOP) as user:
                    prepare(api, SHOP, user, c['cart'], {})
                    for rep in (1, 2):
                        if calls + 2 > ceiling or spend >= budget:
                            raise RuntimeError('budget reached')
                        if permit:
                            permit.reserve(2)
                        api.trace_id = uuid4().hex
                        row = dict(caseId=c['caseId'], repeat=rep, traceId=api.trace_id,
                                   cart={p['productId']:p['quantity'] for p in c['cart']}, request=c['body'])
                        start = monotonic()
                        status, wire = api(f'http://127.0.0.1:{PORT}/api/v1/recommendations/recipes/{user}',
                                           'POST', user, c['body'])
                        row.update(elapsedMs=round((monotonic()-start)*1000,2), status='RECEIVED',
                                   http=status, response=wire['data'])
                        enrich(row, folder/'app', data)
                        rows.append(row)
                        write(folder/(split+'.json'), rows)
                        guard.observe(row)
                        models = row['trace'].get('models', [])
                        if permit:
                            permit.record([m.get('costUSD') for m in models])
                        calls += len(models)
                        spend += sum(m.get('costUSD',0) for m in models)
                        print(c['caseId'],rep,row['response']['reason'],calls,round(spend,7),flush=True)
                        if guard.reason or not models or len(models)>2:
                            raise RuntimeError(guard.reason or 'missing or unexpected calls')
            write(folder/(split+'-complete.json'), digest(rows))
    if catalog_lock(snapshot()) != catalog_lock(data):
        raise ValueError('catalog drift')
    write(folder/'complete.json', dict(calls=calls, knownUSD=round(spend,7)))


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group(required=True)
    for option in ('--plan','--paid'):
        mode.add_argument(option, choices=['final','both'])
    parser.add_argument('--run', default=OUT.name)
    args = parser.parse_args()
    if not args.run.replace('-', '').replace('_','').isalnum():
        parser.error('invalid run ID')
    both = (args.plan or args.paid)=='both'
    splits = ['final','dev'] if both else ['final']
    if args.plan:
        print('scope=integrated/'+args.run,'inputs='+digest(plan({s: load(s) for s in splits})))
    else:
        capture(RUNS/args.run, splits, 360 if both else 120, .20 if both else .08)
