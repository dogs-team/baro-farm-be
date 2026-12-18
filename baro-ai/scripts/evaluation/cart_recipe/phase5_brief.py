"""Three-way comparison on locked development inputs. No network without --paid."""
import sys
from itertools import permutations
from . import phase5_reason as previous
from .phase5 import RUNS, digest, probe, read, write
from .phase5_final import key, rows
from .phase5d import capture

OUT = RUNS / 'phase5-brief'
ARMS = ('D', 'reason', 'brief')


def uid(row):
    return (*key(row), row['arm'])


def prepare():
    data, inputs = rows()
    old = read(previous.OUT/'pairs.json')
    if old['inputHash'] != digest(inputs) or old['model'] != 'gpt-6-luna':
        raise ValueError('changed inputs')
    orders = list(permutations(ARMS))
    active = [x for x in inputs if x['mode'] == 'lex']
    items = [dict(x, arm=a, personalized=a == 'reason', brief=a == 'brief')
             for i, x in enumerate(active) for a in orders[i % len(orders)]]
    if len(items) != 342 or len(set(map(uid, items))) != 342:
        raise ValueError('unexpected sample')
    _, prompts = probe(data, items)
    return data, items, make_plan(old, items, prompts)


def make_plan(old, items, prompts):
    refs = {uid(j): j['prompt'] for j in old['jobs']}
    schema = old['schemas']['D']
    jobs = []
    for row, p in zip(items, prompts, strict=True):
        text = p['prompt']
        if p.get('schema') != schema:
            raise ValueError('schema drift')
        if row['arm'] == 'brief':
            original = refs[(*key(row), 'D')]
            if ('한 문장만' not in text or '\n상품 [' not in original or
                    text.partition('\n상품 [')[2] != original.partition('\n상품 [')[2]):
                raise ValueError('brief input drift')
        elif refs[uid(row)] != text:
            raise ValueError('previous prompt drift')
        jobs.append(dict(case=row['case'], repeat=row['repeat'], arm=row['arm'], prompt=text))
    return dict(model=old['model'], schemas={a: schema for a in ARMS}, inputHash=old['inputHash'], jobs=jobs)


def export(data, items, calls):
    if [uid(x) for x in calls] != [uid(x) for x in items]:
        raise ValueError('response order')
    validated, review = previous.validate(data, items, calls)
    write(OUT/'validated.json', validated)
    groups = {}
    for token, record in sorted(review.items()):
        source = {k: v for k,v in record.items() if k not in ('answer','cited')}
        group = groups.setdefault(digest(source), dict(**source, answers=[]))
        group['answers'].append(dict(token=token, answer=record['answer'], cited=record['cited']))
    write(OUT/'blind.json', list(groups.values()))
    print('reviews', len(review), 'sources', len(groups))


if __name__ == '__main__':
    data, items, plan = prepare()
    calls = capture('triples', plan, sys.argv[1:] == ['--paid'], folder=OUT, limit=342, width=3, budget=.15)
    if calls:
        print(len(calls), round(sum(x['usd'] for x in calls), 7))
        export(data, items, calls)
