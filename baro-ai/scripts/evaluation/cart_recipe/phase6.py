"""One locked, paired holdout replay. No label or judge input in model prompts."""
import json
import os
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from hashlib import sha256
from tempfile import TemporaryDirectory
from time import perf_counter

from .paid import authorize
from .interpret import HERE, java, variants, message
from .phase2 import ROOT, SET, CATALOG, RUNS, read, write, load, digest, check_split, catalog_lock
from .phase3 import groups
from .phase4_es import api, base_query, filters, fuse
from .phase5 import probe, call, historical_jar

OUT = RUNS/'phase6'
DATA = SET.parent/'phase6'
ARMS = ('old', 'new')
MODEL = 'gpt-6-luna'


def verify(cases, prior, actual, expected):
    if actual != expected:
        raise ValueError('catalog drift')
    check_split(prior, cases)


def paired(rows, cases, metric):
    keys = [(c,i,a) for c in cases for i in (1,2) for a in ARMS]
    values = {(r['case'],r['repeat'],r['arm']):int(r[metric]) for r in rows}
    if len(rows)!=len(keys) or set(values)!=set(keys):
        raise ValueError('incomplete pairs')
    changes = [values[c,i,'new']-values[c,i,'old'] for c in cases for i in (1,2)]
    return [changes.count(x) for x in (1,0,-1)]


def check_budget(count, spent, size):
    if count+size>300 or spent>=.20:
        raise ValueError('budget')


def snapshot():
    data = read(CATALOG)
    lock = read(SET/'lock.json')
    if catalog_lock(data)!=lock['catalog']:
        raise ValueError('catalog drift')
    index = read(RUNS/'phase4-es/run.json')['index']
    aliases = {t:g[0] for g in data['names'] for t in g}
    hits = api(index+'/_search',dict(size=726,track_total_hits=True,
               _source=['rid','text','keys','stepKeys']),'POST')['hits']
    if hits['total']['value']!=726 or len(hits['hits'])!=726:
        raise ValueError('index size')
    for hit in hits['hits']:
        rid=hit['_id']
        doc=data['recipe'][rid]
        if hit['_source']!=dict(rid=rid,text='\n'.join([doc['title'],doc['ingredientsText'],*doc['steps']]),
                keys=sorted(groups(doc['ingredientKeys'],aliases)),
                stepKeys=sorted(groups(doc['stepIngredientKeys'],aliases))):
            raise ValueError('index drift')
    return data, index, aliases


def products(case, data):
    result=[]
    for item in case['cart']:
        x=data['product'][item['productId']]
        e=x['ingredientNormalization']
        proof=dict(name=e['key'],text=x['productName'],context=x['productCategoryName'],
                   quote=e['evidence'],form=e['form'])
        result.append(dict(productId=x['productId'],rawName=x['productName'],
                      category=x['productCategoryName'],term=x['normalizedIngredientName'],proof=proof))
    return result


def search(index, row, aliases):
    def hits(query):
        res=api(index+'/_search',dict(query,size=726,_source=False),'POST')
        if res['timed_out'] or res['_shards']['failed']:
            raise ValueError('partial search')
        return [x['_id'] for x in res['hits']['hits']]
    src=dict(cart=[p['term'] for p in row['products']],input=row['intent'])
    start=perf_counter()
    base=hits(base_query(src,aliases))
    text=row['intent']['semanticQuery'].strip()
    if base and text and row['arm']=='new':
        condition=filters(src,aliases)
        lex=hits(dict(query=dict(bool=dict(filter=[condition],must=[dict(match=dict(text=text))])),
                      sort=[{'_score':'desc'},{'rid':'asc'}]))
        if not set(lex)<=set(base):
            raise ValueError('filter leakage')
        base=fuse(base,lex)
    row.update(searchMs=round((perf_counter()-start)*1000,2),pool=len(base))
    return base[:3]


def experiment_hashes(files):
    hashes = {path.name: sha256(path.read_bytes()).hexdigest() for path in files}
    # 두 빌드의 파일명이 같아 선택 재생에 쓰는 보존본은 경로까지 기록한다.
    archived = historical_jar()
    hashes[f'phase6/archive/{archived.name}'] = sha256(archived.read_bytes()).hexdigest()
    return hashes


def freeze(data,index,aliases):
    with TemporaryDirectory() as tmp:
        cfg=json.loads(subprocess.check_output(java(tmp),text=True).splitlines()[-1])
    prompts=variants(cfg['prompt'])
    historical=read(RUNS/'interpret01/plan.json')
    dev=load('dev')
    if historical['schema']!=cfg['schema'] or any(
            historical['inputs'][c['caseId']]!=[message(c,data['product'],p) for p in prompts] for c in dev):
        raise ValueError('interpretation version')
    known=read(RUNS/'phase3.json')['rows'][0]
    sample=dict(case=known['case'],query=known['query'],products=products(dev[0],data),
                intent=known['input'],arm='new',personalized=True,server=True)
    ids=search(index,sample,aliases)
    sample['docs']=[data['recipe'][k] for k in ids]
    _, outputs=probe(data,[sample])
    saved=read(RUNS/'phase5-quote/pairs.json')
    if outputs[0]['prompt']!=next(j['prompt'] for j in saved['jobs']
            if j['arm']=='reason' and j['case']==sample['case'] and j['repeat']==1):
        raise ValueError('development replay')
    files=[next((ROOT/'build/libs').glob('baro-ai-*.jar')), SET/'lock.json',
           *[HERE/f for f in ('InterpretProbe.java','ChoiceProbe.java','phase6.py','phase4.py',
                              'phase4_es.py','phase5.py','interpret.py','interpret-v2.txt')]]
    return dict(model=MODEL,prompts=prompts,schema=cfg['schema'],index=index,lock=read(SET/'lock.json'),
                hashes=experiment_hashes(files),
                n=30,repeats=2,maxCalls=300,stopUSD=.20,timeout=15,arms=list(ARMS))


def capture(stage, jobs, schemas, paid, permit):
    """Persist attempts before transmission. Never silently retry an interrupted batch."""
    plan=dict(model=MODEL,schemas=schemas,jobs=jobs)
    path=OUT/(stage+'.json')
    if path.exists() and read(path)!=plan:
        raise ValueError('plan drift')
    write(path,plan)
    prior=[r for f in OUT.glob('*-???.json') for r in read(f)]
    results=[]
    with ThreadPoolExecutor(max_workers=4) as pool:
        for i in range(0,len(jobs),4):
            f=OUT/f'{stage}-{i:03}.json'
            chunk=jobs[i:i+4]
            if f.exists():
                batch=read(f)
            else:
                if not paid or not os.getenv('OPENAI_API_KEY'):
                    raise ValueError('missing capture')
                check_budget(len(prior),sum(r['usd'] or 0 for r in prior),len(chunk))
                if any(r.get('error','').isdigit() for r in prior) or sum('error' in r for r in prior)>=4:
                    raise ValueError('provider failure')
                permit.reserve(len(chunk))
                with f.open('x') as stream:
                    batch=list(pool.map(lambda j:call(plan,j),chunk))
                    permit.record([r['usd'] for r in batch])
                    json.dump(batch,stream,ensure_ascii=False)
                prior.extend(batch)
                if i%20==0:
                    print(stage,len(prior),sum(r['usd'] or 0 for r in prior),flush=True)
            for job,r in zip(chunk,batch,strict=True):
                if any(job[k]!=r[k] for k in ('case','repeat','arm')) or r.get('model',MODEL)!=MODEL:
                    raise ValueError('call drift')
            results.extend(batch)
    return results


def normalized(calls,rows):
    inputs=[json.dumps(dict(raw=c['raw'],query=r['query'])) for c,r in zip(calls,rows,strict=True) if c['raw']]
    with TemporaryDirectory() as folder:
        lines=subprocess.check_output(java(folder)+['normalized'],input='\n'.join(inputs),text=True)
    output=[json.loads(s.partition('=')[2]) for s in lines.splitlines() if s.startswith('normalized=')]
    if len(inputs)!=len(output):
        raise ValueError('missing interpretation')
    values=iter(output)
    return [next(values) if c['raw'] else None for c in calls]


def replay(cases, data, index, aliases, cfg, paid):
    permit = authorize('phase6/'+OUT.name, cfg) if paid else None
    rows=[]
    jobs=[]
    for rep in (1,2):
        for i,c in enumerate(cases):
            for arm in (ARMS if (i+rep)%2 else ARMS[::-1]):
                new=arm=='new'
                rows.append(dict(case=c['caseId'],repeat=rep,arm=arm,products=products(c,data),
                            query=c['body']['query'],server=new,personalized=new,ids=[],calls=[]))
                jobs.append(dict(case=c['caseId']+'-'+arm,repeat=rep,arm='intent',
                          prompt=message(c,data['product'],cfg['prompts'][int(new)])))
    calls=capture('interpret',jobs,dict(intent=cfg['schema']),paid,permit)
    shortlist=[]
    for r,c,intent in zip(rows,calls,normalized(calls,rows),strict=True):
        r['calls'].append(c)
        r['intent']=intent
        if not intent:
            r['status']=c.get('error','intentRejected')
        elif intent['intent']=='OUT_OF_SCOPE':
            r['status']='outOfScope'
        else:
            for rid in search(index,r,aliases):
                shortlist.append(dict(r,docs=[data['recipe'][rid]],answers={}))
            r['status']='empty'
    _, checks=probe(data,shortlist)
    for x,v in zip(shortlist,checks,strict=True):
        if v['eligible']:
            x['ids'].append(x['docs'][0]['recipeId'])
    active=[r for r in rows if r['ids']]
    for r in active:
        r['docs']=[data['recipe'][k] for k in r['ids']]
    schema,prompts=probe(data,active)
    jobs=[]
    schemas={'old':schema}
    pending=[]
    for r,p in zip(active,prompts,strict=True):
        if not p['prompt']:
            r['status']='noPrompt'
            continue
        if r['server']:
            if p['schema']!=schemas.setdefault('new',p['schema']):
                raise ValueError('choice schema')
        pending.append(r)
        jobs.append(dict(case=r['case'],repeat=r['repeat'],arm=r['arm'],prompt=p['prompt']))
    replies=capture('choose',jobs,schemas,paid,permit)
    validated=[]
    for r,c in zip(pending,replies,strict=True):
        r['calls'].append(c)
        if not c['raw']:
            r['status']=c.get('error','emptyChoice')
            continue
        r['answers']={r['arm']:c['raw']}
        validated.append(r)
    _,checks=probe(data,validated)
    purchases=[]
    jobs=[]
    schemas={}
    for r,v in zip(validated,checks,strict=True):
        a=r['arm']
        if a+'Prompt' in v:
            if r['server']:
                raise ValueError('unexpected extra model call')
            purchases.append(r)
            jobs.append(dict(case=r['case'],repeat=r['repeat'],arm=a,prompt=v[a+'Prompt']))
            schemas[a]=v['purchaseSchema']
    if jobs:
        for r,c in zip(purchases,capture('shop',jobs,schemas,paid,permit),strict=True):
            r['calls'].append(c)
            if c['raw']:
                r['purchaseReplies']={r['arm']:c['raw']}
        _,checks=probe(data,validated)
    for r,v in zip(validated,checks,strict=True):
        a=r['arm']
        r.update(choice=v.get(a) or {},cards=v.get(a+'Cards',[]),checkMs=v[a+'CheckMs'])
        r['status']=r['choice'].get('status',v.get(a+'Reason','rejected'))
    for r in rows:
        r.pop('docs',None)
    return rows


def main(paid):
    # A completed capture includes non-reproducible timings. Never overwrite it on replay.
    if (OUT/'complete.json').exists():
        raise SystemExit('Final split already evaluated. Use cart_recipe.phase6_score --score.')
    data,index,aliases=snapshot()
    cfg=freeze(data,index,aliases)
    path=OUT/'freeze.json'
    if not path.exists():
        if not paid or OUT.exists():
            raise ValueError('need fresh directory and explicit paid run')
        write(path,cfg)
    if cfg!=read(path):
        raise ValueError('configuration drift')
    cases=load('final')
    verify(cases,load('dev')+load('edge'),catalog_lock(data),cfg['lock']['catalog'])
    if len({c['caseId'] for c in cases})!=30 or len(cases)!=30:
        raise ValueError('holdout size')
    rows=replay(cases,data,index,aliases,cfg,paid)
    if freeze(*snapshot())!=cfg or cases!=load('final'):
        raise ValueError('run drift')
    write(OUT/'rows.json',rows)
    write(OUT/'complete.json',dict(rows=digest(rows),freeze=digest(cfg)))
    print(len(rows),sum(len(r['calls']) for r in rows),flush=True)


if __name__=='__main__':
    main(sys.argv[1:]==['--paid'])
