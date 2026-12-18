"""Check replayed cards and score independent Phase 4 relevance labels."""
from collections import Counter
from math import ceil
from statistics import median
from .phase5_final import OUT, RUNS, inputs, labels, pool, probe, key, read, write, load, source
from .phase5d_score import products


def regression():
    data,rows=inputs()
    folder=RUNS/'phase5d'
    original={key(r):r for r in read(folder/'report.json')['rows']}
    calls={key(x):x for f in folder.glob('pairs-*.json') for x in read(f) if x['arm']=='D'}
    active=[r for r in rows if r['ids']]
    for r in active:
        r.update(server=True,answers=dict(D=calls[key(r)]['raw']))
    _,results=probe(data,active)
    checked=[]
    for r,v in zip(active,results,strict=True):
        c,d=[original[key(r)][a] for a in ['C','D']]
        val=v.get('D') or {}
        current=products(v.get('DCards',[]))
        lost=[q for q in c['cards'] if q not in d['cards']] if c['id'] and c['id']==d['id'] else []
        checked.append(dict(case=r['case'],repeat=r['repeat'],same=(val.get('recipeId') or None)==d['id'],
            missing=lost,recovered=[q for q in lost if current.get(q)==c['cards'][q]],
            removed=[q for q in d['cards'] if current.get(q)!=d['cards'][q]],
            added=[q for q in current if q not in d['cards']]))
    write(OUT/'regression.json',checked)
    print('replay',sum(r['same'] for r in checked),{k:sum(len(r[k]) for r in checked)
          for k in ['missing','recovered','added','removed']})


def stats(values):
    return [round(median(values),2),round(sorted(values)[ceil(.95*len(values))-1],2)]


def score():
    grades=labels(pool(),'blind')
    scored={cid for cid,_ in grades}
    records=read(OUT/'validated.json')
    calls={key(c):c for f in OUT.glob('choices-???.json') for c in read(f)}
    prior={(x['caseId'],x['repeat']):x for x in read(RUNS/'interpret01/rows.json') if x['arm']=='B'}
    ban={r['caseId']:set(r['forbiddenPurchaseProductIds']) for r in load('dev-labels')}
    es={key(r):(r,s) for r,s in source()}
    results={}
    pairs={}
    for mode in ['lex','both','D']:
        rows=[x for x in records if x['arm']==mode]
        assert len(rows)==114 and {key(r) for r in rows}==set(calls)
        times=[]
        for k,(r,s) in es.items():
            times.append(prior[k]['ms']+s['times']['lex' if mode=='D' else mode]+
                         (calls[k]['ms'] if mode=='D' and k in calls else 0))
        for x in rows:
            r,s=es[key(x)]
            x['grade']=grades.get((r['case'],x['id']))
            x['violation']=x['id'] in r['violations']
            x['ok']=x['grade']==2 and not x['violation']
            x['forbidden']=any(p['productId'] in ban[r['case']] for c in x['cards'] for p in c['products'])
            x['late']=mode=='D' and calls[key(x)]['ms']>3000
            if r['case'] in scored:
                pairs.setdefault(key(x),{})[mode]=x
        valid=[x for x in rows if x['case'] in scored]
        assert len(valid)==112
        results[mode]=dict(status=Counter(x['status'] for x in rows),ok=sum(x['ok'] for x in valid),
            within=sum(x['ok'] and not x['late'] for x in valid),latency=stats(times),
            unknown=sum(bool(x['id']) and x['grade'] is None for x in valid),
            violations=sum(x['violation'] for x in rows),forbidden=sum(x['forbidden'] for x in rows),
            cards=sum(len(x['cards']) for x in rows),withCards=sum(bool(x['cards']) for x in rows))
    for arm in ('both','lex'):
        results[arm]['paired']=Counter(str(int(p[arm]['ok']))+str(int(p['D']['ok'])) for p in pairs.values())
    historic={key(x):x for x in read(RUNS/'phase5d/report.json')['rows']}
    fresh=[]
    for x in records:
        if x['arm']!='D':
            continue
        c,d=[historic[key(x)][name] for name in ('C','D')]
        if c['id'] and c['id']==d['id']:
            for q in c['cards'].keys()-d['cards'].keys():
                fresh.append(x['id']==c['id'] and products(x['cards']).get(q)==c['cards'][q])
    results['freshCards']=[sum(fresh),len(fresh)]
    results.update(extraUsd=sum(x['usd'] for x in calls.values()),commonUsd=sum(x['usd'] for x in prior.values()),
                   modelMs=stats([x['ms'] for x in calls.values()]))
    write(OUT/'score.json',dict(summary=results,rows=records))
    print(results)


if __name__=='__main__':
    regression()
    if (OUT/'validated.json').exists():
        score()
