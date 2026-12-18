"""Development metrics using historical D and paired product IDs."""
from collections import Counter
from math import ceil
from statistics import median
from .phase5 import RUNS, read, write, inputs
from .phase5e_shop import OUT, batches
from .phase5d_score import products
from .phase5_score import grades
from .phase2 import load
from .phase3 import groups


def key(r):
    return r['case'],r['repeat']


def aggregate(rows):
    times=sorted(x['ms'] for x in rows)
    return dict(n=len(rows),cost=round(sum(x['usd'] for x in rows),8),
                median=median(times),p95=times[ceil(.95*len(times))-1])


def combine(*parts):
    return {k:sum(x[k] for x in parts if x) for k in ('ms','usd')}


def score():
    data,old=inputs()
    aliases={k:g[0] for g in data['names'] for k in g}
    baseline={key(r):r for r in read(RUNS/'phase5d/report.json')['rows']}
    prior={(x['caseId'],x['repeat']):x for x in read(RUNS/'interpret01/rows.json') if x['arm']=='B'}
    checked={key(r):r['result'] for r in read(OUT/'checked.json')}
    calls={stage:{key(r):r for r in batches(stage)} for stage in ['intent','choice','confirm']}
    labels=grades()
    refs={x['caseId']:x for x in load('dev-labels')}
    rows=[]
    controls=[]
    missing=[]
    garlic=['다진마늘 1kg 1팩','마늘/깐마늘 대서 10kg 포']
    expected=[garlic[:1],garlic[1:],[],garlic,[],garlic]
    for r in read(OUT/'retrieval.json'):
        k=key(r)
        cid=r['case']
        v=checked.get(k,{})
        value=v.get('E') or {}
        rid=value.get('recipeId') or None
        cards=products(v.get('ECards',[]))
        stages=[c[k] for c in calls.values() if k in c]
        item=dict(case=cid,repeat=k[1],id=rid,calls=len(stages),cards=cards,
                  status=value.get('status',v.get('EReason','reject' if r['ids'] else 'empty')),
                  **combine(*stages))
        if cid.startswith('P'):
            names=[data['product'][pid]['productName'] for quote,ids in cards.items()
                   if '마늘' in quote for pid in ids]
            target=expected[int(cid[1:])-1]
            item.update(names=names,passed=bool(rid) and sorted(names)==sorted(target)
                        and len(stages)==(3 if cid in ('P1','P2') else 2))
            controls.append(item)
            continue
        b=baseline.get(k,{})
        ref=refs[cid]
        item.update(scored=bool(b.get('scored')),old=combine(prior[k],b.get('D')),
                    forbidden=any(set(ids)&set(ref['forbiddenPurchaseProductIds']) for ids in cards.values()))
        if rid:
            doc=data['recipe'][rid]
            keys=groups(doc['ingredientKeys'],aliases)
            item['violation']=bool(groups(ref['requiredIngredients'],aliases)-keys or
                groups(ref['excludedIngredients'],aliases)&(keys|groups(doc['stepIngredientKeys'],aliases)))
        if item['scored']:
            item.update(grade=labels[cid].get(rid),ok=labels[cid].get(rid)==2,
                        priorOk=b['D']['ok'],late=calls['choice'][k]['ms']>3000)
        if b and b['C']['id'] and b['C']['id']==b['D']['id']:
            for quote in b['C']['cards'].keys()-b['D']['cards'].keys():
                record=dict(case=cid,repeat=k[1],quote=quote,same=rid==b['D']['id'])
                for arm in ['explicit','E']:
                    record[arm]=record['same'] and products(v.get(arm+'Cards',[])).get(quote)==b['C']['cards'][quote]
                missing.append(record)
        rows.append(item)
    scored=[x for x in rows if x['scored']]
    assert len(scored)==112 and len(missing)==7 and len(controls)==12
    stats=dict(allCalls=sum(map(len,calls.values())),total=round(sum(x['usd'] for x in rows+controls),8),
               previous=aggregate([x['old'] for x in rows]),current=aggregate(rows),
               stages={s:aggregate([v for k,v in values.items() if k[0].startswith('D')])
                       for s,values in calls.items() if s!='confirm'},
               status=Counter(x['status'] for x in rows),counts=Counter(x['calls'] for x in rows),
               paired=Counter(str(int(x['priorOk']))+str(int(x['ok'])) for x in scored),
               within=sum(x['ok'] and not x['late'] for x in scored),
               ungraded=[key(x) for x in scored if x['id'] and x['grade'] is None],
               forbidden=sum(x['forbidden'] for x in rows),violations=sum(x.get('violation',False) for x in rows),
               controls=sum(x['passed'] for x in controls))
    print(stats,missing)
    write(OUT/'report.json',dict(stats=stats,missing=missing,rows=rows,controls=controls))


if __name__=='__main__':
    score()
