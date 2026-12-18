"""Offline scoring for the frozen final split. Reviewers see only displayed sources and requests."""
from collections import Counter, defaultdict
from math import ceil
from statistics import median
import sys

from .phase6 import OUT, DATA, ARMS, CATALOG, SET, load, read, write, digest, paired, groups, catalog_lock
from .phase2_score import groups as conditions


def captured():
    rows=read(OUT/'rows.json')
    frozen=read(OUT/'freeze.json')
    data=read(CATALOG)
    if (frozen['lock']!=read(SET/'lock.json') or frozen['lock']['catalog']!=catalog_lock(data)
            or read(OUT/'complete.json')!=dict(rows=digest(rows),freeze=digest(frozen))):
        raise ValueError('capture drift')
    cases={c['caseId']:c for c in load('final')}
    for r in rows:
        if cases[r['case']]['body']['query']!=r['query']:
            raise ValueError('query drift')
    paired([dict(r,present=True) for r in rows],cases,'present')
    return data,rows,cases


def blind(rows, data):
    docs=defaultdict(list)
    for i,r in enumerate(rows):
        for rid in r['ids']:
            docs[r['case'],rid].append(i)
    sheets={}
    mapping={}
    for n,((cid,rid),idx) in enumerate(sorted(docs.items(),key=lambda pair:digest(pair[0]))):
        doc=data['recipe'][rid]
        r=rows[idx[0]]
        group=dict(query=r['query'],cart=[p['rawName'] for p in r['products']],
                   title=doc['title'],ingredients=doc['ingredientsText'],steps=doc['steps'],answers=[],pairs=[])
        shown=sorted([i for i in idx if rows[i]['status']=='MATCH' and rows[i]['choice']['recipeId']==rid],
                     key=lambda i:digest([cid,rid,i]))
        for i in shown:
            item=rows[i]['choice']
            group['answers'].append([item['answer'],item['stepNumbers']])
        for rep in (1,2):
            pair=[j for j,i in enumerate(shown) if rows[i]['repeat']==rep]
            if len(pair)==2:
                group['pairs'].append(pair)
        key=str(n+1)
        sheets[key]=group
        mapping[key]=(cid,rid,shown)
    if sum(len(x[2]) for x in mapping.values())!=sum(r['status']=='MATCH' for r in rows):
        raise ValueError('unmapped response')
    return sheets,mapping


def reviews(rows,sheets,mapping,ballots):
    if len(ballots)!=3 or any(set(b)!=set(sheets) for b in ballots):
        raise ValueError('incomplete reviews')
    stats=Counter()
    grades={}
    for k,(cid,rid,shown) in mapping.items():
        votes=[b[k] for b in ballots]
        for v in votes:
            if (len(v)!=3 or v[0] not in (0,1,2) or len(v[1])!=len(shown)
                or any(x not in '012' for x in v[1]) or len(v[2])!=len(sheets[k]['pairs'])
                or any(x not in 'ABT' for x in v[2])):
                raise ValueError('invalid ballot '+k)
        grades[cid,rid]=median(v[0] for v in votes)
        stats['gradeAgreement']+=len({v[0] for v in votes})==1
        for pos,i in enumerate(shown):
            marks=[int(v[1][pos]) for v in votes]
            rows[i].update(grounded=median(marks)>0,sufficient=median(marks)==2)
            stats['wholeAgreement']+=len({m>0 for m in marks})==1
            stats['citedAgreement']+=len({m==2 for m in marks})==1
        for pos,pair in enumerate(sheets[k]['pairs']):
            choice,count=Counter(v[2][pos] for v in votes).most_common(1)[0]
            stats['preferenceAgreement']+=count==3
            stats['split' if count==1 else 'tie' if choice=='T'
                  else rows[shown[pair['AB'.index(choice)]]]['arm']]+=1
    return grades,stats


def evaluate(data,rows,cases,grades):
    aliases={t:g[0] for g in data['names'] for t in g}
    labels={x['caseId']:x for x in load('final-labels')}
    def violates(rid,terms):
        doc=data['recipe'][rid]
        req,exc=terms
        keys=groups(doc['ingredientKeys'],aliases)
        return not req<=keys or bool(exc & (keys|groups(doc['stepIngredientKeys'],aliases)))
    for r in rows:
        cid=r['case']
        label=labels[cid]
        if label['inputHash']!=digest(cases[cid]):
            raise ValueError('stale label')
        expected=conditions(label,label,aliases)
        actual=conditions(r['intent'],label,aliases) if r['intent'] else (set(),set())
        rid=r.get('choice',{}).get('recipeId') if r['status']=='MATCH' else None
        if rid and (rid not in r['ids'] or not r['choice']['stepNumbers'] or any(
                not 1<=n<=len(data['recipe'][rid]['steps']) for n in r['choice']['stepNumbers'])):
            raise ValueError('bad citation')
        good=[k for k in r['ids'] if grades[cid,k]==2 and not violates(k,expected)]
        owned=groups([p['term'] for p in r['products']]+(r['intent'] or {}).get('homeIngredients',[]),aliases)
        products=[p['productId'] for card in r.get('cards',[]) for p in card['products']]
        banned=set(label.get('forbiddenPurchaseProductIds',[]))|{p['productId'] for p in r['products']}
        duplicates=groups([data['product'][p]['normalizedIngredientName'] for p in products],aliases)&owned
        r.update(exact=bool(r['intent']) and actual==expected,missRequired=len(expected[0]-actual[0]),
                 missExcluded=len(expected[1]-actual[1]),required=len(expected[0]),excluded=len(expected[1]),
                 opposite=len(expected[0]&actual[1])+len(expected[1]&actual[0]),
                 extra=sum(len(a-b) for a,b in zip(actual,expected)),hit=bool(good),ok=rid in good,
                 top=bool(good and good[0]==r['ids'][0]),joint=rid in good and r.get('sufficient',False),
                 violation=bool(rid and violates(rid,expected)),accepted=any(violates(k,actual) for k in r['ids']),
                 candidateViolation=any(violates(k,expected) for k in r['ids']),
                 duplicate=bool(duplicates),repeatedProduct=len(products)!=len(set(products)),
                 banned=bool(banned.intersection(products)),withCards=bool(products),
                 time=sum(c['ms'] for c in r['calls'])+r.get('searchMs',0)+r.get('checkMs',0),
                 late=any(c['ms']>3000 for c in r['calls']),title=data['recipe'][rid]['title'] if rid else '')
    return {k:paired(rows,cases,k) for k in ('exact','hit','top','ok','joint')}


def summarize(rows):
    def latency(values):
        return [round(median(values),2),round(sorted(values)[ceil(.95*len(values))-1],2)] if values else []
    calls=[c for r in rows for c in r['calls']]
    stats={k:sum(r.get(k,0) for r in rows) for k in (
        'exact','missRequired','missExcluded','required','excluded','opposite','extra','hit','top','ok',
        'joint','grounded','sufficient','violation','accepted','candidateViolation','duplicate','repeatedProduct',
        'banned','withCards','late')}
    return dict(stats,status=Counter(r['status'] for r in rows),calls=len(calls),
                usd=round(sum(c['usd'] or 0 for c in calls),7),unknown=sum(c['usd'] is None for c in calls),
                time=latency([r['time'] for r in rows]),search=latency([r['searchMs'] for r in rows if 'searchMs' in r]),
                input=sum(c.get('usage',{}).get('prompt_tokens',0) for c in calls),
                output=sum(c.get('usage',{}).get('completion_tokens',0) for c in calls),
                stages={stage:latency([r['calls'][i]['ms'] for r in rows if i<len(r['calls'])])
                        for i,stage in enumerate(('interpret','choose','purchase'))})


def main(score):
    data,rows,cases=captured()
    sheets,mapping=blind(rows,data)
    if not score:
        write(OUT/'blind.json',sheets)
        DATA.mkdir(exist_ok=True)
        print(len(sheets),sum(len(s['answers']) for s in sheets.values()),sum(len(s['pairs']) for s in sheets.values()))
        return
    if sheets!=read(OUT/'blind.json'):
        raise ValueError('review drift')
    ballots=[read(DATA/f'marks{i}.json') for i in range(3)]
    grades,stats=reviews(rows,sheets,mapping,ballots)
    changes=evaluate(data,rows,cases,grades)
    summary={a:summarize([r for r in rows if r['arm']==a]) for a in ARMS}
    report=dict(summary=summary,paired=changes,review=stats,capture=read(OUT/'complete.json'),
                blind=digest(sheets),votes=digest(ballots),rows=rows)
    from .phase6_result import publish
    publish(report, data, mapping, grades)
    write(OUT/'report.json',report)
    print(summary,changes,stats)


if __name__=='__main__':
    main(sys.argv[1:]==['--score'])
