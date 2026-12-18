"""Post-hoc diagnostic only. Recheck each distinct excerpt within a repeated step."""
import sys
from collections import Counter
from .phase5_quote import OUT, ARMS, uid, key, read, write, rows, probe, digest, display
from .phase5_final import review_record, source, labels, pool
from .phase2 import load, CATALOG
from .phase5_quote_score import DATA, purchase_violation, review


def variants(raw):
    spans = raw['evidence']
    # Limit the diagnostic to splitting a single cited step, never merging different steps.
    if (len(spans)<2 or len({x['stepNumber'] for x in spans})!=1
            or len({x['quote'] for x in spans})!=len(spans)):
        raise ValueError('not distinct quotes in one step')
    return {f'span{i}':dict(raw,evidence=[span]) for i,span in enumerate(spans)}


def export():
    data,inputs = rows()
    raw = {uid(c):c['raw'] for f in OUT.glob('pairs-???.json') for c in read(f)}
    records = {uid(x):x for x in read(OUT/'validated.json')}
    target = [r for r in inputs if r['mode']=='lex' and
              records[(*key(r),'quote')]['status']=='STEP_NUMBERS']
    active = [dict(r,quoted=True,personalized=True,answers=variants(raw[(*key(r),'quote')])) for r in target]
    if len(active)!=14:
        raise ValueError('unexpected affected set')
    _,checked = probe(data,active)
    sheets,mapping = {},{}
    for r,v in zip(active,checked,strict=True):
        if not v['eligible'] or any(not v.get(name) or v[name]['status']!='MATCH' or name+'Prompt' in v
                                    for name in r['answers']):
            raise ValueError('control failed')
        ids = [(*key(r),a) for a in ARMS]
        base,quote = [records[i] for i in ids]
        result = v['span0']
        if any(v[name]!=result or v[name+'Cards']!=v['span0Cards'] for name in r['answers']):
            raise ValueError('inconsistent replays')
        quote.update(status='MATCH',id=result['recipeId'],ingredients=result['ingredients'],cards=v['span0Cards'])
        entry = review_record(r,result)
        entry['cart'] = [p['rawName'] for p in r['products']]
        src = {k:v for k,v in entry.items() if k not in ('cited','answer')}
        choices = {'quote':dict(answer=result['answer'],shown=raw[ids[1]]['evidence'])}
        quote['token'] = digest([src,choices['quote']])[:20]
        if base['id']==quote['id']:
            previous = raw[ids[0]]
            choices['reason'] = dict(answer=previous['answer'],shown=display(
                dict(entry,cited=previous['stepNumbers']),previous,'reason'))
        order = sorted(choices,key=lambda a:digest([key(r),a,'supplement']))
        token = digest([key(r),choices])[:16]
        sheets[token] = dict(src,choices={l:choices[a] for l,a in zip('AB',order)})
        mapping[token] = {l:(*key(r),a) for l,a in zip('AB',order)}
    write(OUT/'supplement.json',dict(sorted(sheets.items())))
    write(OUT/'supplement-map.json',mapping)
    write(OUT/'supplement-rows.json',[records[tuple(i)] for m in mapping.values() for i in m.values()])
    print(len(sheets),sum(len(m) for m in mapping.values()))


def score():
    original = read(OUT/'report.json')
    records = {uid(x):x for x in read(OUT/'supplement-rows.json')}
    wins,agreed = review(records,read(OUT/'supplement.json'),read(OUT/'supplement-map.json'),
                         [read(DATA/f'extra{i}.json') for i in range(3)])
    recovered = [x for x in records.values() if x['arm']=='quote']
    grades = labels(pool(),'blind')
    prior = {key(r):r for r,_ in source()}
    catalog = read(CATALOG)
    names = {n:set(group) for group in catalog['names'] for n in group}
    blocked = {x['caseId']:set(x['forbiddenPurchaseProductIds']) for x in load('dev-labels')}
    for x in load('dev'):
        blocked[x['caseId']].update(p['productId'] for p in x['cart'])
    eligible = {cid for cid,_ in grades}
    for r in recovered:
        row = prior[key(r)]
        if r['id'] in row['violations'] or purchase_violation(r,blocked[r['case']]):
            raise ValueError('additional violation')
        terms = row['cart'] + row['input']['homeIngredients']
        owned = {alias for n in terms for alias in names.get(n, {n})}
        if any(catalog['product'][p['productId']]['normalizedIngredientName'] in owned
               for card in r['cards'] for p in card['products']):
            raise ValueError('duplicate')
        r['selected'] = r['case'] in eligible and grades.get((r['case'],r['id']))==2
        r['joint'] = r['selected'] and r['sufficient']
    prev = original['summary']['quote']
    counts = {k:prev[k]+sum(r[k] for r in recovered) for k in ('selected','joint','sufficient','grounded')}
    counts.update(returned=prev['returned']+len(recovered),
                  preference=Counter(original['summary']['preference'])+wins)
    print('supplement',wins,agreed,'combined',counts)
    write(OUT/'grouped.json',dict(counts=counts,additionalPicks=wins,additionalAgreement=agreed,
          rows=[{k:v for k,v in x.items() if k not in ('ingredients','cards')} for x in recovered]))


if __name__=='__main__':
    if sys.argv[1:]==['--score']:
        score()
    else:
        export()
