"""Paired development-only comparison. Capture once, replay and blind locally."""
import sys
from . import phase5_final as baseline
from .phase5 import RUNS, digest, probe, read, write
from .phase5d import capture

OUT = RUNS / 'phase5-reason'
ARMS = ('D', 'reason')


def paired():
    data, rows = baseline.rows()
    active = [r for r in rows if r['mode'] == 'lex']
    if len(active) != 114 or len({baseline.key(r) for r in active}) != 114:
        raise ValueError('unexpected development set')
    pairs = [dict(row, personalized=arm == 'reason', arm=arm)
             for i, row in enumerate(active) for arm in (ARMS if i % 2 == 0 else ARMS[::-1])]
    return data, pairs, digest(rows)


def plan(data, rows, fingerprint):
    old = read(baseline.OUT / 'choices.json')
    if fingerprint != old['inputHash']:
        raise ValueError('input drift')
    _, prompts = probe(data, rows)
    schema = old['schemas']['D']
    jobs = []
    for i, (row, p) in enumerate(zip(rows, prompts, strict=True)):
        ref = old['jobs'][i // 2]
        if baseline.key(row) != baseline.key(ref) or p.get('schema') != schema:
            raise ValueError('schema or order drift')
        prompt = p['prompt']
        if row['arm'] == 'D' and prompt != ref['prompt']:
            raise ValueError('baseline prompt drift')
        if row['arm'] == 'reason' and ('추천하는 이유' not in prompt or
                prompt.split('\n상품 [', 1)[1] != ref['prompt'].split('\n상품 [', 1)[1]):
            raise ValueError('comparison payload drift')
        jobs.append(dict(case=row['case'], repeat=row['repeat'], arm=row['arm'], prompt=prompt))
    return dict(model=old['model'], schemas={arm: schema for arm in ARMS}, inputHash=fingerprint, jobs=jobs)


def validate(data, rows, calls):
    for row, call in zip(rows, calls, strict=True):
        row['answers'] = {row['arm']: call['raw']}
    _, results = probe(data, rows)
    review, validated = {}, []
    for r, v in zip(rows, results, strict=True):
        arm = r['arm']
        if not v['eligible'] or arm + 'Prompt' in v:
            raise ValueError('invalid retrieval or extra purchase call')
        item = v.get(arm) or {}
        token = None
        if item.get('status') == 'MATCH':
            entry = baseline.review_record(r, item)
            entry['cart'] = [p['rawName'] for p in r['products']]
            token = digest(entry)[:20]
            review[token] = entry
        validated.append(dict(case=r['case'], repeat=r['repeat'], arm=arm, token=token,
                              id=item.get('recipeId'), status=item.get('status', v.get(arm+'Reason', 'rejected')),
                              ingredients=item.get('ingredients', []), cards=v.get(arm+'Cards', [])))
    return validated, review


def replay(data, rows, calls):
    validated, review = validate(data, rows, calls)
    write(OUT/'validated.json', validated)
    for i in range(3):
        write(OUT/f'blind{i}.json', dict(sorted(review.items())[i::3]))
    for i in range(3):
        cross = {k: review[k] for j in range(3) if j != i for k in sorted(review)[j::3][:10]}
        write(OUT/f'cross{i}.json', dict(sorted(cross.items())))
    print('unique reviews', len(review))


if __name__ == '__main__':
    data, rows, fingerprint = paired()
    p = plan(data, rows, fingerprint)
    calls = capture('pairs', p, sys.argv[1:] == ['--paid'], folder=OUT, limit=228, width=4, budget=.15)
    if calls:
        print('calls', len(calls), 'estimated USD', round(sum(c['usd'] for c in calls), 7))
        replay(data, rows, calls)
