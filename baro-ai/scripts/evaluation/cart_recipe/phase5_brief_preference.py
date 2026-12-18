"""Secondary masked comparison on requests where all three choices coincide."""
from collections import Counter
from .phase5_brief import ARMS, OUT, digest, key, read, write
from .phase5_brief_score import DATA


def prepare():
    grouped = {}
    for x in read(OUT/'validated.json'):
        grouped.setdefault(key(x), {})[x['arm']] = x
    entries = {x['token']: (g,x) for g in read(OUT/'blind.json') for x in g['answers']}
    mapping, sheets = {}, {}
    for k, trio in grouped.items():
        if not trio['D']['id'] or len({trio[a]['id'] for a in ARMS}) != 1:
            continue
        order = sorted(ARMS, key=lambda a: digest([k,a,'order']))
        token = digest([k, [trio[a]['token'] for a in order]])[:16]
        mapping[token] = dict(zip('ABC', order))
        source = entries[trio['D']['token']][0]
        sheets[token] = {field:source[field] for field in ('request','cart','title','ingredients','steps')}
        sheets[token]['choices'] = {letter:entries[trio[a]['token']][1]['answer']
                                    for letter,a in mapping[token].items()}
    if len(mapping) != 93:
        raise ValueError('different common set')
    write(OUT/'compare.json',dict(sorted(sheets.items())))
    return mapping


def score(mapping):
    ballots = [read(DATA/f'pick{i}.json') for i in range(3)]
    if any(b.keys() != mapping.keys() for b in ballots):
        raise ValueError('incomplete comparison')
    winners = Counter()
    support = Counter()
    for token, order in mapping.items():
        votes = Counter()
        for b in ballots:
            pick, comment = b[token]
            if pick not in ('A','B','C','T') or not comment:
                raise ValueError('invalid preference')
            votes[order.get(pick,'tie')] += 1
        best, count = votes.most_common(1)[0]
        winners[best if count >= 2 else 'split'] += 1
        support.update(votes)
    print('majority',winners,'votes',support)
    write(OUT/'preference.json',dict(mapping=mapping,majority=winners,votes=support))


if __name__ == '__main__':
    import sys
    comparison = prepare()
    if sys.argv[1:] == ['--score']:
        score(comparison)
