"""Export masked review sheets and score only after independent annotation."""
from math import ceil,log2
from statistics import mean
from .phase4_es import OUT,MODES
from .phase2 import RUNS,SET,CATALOG,load,read,write,digest

DATA=SET.parent/'phase4-es'


def source():
    prev=read(RUNS/'phase3.json')
    run=read(OUT/'run.json')
    if run['source']!=digest(prev):
        raise ValueError('stale')
    rows=list(zip(prev['rows'],run['rows'],strict=True))
    for r,s in rows:
        if (r['case'],r['repeat'])!=(s['case'],s['repeat']):
            raise ValueError('request drift')
        base=[x['id'] for x in r['pool']]
        for m in MODES:
            ids=s['ranks'][m]
            if sorted(ids)!=sorted(base) or ((m=='base' or not r['input']['semanticQuery'].strip()) and ids!=base):
                raise ValueError('filter or order drift')
    return rows


def pool(k=3,mode=None):
    recipes=read(CATALOG)['recipe']
    eligible={x['caseId'] for x in load('dev-labels') if x['expectedReason']=='OK'}
    records={}
    for r,s in source():
        if r['case'] not in eligible:
            continue
        for m in ([mode] if mode else MODES):
            for rid in s['ranks'][m][:k]:
                d=recipes[rid]
                row=dict(case=r['case'],id=rid,request=r['query'],title=d['title'],
                         ingredients=d['ingredientsText'],steps=d['steps'])
                records[digest(row)[:16]]=row
    return records


def export(records,name):
    for i in range(3):
        entries=[dict(token=t,**{k:v for k,v in r.items() if k not in ('case','id')})
                 for t,r in sorted(records.items()) if int(r['case'][1:])%3==i]
        write(OUT/f'{name}{i}.json',entries)
        print(name,i,len(entries))


if __name__=='__main__':
    export(pool(),'blind')


def labels(records,name):
    raw={}
    for i in range(3):
        part=read(DATA/f'{name}{i}.json')
        expected={t for t,x in records.items() if int(x['case'][1:])%3==i}
        if set(part)!=expected or any(v is not None and (type(v)!=int or v not in (0,1,2)) for v in part.values()):
            raise ValueError('review mismatch '+str(i))
        raw.update(part)
    human={(x['caseId'],x['recipeId']):int(x['choice']) for x in load('dev-review')['answers']}
    grades={}
    for t,row in records.items():
        k=row['case'],row['id']
        grades[k]=human.get(k,raw[t])
    return grades


def evaluate(rows,grades,mode,k):
    queries={cid for cid,_ in grades}
    stats=[]
    violations=0
    for r,s in rows:
        ids=s['ranks'][mode][:k]
        violations+=bool(set(ids)&set(r['violations']))
        if r['case'] not in queries:
            continue
        vals=[grades[r['case'],i] for i in ids]
        ideal=sorted((v for (c,_),v in grades.items() if c==r['case'] and v is not None),reverse=True)
        def dcg(v):
            return sum((2**x-1)/log2(i+2) for i,x in enumerate(v[:k]))
        n=vals.count(2)
        stats.append(dict(rep=r['repeat'],hit=int(n>0),top=int(vals[:1]==[2]),
                          unknown=int(None in vals and not n),precision=n/k if None not in vals else None,
                          recall=n/ideal.count(2) if 2 in ideal and None not in vals else None,
                          ndcg=dcg(vals)/dcg(ideal) if dcg(ideal) and None not in vals else None))
    times=sorted(s['times'][mode] for r,s in rows)
    result=dict(n=len(stats),violations=violations,p95=round(times[ceil(len(times)*.95)-1],3),
                repeat=[sum(x['hit'] for x in stats if x['rep']==i) for i in (1,2)],
                empty=sum(not s['ranks'][mode] for r,s in rows),
                **{a:sum(x[a] for x in stats) for a in ('hit','top','unknown')})
    for metric in ('precision','recall','ndcg'):
        vals=[x[metric] for x in stats if x[metric] is not None]
        result[metric]=[round(mean(vals),5) if vals else None,len(vals)]
    return result


def select(stats):
    base=stats['base']['repeat']
    allowed=[m for m in MODES if stats[m]['p95']<=100 and
             all(x>y for x,y in zip(stats[m]['repeat'],base,strict=True))]
    return max(allowed,key=lambda m:(stats[m]['hit'],stats[m]['top']),default='base')


def score(expanded=False):
    initial=pool()
    grades=labels(initial,'blind')
    rows=source()
    stats={m:evaluate(rows,grades,m,3) for m in MODES}
    chosen=select(stats)
    raw={t:v for i in range(3) for t,v in read(DATA/f'blind{i}.json').items()}
    ai={(r['case'],r['id']):raw[t] for t,r in initial.items()}
    exact=[(r,s) for r,s in rows if r['exact']]
    result=dict(stats=stats,selected=chosen,withinConstraints=stats[chosen]['violations']==0,
                exact={m:evaluate(exact,grades,m,3) for m in MODES},
                aiOnly={m:evaluate(rows,ai,m,3)['hit'] for m in MODES})
    extra={t:r for t,r in pool(10,chosen).items() if t not in initial}
    if expanded:
        grades.update(labels(extra,'extra'))
        result['cutoffs']={}
        for k in [1,3,5,10]:
            metrics=evaluate(rows,grades,chosen,k)
            del metrics['p95']  # The same captured list is sliced; no new timing per cutoff.
            metrics['documents']=sum(len(s['ranks'][chosen][:k]) for _,s in rows)
            result['cutoffs'][k]=metrics
    else:
        export(extra,'extra')
    print(result)
    write(OUT/('report.json' if expanded else 'selection.json'),result)
