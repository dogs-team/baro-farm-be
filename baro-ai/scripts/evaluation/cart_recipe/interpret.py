"""Paired development-only prompt experiment. Paid calls require --paid."""
import json
import os
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from tempfile import TemporaryDirectory
from time import monotonic
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from zipfile import ZipFile

from .paid import authorize
from .phase2 import CATALOG, ROOT, RUNS, SET, catalog_lock, digest, load, read, write

HERE = Path(__file__).parent
MODELS = ['gpt-6-luna', 'gpt-6.1-terra']


def java(work):
    jar, = (ROOT/'build/libs').glob('baro-ai-*.jar')
    return compile_probe(work, jar, 'InterpretProbe')


def compile_probe(work, jar, name):
    with ZipFile(jar) as archive:
        entries = [path for path in archive.namelist() if path.startswith(('BOOT-INF/classes/', 'BOOT-INF/lib/'))]
        archive.extractall(work, entries)
    classpath = f'{work}/BOOT-INF/classes:{work}/BOOT-INF/lib/*:{work}'
    subprocess.run(['javac', '-proc:none', '-cp', classpath, '-d', work, str(HERE/f'{name}.java')], check=True)
    return ['java', '-cp', classpath, f'com.barofarm.ai.recipe.service.{name}']


def order(ids):
    return [(cid, rep, 'ABCD'[(j+i+rep-1) % 4]) for rep in (1, 2)
            for i, cid in enumerate(ids) for j in range(4)]


def variants(prompt):
    extra = (HERE/'interpret-v2.txt').read_text()
    original = prompt.removesuffix(extra)
    return [original, original + extra]


def message(case, products, prompt):
    items = []
    for item in case['cart']:
        pid = item['productId']
        term = products[pid]['normalizedIngredientName']
        if not term:
            raise ValueError('unresolved product')
        items.append(dict(productId=pid, state='KNOWN', term=term, evidenceField='INDEX', evidence=term))
    def wire(value):
        return json.dumps(value, ensure_ascii=False, separators=(',', ':'))
    return prompt + '\n장바구니 재료 ' + wire(items) + '\n발화 ' + wire([case['body']['query'].strip()])


def request(plan, job):
    cid, rep, arm = job
    model = MODELS[int(arm in 'CD')]
    content = plan['inputs'][cid][int(arm in 'BD')]
    payload = dict(model=model, reasoning_effort='none', store=False, max_completion_tokens=512,
                   messages=[dict(role='user', content=content)],
                   response_format=dict(type='json_schema', json_schema=dict(
                       name='RecipeInterpretation', strict=True, schema=plan['schema'])))
    req = Request('https://api.openai.com/v1/chat/completions', data=json.dumps(payload).encode(),
                  headers={'Content-Type':'application/json', 'Authorization':'Bearer '+os.environ['OPENAI_API_KEY']})
    row = dict(caseId=cid, repeat=rep, arm=arm, model=model, usd=0, raw=None)
    start = monotonic()
    try:
        with urlopen(req, timeout=plan['timeout']) as res:
            out = json.load(res)
        u = out['usage']
        row.update(usage=u, returnedModel=out['model'],
                   usd=(u['prompt_tokens'] + 5*u['completion_tokens'])*(1 if arm in 'CD' else .1)/1e6)
        row['raw'] = json.loads(out['choices'][0]['message']['content'])
    except HTTPError as err:
        row['error'] = str(err.code)
        print(err.code, json.loads(err.read())['error']['message'][:220] if err.code == 400 else '', flush=True)
    except (OSError, ValueError, KeyError, TypeError) as err:
        row['error'] = type(err).__name__
    row['ms'] = round((monotonic()-start)*1000)
    return row


def run(folder):
    data = read(CATALOG)
    if catalog_lock(data) != read(SET/'lock.json')['catalog']:
        raise ValueError('catalog drift')
    cases = load('dev')
    with TemporaryDirectory() as work:
        base = json.loads(subprocess.check_output(java(work), text=True).splitlines()[-1])
    prompts = variants(base['prompt'])
    inputs = {c['caseId']:[message(c, data['product'], p) for p in prompts] for c in cases}
    plan = dict(inputs=inputs, dev=digest(cases), schema=base['schema'], models=MODELS, timeout=15, stopUSD=.8)
    permit = authorize('interpret/'+folder.name, plan)
    folder.mkdir(exist_ok=False)
    write(folder/'plan.json', plan)
    jobs = order(inputs)
    rows = []
    with ThreadPoolExecutor(max_workers=4) as pool:
        for i in range(0,len(jobs),4):
            permit.reserve(len(jobs[i:i+4]))
            batch = list(pool.map(lambda job: request(plan, job), jobs[i:i+4]))
            permit.record([r['usd'] if 'usage' in r else None for r in batch])
            rows.extend(batch)
            write(folder/'rows.json', rows)
            cost = sum(r['usd'] for r in rows)
            if i%40 == 0:
                print(len(rows),cost, flush=True)
            if cost >= plan['stopUSD'] or any(r.get('error','').isdigit() for r in batch) or sum(
                    'error' in r for r in rows) >= 8:
                raise RuntimeError('stopped paid experiment')
    write(folder/'complete.json', dict(plan=digest(plan),rows=digest(rows)))


if __name__ == '__main__':
    if len(sys.argv)!=3 or not sys.argv[1].isalnum() or sys.argv[2]!='--paid':
        raise SystemExit('fresh run name and --paid required')
    run(RUNS/sys.argv[1])
