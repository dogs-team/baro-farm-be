"""Evaluate frozen dev ranks only. Never load the final split or modify ranking inputs."""
from collections import Counter
from html import escape
from itertools import combinations
from statistics import mean

from .phase2 import CATALOG, RUNS, SET, catalog_lock, digest, load, read, write
from .phase3 import candidates, groups, hit, rank


def merge(base, reviews, expected):
    grades = {i: dict(v) for i, v in base.items()}
    remaining = set(expected)
    for item in reviews:
        i, key = item['caseId'], item['recipeId']
        if (i, key) not in remaining or key in grades[i] or item['grade'] not in (0, 1, 2):
            raise ValueError('Unexpected or duplicate pair')
        remaining.remove((i, key))
        grades[i][key] = item['grade']
    if remaining:
        raise ValueError('Missing reviews')
    return grades


def paired(rows, grades, k):
    counts = Counter()
    for r in rows:
        if r['case'] not in grades:
            continue
        old, new = [hit(r['top'][method][:k], grades[r['case']]) for method in ('id','missing')]
        if old is None or new is None:
            raise ValueError('Unjudged result')
        counts['total'] += 1
        counts['old'] += int(old)
        counts['new'] += int(new)
        counts['gain'] += int(new and not old)
        counts['loss'] += int(old and not new)
    return dict(counts)


def merchandise(products, aliases):
    return groups([p.get('normalizedIngredientName') for p in products if p.get('productId')
                   and (p.get('productName') or '').strip() and p.get('price') is not None
                   and p['price'] >= 0 and p.get('status') in ('ON_SALE', 'DISCOUNTED')], aliases)


def stress(data, aliases, linked, rows):
    # Disjoint from the development basket ingredient groups. No preference labels.
    recipes = list(data['recipe'].values())
    unseen = linked - groups([v for r in rows for v in r['cart']], aliases)
    sets = [groups(doc['ingredientKeys'], aliases) & unseen for doc in recipes]
    results = {}
    for size in (1, 2, 4):
        carts = sorted({c for names in sets for c in combinations(sorted(names), size)})
        diffs = []
        for cart in carts:
            pool = candidates(recipes, cart, {}, aliases)
            old, new = [rank(pool, method)[0] for method in ('id','missing')]
            if old['score'] != new['score']:
                raise ValueError('Basket score changed')
            diffs.append(len(old['missing']) - len(new['missing']))
        results[size] = dict(carts=len(carts), better=sum(x>0 for x in diffs),
                             worse=sum(x<0 for x in diffs), delta=round(mean(diffs), 3) if diffs else None)
    return results


def review():
    data, report = read(CATALOG), read(RUNS/'phase3.json')
    if catalog_lock(data) != report['catalog'] or report['catalog'] != read(SET/'lock.json')['catalog']:
        raise ValueError('catalog drift')
    rows = report['rows']
    queries = {r['caseId']: r['body']['query'] for r in load('dev')}
    if Counter((r['case'],r['repeat']) for r in rows) != Counter((i,n) for i in queries for n in (1,2)):
        raise ValueError('unexpected split')
    base = {c['caseId']: {g['recipeId']: g['proposedGrade'] for g in c['comparisons']}
            for c in load('dev-labels') if c['expectedReason'] == 'OK'}
    expected = {(r['case'],x['id']) for r in rows if r['case'] in base for top in r['top'].values()
                for x in top if x['id'] not in base[r['case']]}
    notes = read(SET.parent/'phase3-dev-provisional.json')['reviews']
    grades = merge(base, notes, expected)
    cards = []
    for q in sorted(notes, key=lambda q: not q['sensitive']):
        doc = data['recipe'][q['recipeId']]
        query = queries[q['caseId']]
        if q['sourceHash'] != digest([query, doc['ingredientsText'], doc['steps']]) or q['title'] != doc['title']:
            raise ValueError('source changed')
        cards.append(f"""<details><summary>{q['caseId']} · {q['grade']}점　{escape(doc['title'])}
        {'<b>판단 경계</b>' if q['sensitive'] else ''}<br>{escape(query)}</summary>
        <p>{escape(q['why'])}</p><strong>재료표</strong><p>{escape(doc['ingredientsText'])}</p>
        <strong>조리법</strong><p>{escape(chr(10).join(doc['steps']))}</p></details>""")
    (RUNS/'phase3-review.html').write_text("""<!doctype html><html lang="ko"><meta charset="utf-8">
    <meta name="viewport" content="width=device-width,initial-scale=1"><title>바로팜 · 예비 판정</title>
    <style>body{font:16px/1.65 system-ui;max-width:780px;margin:4vh auto;padding:0 4%;color:#233631;background:#f4f7f4}
    details{background:white;margin:10px 0;border:1px solid #dae2dc;border-radius:12px;padding:16px}
    summary{cursor:pointer}b{color:#ad501d}p{white-space:pre-wrap}details p:first-of-type{color:#007357}</style>
    <h1>새 후보 66쌍 · AI 예비 판정</h1>2점 적합 · 1점 부분 적합 · 0점 부적합
    <p>판단이 갈릴 수 있는 9쌍을 앞에 모았어요. 항목을 펼치면 근거와 원문을 볼 수 있어요.</p>"""
    + ''.join(cards) + '</html>', encoding='utf-8')
    combined = {i: dict(g) for i,g in grades.items()}
    for q in load('dev-review')['answers']:
        combined[q['caseId']][q['recipeId']] = int(q['choice'])
    results = {}
    for name, subset, scores in [('ai',rows,grades), ('human_priority',rows,combined),
                                ('exact', [r for r in rows if r['exact']], combined),
                                ('first', [r for r in rows if r['repeat']==1], combined),
                                ('second', [r for r in rows if r['repeat']==2], combined)]:
        results[name] = [paired(subset,scores,k) for k in (1,3)]
    # Remove both repetitions together so a repeated request cannot drive the decision.
    gaps = []
    for cid in combined:
        score = paired([r for r in rows if r['case'] != cid], combined, 3)
        gaps.append(score['old'] - score['new'])
    results['leaveOneQuestionOut'] = [min(gaps), max(gaps)]
    for threshold in (0,2):
        variant = {i: dict(g) for i,g in combined.items()}
        for q in notes:
            if q['sensitive']:
                variant[q['caseId']][q['recipeId']] = threshold
        results[f'sensitive{threshold}'] = [paired(rows,variant,k) for k in (1,3)]
    aliases = {t: g[0] for g in data['names'] for t in g}
    linked = merchandise(data['product'].values(), aliases)
    ingredients = groups([k for doc in data['recipe'].values() for k in doc['ingredientKeys']], aliases)
    results['catalog'] = dict(linked=len(linked), ingredients=len(ingredients), overlap=len(linked & ingredients),
                              namedProducts=sum(bool(p.get('normalizedIngredientName')) for p in data['product'].values()))
    for policy in ('id','missing'):
        gaps = [set(r['top'][policy][0]['missing']) for r in rows if r['count']]
        results[policy] = dict(full=sum(g <= linked for g in gaps),
                               avgUnlinked=round(mean(len(g-linked) for g in gaps),3),
                               d11=[sorted(set(x['missing']) & linked) for x in next(
                                   r for r in rows if r['case']=='D11')['top'][policy]])
    results['stress'] = stress(data, aliases, linked, rows)
    results['grades'] = Counter(q['grade'] for q in notes)
    results['queries'] = len({q['caseId'] for q in notes})
    write(RUNS/'phase3-review.json', results)
    for key,value in results.items():
        print(key,value)


if __name__ == '__main__':
    review()
