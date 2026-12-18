"""Offline substitution only. Never sends labels or generates new choices."""
from collections import Counter
from copy import deepcopy
from .phase5e import retrieve, inputs, OUT, read, write
from .phase5e_shop import batches
from .phase5_score import grades


def diagnose():
    data,old=inputs()
    new=read(OUT/'retrieval.json')[:120]
    intents=batches('intent')[:120]
    records=read(OUT/'report.json')['rows']
    replay=deepcopy(new)
    for b,r in zip(old,intents,strict=True):
        r['raw']['semanticQuery']=b['intent']['semanticQuery']
    retrieve(data,replay,intents)
    labels=grades()
    counts=Counter()
    for b,n,d,x in zip(old,new,replay,records,strict=True):
        if not x['scored']:
            continue
        changed='changed' if n['ids']!=b['ids'] else 'stable'
        counts[changed]+=1
        counts[changed+'Old']+=x['priorOk']
        counts[changed+'New']+=x['ok']
        for name,row in [('old',b),('new',n),('substituted',d)]:
            values=[labels[row['case']].get(k) for k in row['ids']]
            counts[name+('Hit' if 2 in values else 'Unknown' if None in values else 'Miss')]+=1
    print(counts)
    write(OUT/'diagnosis.json',counts)


if __name__=='__main__':
    diagnose()
