"""Score the two final Phase 5 arms, always counting abstentions in joint success."""
from collections import Counter
from .phase2 import SET, load
from .phase5 import CATALOG, digest, read, write
from .phase5_final import labels, pool, source, key
from .phase5_final_score import stats
from .phase5d_score import products
from .phase5_quote import OUT, ARMS, uid

DATA = SET.parent/'phase5-quote'


def check_vote(vote, letters):
    if set(vote) != set(letters) | {'pick', 'note'} or not isinstance(vote['note'], str):
        raise ValueError('missing fields')
    if vote['pick'] not in (('A','B','T') if len(letters)==2 else ('-',)):
        raise ValueError('invalid preference')
    for letter in letters:
        result = vote[letter]
        if (not isinstance(result,list) or len(result)!=2 or result[1] > result[0]
                or any(type(x) != int or x not in (0,1) for x in result)):
            raise ValueError('invalid grounding')


def review(records, sheets, mapping, ballots):
    if len(ballots)!=3 or set(sheets)!=set(mapping) or any(set(b)!=set(mapping) for b in ballots):
        raise ValueError('incomplete reviews')
    agreed = Counter()
    wins = Counter()
    seen = set()
    for token, group in sheets.items():
        letters = mapping[token]
        if set(group['choices']) != set(letters):
            raise ValueError('missing choice')
        votes = [b[token] for b in ballots]
        for vote in votes:
            check_vote(vote, letters)
        original = {k:v for k,v in group.items() if k!='choices'}
        for letter, ident in letters.items():
            item = records[tuple(ident)]
            if uid(item) in seen or digest([original,group['choices'][letter]])[:20]!=item['token']:
                raise ValueError('review material drift')
            seen.add(uid(item))
            for i, name in enumerate(('grounded','sufficient')):
                total = sum(v[letter][i] for v in votes)
                item[name] = total >= 2
                agreed[name] += total in (0,3)
        if len(letters)==2:
            ids = [records[tuple(x)] for x in letters.values()]
            if ids[0]['id']!=ids[1]['id'] or key(ids[0])!=key(ids[1]):
                raise ValueError('not paired')
            top,count = Counter(v['pick'] for v in votes).most_common(1)[0]
            agreed['preference'] += count == 3
            winner = 'split' if count < 2 else ('tie' if top=='T' else letters[top][-1])
            wins[winner] += 1
            for item in ids:
                item['preference'] = winner
    if seen!={k for k,v in records.items() if v['status']=='MATCH'}:
        raise ValueError('unreviewed output')
    return wins,agreed


def purchase_violation(row, banned):
    owned = {i['sourceText'] for i in row['ingredients'] if i['state']=='IN_CART'}
    return any(c['ingredientName'] in owned or any(p['productId'] in banned for p in c['products'])
               for c in row['cards'])


def summarize(rows):
    matches = [r for r in rows if r['status']=='MATCH']
    valid = [r for r in rows if r['evaluated']]
    if len(rows)!=114 or len(valid)!=112:
        raise ValueError('denominator drift')
    return dict(status=Counter(r['status'] for r in rows), returned=len(matches),
                selected=sum(r['ok'] for r in valid),
                joint=sum(r['joint'] for r in valid),
                grounded=sum(r['grounded'] for r in matches),
                sufficient=sum(r['sufficient'] for r in matches),
                citations=sum(r['spanCount'] for r in matches),
                meets95=bool(matches) and sum(r['grounded'] for r in matches)*100>=95*len(matches),
                latency=stats([r['ms'] for r in rows]),
                slow=sum(r['ms']>3000 for r in rows),
                usd=round(sum(r['usd'] for r in rows),7),
                **{k:sum(r[k] for r in rows) for k in ('banned','duplicate','violation','input','output')})


def score():
    calls = [c for f in sorted(OUT.glob('pairs-???.json')) for c in read(f)]
    rows = read(OUT/'validated.json')
    plan = read(OUT/'pairs.json')
    records = {uid(r):r for r in rows}
    if (len(records)!=228 or len(rows)!=228 or list(records)!=list(map(uid,calls))
            or list(records)!=list(map(uid,plan['jobs']))):
        raise ValueError('capture order')
    wins,agreed = review(records, read(OUT/'blind.json'), read(OUT/'mapping.json'),
                          [read(DATA/f'marks{i}.json') for i in range(3)])
    grades = labels(pool(),'blind')
    evaluated = {cid for cid,_ in grades}
    retrieval = {key(r):r for r,_ in source()}
    data = read(CATALOG)
    names = {n:set(group) for group in data['names'] for n in group}
    owned = {}
    for k,r in retrieval.items():
        terms = r['cart'] + r['input']['homeIngredients']
        owned[k] = {alias for n in terms for alias in names.get(n, {n})}
    banned = {x['caseId']:set(x['forbiddenPurchaseProductIds']) for x in load('dev-labels')}
    for x in load('dev'):
        banned[x['caseId']].update(p['productId'] for p in x['cart'])
    for r,c in zip(rows,calls,strict=True):
        if c.get('error') or c['model']!=plan['model']:
            raise ValueError('call drift')
        r.update(ms=c['ms'],usd=c['usd'],input=c['usage']['prompt_tokens'],output=c['usage']['completion_tokens'],
                 evaluated=r['case'] in evaluated, grade=grades.get((r['case'],r['id'])),
                 violation=r['id'] in retrieval[key(r)]['violations'],
                 duplicate=any(data['product'][p['productId']]['normalizedIngredientName'] in owned[key(r)]
                               for card in r['cards'] for p in card['products']),
                 banned=purchase_violation(r,banned[r['case']]))
        r['ok'] = r['grade']==2 and not r['violation']
        r['joint'] = r['ok'] and r.get('sufficient',False)
    pairs = [(r,records[(*key(r),'quote')]) for r in rows if r['arm']=='reason']
    same = [(a,b) for a,b in pairs if a['id'] and a['id']==b['id']]
    if len(same)!=sum(wins.values()):
        raise ValueError('preference sample')
    summary = {a:summarize([r for r in rows if r['arm']==a]) for a in ARMS}
    summary.update(preference=wins, unanimous=agreed, same=len(same),
                   cardChanges=sum(products(x['cards'])!=products(y['cards']) for x,y in same),
                   ingredientChanges=sum(x['ingredients']!=y['ingredients'] for x,y in same))
    for field in ('grounded','sufficient','joint'):
        subset = [(a,b) for a,b in pairs if a['evaluated']] if field=='joint' else same
        summary[field] = Counter(f"{int(a[field])}{int(b[field])}" for a,b in subset)
    compact = [{k:v for k,v in r.items() if k not in ('ingredients','cards')} for r in rows]
    write(OUT/'report.json',dict(inputHash=plan['inputHash'],planHash=digest(plan),summary=summary,rows=compact))
    print(summary)


if __name__ == '__main__':
    score()
