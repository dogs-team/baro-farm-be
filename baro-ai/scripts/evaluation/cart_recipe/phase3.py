"""Read-only development replay of RecipeRepository.searchPublic before the top-three limit."""
from collections import Counter
from fractions import Fraction
from statistics import mean

from .phase3_view import render
from .phase2 import CATALOG, RUNS, SET, catalog_lock, digest, load, read, write

POLICIES = ('id', 'coverage', 'missing')


def groups(terms, aliases):
    return {aliases.get(t, t) for t in terms if t}


def candidates(docs, cart, intent, aliases):
    excluded = groups(intent.get('excludedIngredients', []), aliases)
    required = groups(intent.get('requiredIngredients', []), aliases)
    basket = groups(cart, aliases) - excluded
    owned = basket | groups(intent.get('homeIngredients', []), aliases)
    if not basket or required & excluded:
        return []
    pool = []
    for doc in docs:
        keys = groups(doc['ingredientKeys'], aliases)
        used = keys & basket
        if not used or not required <= keys or keys & excluded:
            continue
        if excluded & groups(doc['stepIngredientKeys'], aliases):
            continue
        pool.append(dict(id=doc['recipeId'], title=doc['title'], score=len(used),
                         used=sorted(used), cartSize=len(basket), total=len(keys),
                         owned=len(keys & owned), missing=sorted(keys - owned)))
    return pool


def rank(pool, policy):
    def key(r):
        tie = {'id': 0, 'coverage': -Fraction(r['owned'], r['total']),
               'missing': len(r['missing'])}[policy]
        return -r['score'], tie, r['id']
    return sorted(pool, key=key)


def hit(rows, grades):
    values = [grades.get(r['id']) for r in rows]
    if 2 in values:
        return True
    return None if None in values else False


def compare(rows):
    blocked = [r for r in rows if r['acceptedA'] and not r['acceptedC']]
    return dict(caught=sum(not r['exact'] for r in blocked), overblocked=sum(r['exact'] for r in blocked))


def replay(case, cart, intent, docs, aliases, repeat):
    pool = candidates(docs, cart, intent, aliases)
    exact = candidates(docs, cart, intent, {})
    ids = {r['id'] for r in pool}
    literal = {r['id'] for r in exact}
    ordered = {p: rank(pool, p) for p in POLICIES}
    baseline = ordered['id']
    return dict(case=case, repeat=repeat, cart=cart, input=intent, count=len(pool),
                exactCount=len(exact), added=sorted(ids-literal), removed=sorted(literal-ids),
                andCount=sum(r['score'] == r['cartSize'] for r in pool),
                ties=[k for k in (1, 3) if len(pool) > k and baseline[k-1]['score'] == baseline[k]['score']],
                top={k: v[:3] for k, v in ordered.items()}, pool=baseline)


def metrics(rows, labels, human):
    result = {}
    for p in POLICIES:
        for k in (1, 3):
            tops = [(r, r['top'][p][:k]) for r in rows]
            nonempty = [top for _, top in tops if top]
            def average(fn):
                return round(mean(mean(fn(x) for x in t) for t in nonempty), 4)
            def counts(grades):
                decisions = [hit(t, grades[r['case']]) for r, t in tops if r['case'] in grades]
                return dict(hit=decisions.count(True), miss=decisions.count(False),
                            unknown=decisions.count(None))
            result[p+str(k)] = dict(
                changed=sum(t != r['top']['id'][:k] for r, t in tops),
                setChanged=sum({x['id'] for x in t} != {x['id'] for x in r['top']['id'][:k]} for r,t in tops),
                violations=sum(any(x['id'] in r['violations'] for x in t) for r, t in tops),
                utilization=average(lambda x: x['score']/x['cartSize']),
                coverage=average(lambda x: x['owned']/x['total']),
                missing=average(lambda x: len(x['missing'])), provisional=counts(labels), human=counts(human))
    return result


# Reviewed here from source text, not derived from the alias table. Diagnostic only.
PAIRS = [
    ('D07', 1, '우리 쇠고기 육우로 만든 육포감자볶음', '육우육포', False),
    ('D07', 1, '김치 두부 라이스버거', '쇠고기', True),
    ('D08', 2, '송이버섯죽', '앙파', True),
    ('D08', 2, '감자어묵볶음', '양파', True),
    ('D09', 0, '달걀밥', '달걀', True),
    ('D09', 0, '깔끔한 뼈 없는 카레 깐풍기', '계란', True),
    ('D10', 0, '감귤케이크', '옥수수전분', False),
    ('D10', 0, '옥수수콕-감자떡', '옥수수콘', False),
    ('D10', 0, '우리옥수수와 우리쌀로 만든 옥수수 미니피자', '옥수수', True),
    ('D11', 0, '장어강정', '감자전분', False),
    ('D11', 0, '감자어묵조림', '감자', True),
]


def matching(data, cases, aliases):
    evidence = []
    for cid, index, title, key, expected in PAIRS:
        product = data['product'][cases[cid]['cart'][index]['productId']]
        term = product['normalizedIngredientName']
        doc, = [d for d in data['recipe'].values() if d['title'] == title and key in d['ingredientKeys']]
        evidence.append(dict(case=cid, product=product['productName'], term=term, key=key, title=title,
                             id=doc['recipeId'], source=doc['ingredientsText'], expected=expected,
                             literal=term == key, dictionary=groups([term], aliases) == groups([key], aliases)))
    result = {}
    for method in ('literal', 'dictionary'):
        tp = sum(x[method] and x['expected'] for x in evidence)
        fp = sum(x[method] and not x['expected'] for x in evidence)
        fn = sum(not x[method] and x['expected'] for x in evidence)
        result[method] = dict(tp=tp, fp=fp, fn=fn, precision=tp/(tp+fp), recall=tp/(tp+fn),
                              f1=2*tp/(2*tp+fp+fn))
    return dict(results=result, pairs=evidence)


def run():
    data = read(CATALOG)
    catalog = catalog_lock(data)
    if catalog != read(SET/'lock.json')['catalog']:
        raise ValueError('catalog drift')
    docs = data['recipe'].values()
    cases = {c['caseId']: c for c in load('dev')}
    aliases = {t: group[0] for group in data['names'] for t in group}
    carts = {cid: [data['product'][item['productId']]['normalizedIngredientName'] for item in c['cart']]
             for cid, c in cases.items()}
    if any(not all(cart) for cart in carts.values()):
        raise ValueError('unidentified ingredient in development cart')
    # Cross-check replay against captured search results using the original accepted conditions.
    folder = RUNS/'v3base01'
    if read(folder/'config.json')['catalog'] != catalog:
        raise ValueError('reference search catalog drift')
    checked = 0
    for row in read(folder/'rows.json'):
        cid, trace = row['caseId'], row.get('trace', {})
        if cid not in cases or 'candidates' not in trace:
            continue
        pool = candidates(docs, carts[cid], trace['accepted'], aliases)
        if [x['id'] for x in rank(pool, 'id')[:3]] != trace['candidates']:
            raise ValueError(f'{cid} search replay mismatch')
        checked += 1
    source = [r for r in read(RUNS/'condition-audit.json') if r['kind'] == 'both']
    if Counter((r['case'], r['repeat']) for r in source) != Counter((i,n) for i in cases for n in (1,2)):
        raise ValueError('incomplete development replay')
    rows = []
    for r in source:
        cid = r['case']
        if r['cart'] != carts[cid] or r['query'] != cases[cid]['body']['query']:
            raise ValueError('request drift')
        if not r['acceptedA'] or r['raw']['intent'] != 'RECOMMEND':
            raise ValueError('unexpected non-search response')
        rows.append(replay(cid, carts[cid], r['raw'], docs, aliases, r['repeat']))
    # Labels are only loaded after replay. Unjudged rows remain unknown.
    reference = {x['caseId']: x for x in load('dev-labels')}
    for r, original in zip(rows, source, strict=True):
        ref = reference[r['case']]
        r['exact'] = original['exact']
        r['query'] = cases[r['case']]['body']['query']
        required = groups(ref['requiredIngredients'], aliases)
        excluded = groups(ref['excludedIngredients'], aliases)
        r['violations'] = []
        for candidate in r['pool']:
            doc = data['recipe'][candidate['id']]
            keys = groups(doc['ingredientKeys'], aliases)
            if not required <= keys or excluded & (keys | groups(doc['stepIngredientKeys'], aliases)):
                r['violations'].append(candidate['id'])
    labels = {x['caseId']: {q['recipeId']: q['proposedGrade'] for q in x['comparisons']}
              for x in load('dev-labels') if x['expectedReason'] == 'OK'}
    human = {}
    for x in load('dev-review')['answers']:
        if x['choice'] == '2':
            human.setdefault(x['caseId'], {})[x['recipeId']] = 2
    summary = dict(searchChecks=checked, validation=compare(source), metrics=metrics(rows, labels, human),
                   exactOnly=metrics([r for r in rows if r['exact']], labels, human),
                   dictionaryChanges=sum(bool(r['added'] or r['removed']) for r in rows),
                   topChanges=len({r['case'] for r in rows if r['top']['id'][:1]!=r['top']['missing'][:1]}),
                   count=len(rows), empty=sum(not r['count'] for r in rows),
                   andEmpty=sum(not r['andCount'] for r in rows),
                   ties={str(k): sum(k in r['ties'] for r in rows) for k in (1,3)},
                   different=sum(r['top']['coverage'] != r['top']['missing'] for r in rows))
    report = dict(catalog=catalog, sourceHash=digest(source), summary=summary,
                  matching=matching(data, cases, aliases), rows=rows)
    write(RUNS/'phase3.json', report)
    render(rows, data['recipe'], RUNS/'phase3.html')
    print(summary)
    print(report['matching']['results'])


if __name__ == '__main__':
    run()
