"""Phase 2. Capture reads inputs only. Default to fixed responses. Paid runs use dev only."""
from contextlib import nullcontext
from hashlib import sha256
from pathlib import Path
from time import monotonic
from urllib.error import HTTPError
from uuid import uuid4

from .paid import authorize
from .evidence import read, write, digest, ROOT, RUNS, SET, check_digest, check_split, load
from .snapshot import catalog_lock, CATALOG, snapshot
from .replay import prepare, disposable
from .fixed import fixed_provider
from .app import application, PORT
from .run import SHOP, LocalApi, enrich, shopping_sql, PaidGuard


def live_plan():
    return dict(repeats=2, order='dev consecutive repeats', provider='gpt-6-luna',
                timeoutSeconds=3, allowedNewConstraintViolations=0,
                estimatedUSD=[0.05, 0.12], stopAtKnownUSD=0.15)


def config(paid=False):
    files = [Path(__file__).with_name(n) for n in ('phase2.py', 'fixed.py', 'app.py', 'run.py',
             'evidence.py', 'snapshot.py', 'replay.py', 'EvaluationApp.java', 'paid.py')]
    files.extend([ROOT / 'scripts/local/shopping_cart.py', next((ROOT / 'build/libs').glob('baro-ai-*.jar'))])
    return dict(plan=live_plan() if paid else load('plan'),
                inputs={n:digest(load(n)) for n in (('dev',) if paid else ('dev','edge'))},
                catalog=read(SET/'lock.json')['catalog'],
                files={f.name:sha256(f.read_bytes()).hexdigest() for f in files})


def capture(folder, paid=False):
    frozen = config(paid)
    permit = authorize('phase2/'+folder.name, frozen) if paid else None
    guard = PaidGuard()
    spend = 0
    data = snapshot()
    if catalog_lock(data) != frozen['catalog']:
        raise ValueError('catalog drift')
    folder.mkdir(parents=True, exist_ok=False)
    write(folder/'config.json', frozen)
    cases = load('dev') if paid else load('dev') + load('edge')
    rows = []
    for fault in ((None,) if paid else (None, 'products', 'choose', 'interpret')):
        app = folder/(fault or 'base')
        events = []
        provider = nullcontext(None) if paid else fixed_provider(events, fault)
        with provider as stub, application(app, data['meta']['version'], stub, fault=fault):
            for c in cases:
                if c.get('fault') != fault:
                    continue
                api = LocalApi()
                with disposable(api, shopping_sql, SHOP) as user:
                    prepare(api, SHOP, user, c['cart'], {})
                    for rep in range(1, frozen['plan']['repeats']+1):
                        if permit:
                            permit.reserve(2)
                        api.trace_id = uuid4().hex
                        row = dict(caseId=c['caseId'], repeat=rep, traceId=api.trace_id,
                                   cart={i['productId']:i['quantity'] for i in c['cart']}, request=c['body'])
                        start = monotonic()
                        try:
                            status, wire = api(f'http://127.0.0.1:{PORT}/api/v1/recommendations/recipes/{user}',
                                               'POST', user, c['body'])
                            row.update(status='RECEIVED', http=status, response=wire['data'])
                        except HTTPError as err:
                            row.update(status='FAILED', http=err.code)
                        except (OSError, KeyError, ValueError) as err:
                            row.update(status='FAILED', error=type(err).__name__)
                        row['elapsedMs'] = round((monotonic()-start)*1000,2)
                        enrich(row, app, data)
                        rows.append(row)
                        if paid:
                            guard.observe(row)
                            models = row.get('trace', {}).get('models', [])
                            permit.record([m.get('costUSD') for m in models])
                            spend += sum(m.get('costUSD', 0) for m in models)
                            if guard.reason or not models or spend >= frozen['plan']['stopAtKnownUSD']:
                                write(folder/'rows.json', rows)
                                write(folder/'stopped.json', dict(reason=guard.reason or 'usage guard'))
                                raise RuntimeError('stopped paid run')
                write(folder/'rows.json', rows)
                print(c['caseId'], len(rows), flush=True)
    if config(paid)!=frozen or catalog_lock(snapshot())!=frozen['catalog'] or len(rows)!=len(cases)*frozen['plan']['repeats']:
        raise ValueError('run drift')
    write(folder/'complete.json', dict(rows=digest(rows), config=digest(frozen)))


if __name__ == '__main__':
    import sys
    if sys.argv[2:] not in ([], ['--paid']) or len(sys.argv)<2 or not sys.argv[1].isalnum():
        raise SystemExit('provide a fresh local run name')
    capture(RUNS / sys.argv[1], paid=sys.argv[2:] == ['--paid'])
