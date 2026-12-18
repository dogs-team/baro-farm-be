"""Replay paired outputs through the project validator and product selector."""
from collections import Counter
from math import ceil
from statistics import median
from .phase2 import load
from .phase5d import OUT, main
from .phase5 import RUNS, probe, read, write, digest
from .phase5_score import grades
from .phase5d_shop import anchored


def products(cards):
    return {c['ingredientName']:sorted(p['productId'] for p in c['products']) for c in cards}


def summarize(rows):
    stats={}
    for arm in ['C','D']:
        all_values=[row[arm] for row in rows]
        scored=[row[arm] for row in rows if row['scored']]
        ms=sorted(v['ms'] for v in all_values)
        stats[arm]=dict(n=len(scored),raw=sum(v['raw'] for v in scored),
            correct=sum(v['ok'] for v in scored),within=sum(v['ok'] and v['ms']<=3000 for v in scored),
            status=dict(Counter(v['status'] for v in all_values)),late=sum(t>3000 for t in ms),
            median=median(ms),p95=ms[ceil(.95*len(ms))-1],usd=sum(v['usd'] for v in all_values),
            tokens=[sum(v[k] for v in all_values) for k in ['input','output']],
            violations=sum(v['violation'] for v in all_values),
            forbidden=sum(v['forbidden'] for v in all_values),
            prompted=sum(v['prompted'] for v in all_values),
            targets=sum(len(v['targets']) for v in all_values),
            withCards=sum(bool(v['cards']) for v in all_values),
            cards=sum(len(v['cards']) for v in all_values))
    same=[r for r in rows if r['C']['id'] and r['C']['id']==r['D']['id']]
    stats['matched']=dict(count=len(same),sameProducts=sum(r['C']['cards']==r['D']['cards'] for r in same),
        lost=sum(len(r['C']['cards'].keys()-r['D']['cards'].keys()) for r in same),
        added=sum(len(r['D']['cards'].keys()-r['C']['cards'].keys()) for r in same),
        sameTargets=sum(r['C']['targets']==r['D']['targets'] for r in same))
    stats['paired']=dict(Counter(str(int(r['C']['ok']))+str(int(r['D']['ok'])) for r in rows if r['scored']))
    return stats


def score(data,rows,calls):
    aliases={k:g[0] for g in data['names'] for k in g}
    lookup={(r['case'],r['repeat'],r['arm']):r for r in calls}
    for row in rows:
        key=row['case'],row['repeat']
        answers={'C':lookup[*key,'choose']['raw']}
        try:
            answers['D']=anchored(row,lookup[*key,'D']['raw'],aliases)
        except (ValueError,KeyError,TypeError):
            pass
        row['answers']=answers
    _,verified=probe(data,rows)
    labels=grades()
    bad={(r['case'],r['repeat']):r['violations'] for r in read(RUNS/'phase3.json')['rows']}
    forbidden={x['caseId']:set(x['forbiddenPurchaseProductIds']) for x in load('dev-labels')}
    out=[]
    for row,v in zip(rows,verified,strict=True):
        if not v['eligible']:
            raise ValueError('invalid candidate set')
        cid=row['case']
        key=cid,row['repeat']
        item=dict(case=cid,repeat=row['repeat'],scored=cid in labels)
        for arm,name in [('C','choose'),('D','D')]:
            result=lookup[*key,name]
            val=v.get(arm) or {}
            selected=val.get('recipeId') or None
            raw=result['raw']['recipeId']
            cards=products(v.get(arm+'Cards',[]))
            fields=val.get('ingredients',[])
            item[arm]=dict(status=val.get('status',v.get(arm+'Reason','invalid_reference')),
                id=selected,rawId=raw,raw=raw in row['ids'] and labels.get(cid,{}).get(raw)==2,
                ok=labels.get(cid,{}).get(selected)==2,ms=result['ms'],usd=result['usd'],
                violation=selected in bad[key],input=result['usage']['prompt_tokens'],
                output=result['usage']['completion_tokens'],cards=cards,prompted=arm+'Prompt' in v,
                forbidden=any(forbidden[cid].intersection(ids) for ids in cards.values()),
                targets=sorted(x['sourceText'] for x in fields if x['state']=='NOT_FOUND_IN_CART' and x['searchTerm']))
        out.append(item)
    stats=summarize(out)
    write(OUT/'report.json',dict(stats=stats,rows=out,capture=digest(calls)))
    print(stats)


if __name__=='__main__':
    score(*main(False))
