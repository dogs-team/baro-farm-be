"""Offline scoring. Preserve individual votes and count abstentions in selection."""
from collections import Counter
from statistics import median

from .phase2 import SET
from .phase5 import digest, read, write
from .phase5_brief import ARMS, OUT, key, uid
from .phase5_final import labels, load, pool, source
from .phase5_final_score import stats
from .phase5d_score import products

DATA = SET.parent / 'phase5-brief'
FIELDS = ('grounded', 'cited', 'useful')


def majority(tokens, ballots):
    if len(ballots) != 3 or any(set(ballot) != set(tokens) for ballot in ballots):
        raise ValueError('missing or extra votes')
    scores, agreement = {}, Counter()
    for token in tokens:
        votes = [ballot[token] for ballot in ballots]
        for vote in votes:
            if (not isinstance(vote, list) or len(vote) != 4 or
                    any(type(x) != int or x not in (0, 1) for x in vote[:3]) or
                    vote[1] > vote[0] or not isinstance(vote[3], str)):
                raise ValueError('invalid ballot ' + token)
        scores[token] = {}
        for i, field in enumerate(FIELDS):
            count = sum(v[i] for v in votes)
            scores[token][field] = count >= 2
            agreement[field] += count in (0, 3)
    return scores, agreement


def review_tokens(groups):
    tokens = []
    for group in groups:
        source_fields = {k:v for k,v in group.items() if k != 'answers'}
        for item in group['answers']:
            entry = dict(source_fields, answer=item['answer'], cited=item['cited'])
            if digest(entry)[:20] != item['token']:
                raise ValueError('review input changed')
            tokens.append(item['token'])
    if len(set(tokens)) != len(tokens):
        raise ValueError('duplicate review')
    return tokens


def outcomes(records, calls, scores):
    grades = labels(pool(), 'blind')
    evaluated = {cid for cid, _ in grades}
    forbidden = {key(r): r['violations'] for r, _ in source()}
    banned = {x['caseId']: set(x['forbiddenPurchaseProductIds']) for x in load('dev-labels')}
    rows = {a: {} for a in ARMS}
    if len(records) != 342 or len(calls) != 342 or set(calls) != set(map(uid, records)):
        raise ValueError('incomplete replay')
    for r in records:
        k, arm = key(r), r['arm']
        c = calls[uid(r)]
        if c.get('error') or c['model'] != 'gpt-6-luna' or not c.get('usage'):
            raise ValueError('unusable capture')
        match = r['status'] == 'MATCH'
        if match != bool(r['token']) or match != bool(r['id']):
            raise ValueError('inconsistent result')
        grade = grades.get((r['case'], r['id']))
        violation = r['id'] in forbidden[k]
        ok = grade == 2 and not violation
        votes = scores[r['token']] if match else dict.fromkeys(FIELDS, False)
        rows[arm][k] = dict(r, **votes, ok=ok, grade=grade, violation=violation,
            evaluated=r['case'] in evaluated, joint=ok and votes['cited'] and votes['useful'],
            banned=any(p['productId'] in banned[r['case']] for card in r['cards'] for p in card['products']),
            ms=c['ms'], usd=c['usd'], input=c['usage']['prompt_tokens'],
            output=c['usage']['completion_tokens'], chars=len(c['raw']['answer']))
    if any(len(group) != 114 or group.keys() != rows['D'].keys() for group in rows.values()):
        raise ValueError('unpaired observations')
    return rows


def summarize(group):
    rows = list(group.values())
    matches = [x for x in rows if x['status'] == 'MATCH']
    valid = [x for x in rows if x['evaluated']]
    if len(valid) != 112:
        raise ValueError('selection denominator changed')
    return dict(status=Counter(x['status'] for x in rows),
                answers=len(matches), selected=sum(x['ok'] for x in valid),
                unknown=sum(bool(x['id']) and x['grade'] is None for x in valid),
                joint=sum(x['joint'] for x in valid),
                selectedCited=sum(x['ok'] and x['cited'] for x in valid),
                medianChars=median(x['chars'] for x in matches),
                medianP95ms=stats([x['ms'] for x in rows]),
                over3s=sum(x['ms'] > 3000 for x in rows),
                usd=round(sum(x['usd'] for x in rows), 7),
                **{field: sum(x[field] for x in rows)
                   for field in (*FIELDS, 'input', 'output', 'violation', 'banned')})


def paired(rows, ref):
    pairs = [(x, rows['brief'][k]) for k, x in rows[ref].items()]
    same = [(x,y) for x,y in pairs if x['id'] and x['id'] == y['id']]
    valid = [(x,y) for x,y in pairs if x['evaluated']]
    result = dict(same=len(same), faster=sum(y['ms'] < x['ms'] for x,y in pairs),
                  cardChanges=sum(products(x['cards']) != products(y['cards']) for x,y in same),
                  ingredientChanges=sum(x['ingredients'] != y['ingredients'] for x,y in same))
    for field in (*FIELDS, 'ok', 'joint'):
        result[field] = Counter(f'{int(x[field])}{int(y[field])}'
                                for x,y in (same if field in FIELDS else valid))
    return result


def score():
    calls = {uid(c): c for f in sorted(OUT.glob('triples-???.json')) for c in read(f)}
    records = read(OUT/'validated.json')
    tokens = review_tokens(read(OUT/'blind.json'))
    if set(tokens) != {r['token'] for r in records if r['token']}:
        raise ValueError('review mismatch')
    ballots = [read(DATA/f'marks{i}.json') for i in range(3)]
    scores, agreement = majority(tokens, ballots)
    grouped = outcomes(records, calls, scores)
    summary = {a: summarize(grouped[a]) for a in ARMS}
    same = [k for k,x in grouped['D'].items() if x['id'] and
            all(grouped[a][k]['id'] == x['id'] for a in ARMS)]
    summary.update(unique=len(tokens), unanimous=agreement,
                   sameAcrossAll=len(same),
                   sameScores={a: {f: sum(grouped[a][k][f] for k in same) for f in FIELDS} for a in ARMS},
                   byReviewer={a: [sum(v[x['token']][2] for x in grouped[a].values() if x['token'])
                                   for v in ballots] for a in ARMS},
                   paired={a: paired(grouped, a) for a in ARMS[:-1]})
    compact = [{k:v for k,v in x.items() if k not in ('cards', 'ingredients')}
               for group in grouped.values() for x in group.values()]
    plan = read(OUT/'triples.json')
    write(OUT/'report.json', dict(inputHash=plan['inputHash'], planHash=digest(plan),
                                  summary=summary, rows=compact))
    print(summary)


if __name__ == '__main__':
    score()
