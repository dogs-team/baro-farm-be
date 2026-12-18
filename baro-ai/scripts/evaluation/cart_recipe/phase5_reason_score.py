"""Score saved answers and anonymous reviews, keeping matched requests paired."""
from collections import Counter
from .phase5_final import key, labels, load, pool, read, source, write
from .phase5_final_score import stats
from .phase5_reason import ARMS, OUT
from .phase5d_score import products
from .phase2 import SET

DATA = SET.parent / "phase5-reason"

CRITERIA = ('grounded', 'cited', 'fit', 'helpful')


def reviews():
    marks = {}
    for i in range(3):
        batch = read(OUT/f'blind{i}.json')
        votes = read(DATA/f'marks{i}.json')
        if set(batch) != set(votes) or set(marks).intersection(batch):
            raise ValueError('incomplete or repeated reviews')
        for token, vote in votes.items():
            if (len(vote) != 5 or any(x not in (0, 1) for x in vote[:4]) or
                    vote[1] > vote[0] or not isinstance(vote[4], str)):
                raise ValueError(token)
        marks.update(votes)
    return marks


def agreement(marks):
    votes = {}
    for i in range(3):
        extra = read(DATA/f'crossmarks{i}.json')
        if set(extra) != set(read(OUT/f'cross{i}.json')):
            raise ValueError('cross-review drift')
        for k, value in extra.items():
            votes.setdefault(k, [marks[k]]).append(value)
    if len(votes) != 30 or any(len(group) != 3 for group in votes.values()):
        raise ValueError('incomplete agreement sample')
    return {name: sum(len({v[i] for v in group}) == 1 for group in votes.values())
            for i, name in enumerate(CRITERIA)}


def score(marks=None):
    grades = labels(pool(), 'blind')
    eligible = {cid for cid, _ in grades}
    es = {key(r): r for r, _ in source()}
    ban = {r['caseId']: set(r['forbiddenPurchaseProductIds']) for r in load('dev-labels')}
    calls = {(key(c), c['arm']): c for f in OUT.glob('pairs-???.json') for c in read(f)}
    records = read(OUT/'validated.json')
    if len(records) != len(calls) or len(calls) != 228:
        raise ValueError('incomplete calls')
    by_arm, metrics = {}, {}
    for arm in ARMS:
        rows = [x for x in records if x['arm'] == arm]
        by_arm[arm] = {key(x): x for x in rows}
        if len(by_arm[arm]) != 114:
            raise ValueError('missing pair')
        for x in rows:
            call = calls[key(x), arm]
            x['ms'], x['usd'] = call['ms'], call['usd']
            x['input'] = call['usage']['prompt_tokens']
            x['output'] = call['usage']['completion_tokens']
            x['violation'] = x['id'] in es[key(x)]['violations']
            x['forbidden'] = any(p['productId'] in ban[x['case']] for c in x['cards'] for p in c['products'])
            x['grade'] = grades.get((x['case'], x['id']))
            x['ok'] = x['grade'] == 2 and not x['violation']
            if marks is not None:
                values = marks[x['token']][:4] if x['token'] else [0]*4
                x.update(zip(CRITERIA, values, strict=True))
                x['joint'] = x['ok'] and all(values)
        valid = [x for x in rows if x['case'] in eligible]
        if len(valid) != 112:
            raise ValueError('unexpected denominator')
        metrics[arm] = dict(status=Counter(x['status'] for x in rows), ok=sum(x['ok'] for x in valid),
            within=sum(x['ok'] and x['ms'] <= 3000 for x in valid),
            slow=sum(x['ms'] > 3000 for x in rows), ms=stats([x['ms'] for x in rows]),
            usd=round(sum(x['usd'] for x in rows), 7), cards=sum(len(x['cards']) for x in rows),
            violations=sum(x['violation'] for x in rows), forbidden=sum(x['forbidden'] for x in rows),
            unknown=sum(bool(x['id']) and x['grade'] is None for x in valid))
        if marks is not None:
            metrics[arm].update({k: sum(x[k] for x in rows) for k in CRITERIA})
            metrics[arm]['okAndCited'] = sum(x['ok'] and x['cited'] for x in valid)
            metrics[arm]['joint'] = sum(x['joint'] for x in valid)
    pairs = [(a, by_arm['reason'][k]) for k, a in by_arm['D'].items()]
    same = [(a, b) for a, b in pairs if a['id'] and a['id'] == b['id']]
    metrics.update(same=len(same), changedCards=sum(products(a['cards']) != products(b['cards']) for a,b in same),
                   changedIngredients=sum(a['ingredients'] != b['ingredients'] for a,b in same))
    for k in (('ok', 'joint', *CRITERIA) if marks is not None else ('ok',)):
        subset = same if k in CRITERIA else [(a,b) for a,b in pairs if a['case'] in eligible]
        metrics[k] = Counter(f"{int(a[k])}{int(b[k])}" for a,b in subset)
    if marks is not None:
        metrics['unanimousOf30'] = agreement(marks)
    print(metrics)
    if marks is not None:
        write(OUT/'score.json', dict(summary=metrics, rows=records))
        compact = [{k: v for k, v in x.items() if k not in ('ingredients', 'cards')} |
                   dict(cardCount=len(x['cards']), evaluated=x['case'] in eligible) for x in records]
        write(OUT/'results.json', dict(inputHash=read(OUT/'pairs.json')['inputHash'],
                                       summary=metrics, rows=compact))
    return metrics


if __name__ == '__main__':
    score(reviews())
