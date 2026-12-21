"""Score immutable v3 captures. Never send labels to the application."""
from collections import Counter
from math import ceil
from statistics import median
from .integrity import validate
from .phase2 import live_plan, SET, RUNS, CATALOG, check_digest, check_split, load, read, write, digest, catalog_lock


def verify():
    validate()
    catalog = read(CATALOG)
    if catalog_lock(catalog) != read(SET/'lock.json')['catalog']:
        raise ValueError('catalog changed')
    for name in ('dev','edge','final'):
        for c,l in zip(load(name), load(name+'-labels'), strict=True):
            for p in c['cart']:
                if catalog['product'][p['productId']]['productName']!=p['productName']:
                    raise ValueError('unknown product')
            for a in l['comparisons']:
                r = catalog['recipe'][a['recipeId']]
                if (r['title']!=a['title'] or r['ingredientsText']!=a['ingredients']
                        or a['stepNumber']<1 or a['step']!=r['steps'][a['stepNumber']-1]):
                    raise ValueError('unsupported citation')
    return catalog


def groups(value, label, aliases):
    def terms(values):
        return frozenset(aliases.get(v, v) for v in values)
    required = terms(value['requiredIngredients'])
    form = label.get('requiredForm')
    if form in required and len(label['requiredIngredients']) == 1:
        required = (required - {form}) | terms(label['requiredIngredients'])
    return required, terms(value['excludedIngredients'])


def matches(accepted, label, aliases):
    return groups(accepted, label, aliases) == groups(label, label, aliases)


def live_metrics(rows, labels, aliases):
    """Count missing interpretations as misses, never as matching empty sets."""
    fields = ('requiredIngredients', 'excludedIngredients')
    totals = {k: [0, 0] for k in fields}
    repeats = {}
    calls = []
    missing = exact = opposite = 0
    for row in rows:
        cid = row['caseId']
        label = labels[cid]
        trace = row.get('trace', {})
        calls.extend(m for m in trace.get('models', []) if m['attempted'])
        raw = trace.get('raw')
        expected = groups(label, label, aliases)
        actual = None
        if isinstance(raw, dict) and all(isinstance(raw.get(k), list) for k in fields):
            actual = groups(raw, label, aliases)
            exact += actual == expected
        else:
            missing += 1
        repeats.setdefault(cid, []).append(actual)
        for i, key in enumerate(fields):
            totals[key][1] += len(expected[i])
            if actual:
                totals[key][0] += len(expected[i] & actual[i])
                opposite += len((expected[i] - actual[i]) & actual[1-i])
    known = [m for m in calls if 'costUSD' in m]
    return dict(**totals, exact=exact, missingOutput=missing, opposite=opposite,
                consistent=sum(None not in a and len(set(a)) == 1 for a in repeats.values()),
                incompletePairs=sum(None in a for a in repeats.values()),
                externalCalls=len(calls), unknownUsage=len(calls)-len(known),
                knownEstimatedUSD=round(sum(m['costUSD'] for m in known), 8),
                knownTokens=sum(m['prompt']+m['completion'] for m in known),
                failures=Counter(f for r in rows for f in r.get('trace', {}).get('failures', [])))


def grade(row, label, aliases=None):
    trace = row.get('trace', {})
    for failure in trace.get('failures', []):
        stage = failure.split(':')[0]
        if stage in ('interpret','interpretSingle'):
            return 'INTERPRET_FAILURE'
        if stage=='choose':
            return 'CHOICE_FAILURE'
    if row['status']!='RECEIVED':
        return 'REQUEST_FAILURE'
    accepted = trace.get('accepted')
    if accepted and not matches(accepted, label, aliases or {}):
        return 'CONDITION_DIFFERENCE'
    response = row['response']
    if response['reason']!='OK':
        if response['reason'] in ('GENERATION_FAILED','UPSTREAM_ERROR'):
            return response['reason']
        if label['expectedReason']=='UNRESOLVED':
            return 'UNPROVEN_ABSENCE'
        if label['expectedReason']=='NO_RECIPE_MATCH' and not label.get('exhaustive'):
            return 'UNPROVEN_ABSENCE'
        return 'EXPECTED_HOLD' if response['reason']==label['expectedReason'] else 'UNEXPECTED_HOLD'
    rid = response['source']['recipeId']
    if rid not in trace.get('offered',[]) or rid not in trace.get('candidates',[]):
        return 'INVALID_SOURCE'
    if any(p['productId'] in label['forbiddenPurchaseProductIds']
           for group in response['missingRecommendations'] for p in group['products']):
        return 'DUPLICATE_PURCHASE'
    if label['expectedReason']=='NO_CONDITION_MATCH':
        return 'UNEXPECTED_RECOMMENDATION'
    if label.get('reviewStatus')=='DRAFT':
        return 'UNREVIEWED'
    grades = {a['recipeId']:a['proposedGrade'] for a in label['comparisons']}
    return {0:'UNSUITABLE',1:'PARTIAL',2:'SUITABLE'}.get(grades.get(rid),'UNREVIEWED')


def contract(c, row, l):
    response = row.get('response',{})
    actual = response.get('reason', 'HTTP_'+str(row.get('http')))
    if actual != l['expectedReason']:
        return False
    fault = c.get('fault')
    if fault:
        errors = row.get('trace',{}).get('failures',[])
        expected = 'products:IllegalStateException' if fault=='products' else fault+':timeout'
        if expected not in errors:
            return False
    if actual=='OK' and not response.get('source'):
        return False
    if actual == 'OK':
        trace = row.get('trace', {})
        if response['source']['recipeId'] not in trace.get('offered', []):
            return False
        if any(p['productId'] in l['forbiddenPurchaseProductIds']
               for group in response['missingRecommendations'] for p in group['products']):
            return False
        if any(p['quantity'] > 1 for p in c['cart']):
            if response['cartUsed'] != l['requiredIngredients']:
                return False
    return 'expectedPurchaseCards' not in l or response.get('missingRecommendations')==l['expectedPurchaseCards']


def hit(grades, k):
    top = grades[:k]
    if 2 in top:
        return 'hit'
    return 'unjudged' if None in top else 'miss'


def score(folder):
    data = verify()
    cfg,rows = read(folder/'config.json'),read(folder/'rows.json')
    if read(folder/'complete.json')!=dict(config=digest(cfg),rows=digest(rows)):
        raise ValueError('changed capture')
    live = cfg['plan'] == live_plan()
    splits = ('dev',) if live else ('dev', 'edge')
    if ((not live and cfg['plan']!=load('plan')) or cfg['catalog']!=catalog_lock(data)
            or cfg['inputs']!={n:digest(load(n)) for n in splits}):
        raise ValueError('changed inputs')
    cases = {c['caseId']:c for n in splits for c in load(n)}
    labels = {l['caseId']:l for n in splits for l in load(n+'-labels')}
    expected = Counter((cid,i+1) for cid in cases for i in range(cfg['plan']['repeats']))
    if Counter((r['caseId'],r['repeat']) for r in rows)!=expected:
        raise ValueError('missing repeat')
    aliases = {term: group[0] for group in data['names'] for term in group}
    details = []
    for row in rows:
        cid = row['caseId']
        c,l = cases[cid],labels[cid]
        if c['body']!=row['request'] or row['cart']!={p['productId']:p['quantity'] for p in c['cart']}:
            raise ValueError('wrong request')
        res = row.get('response',{})
        trace = row.get('trace',{})
        accepted = trace.get('accepted')
        ok = res.get('reason')=='OK'
        evidence = None
        if ok:
            r = data['recipe'][res['source']['recipeId']]
            evidence = bool(res.get('evidenceSteps')) and res['recipeName']==r['title'] and all(
                1<=a['number']<=len(r['steps']) and a['text']==r['steps'][a['number']-1] for a in res['evidenceSteps'])
        edge = cid.startswith('E')
        result = ('PASS' if contract(c,row,l) else 'FAIL') if edge else grade(row,l,aliases)
        if evidence is False:
            result='INVALID_EVIDENCE'
        grades = {a['recipeId']:a['proposedGrade'] for a in l['comparisons']
                  if l['reviewStatus'] == 'AI_REVIEWED'}
        chosen = grades.get(res['source']['recipeId']) if ok else None
        if not edge and ok and not accepted:
            result = 'MISSING_TRACE'
        if not edge and ok and not res.get('cartUsed'):
            result = 'NO_CART_MATCH'
        details.append(dict(caseId=cid,repeat=row['repeat'],aiGrade=chosen,result=result,title=res.get('recipeName'),
            reason=res.get('reason',row.get('http')),evidence=evidence,elapsedMs=row['elapsedMs'],
            preferenceExact=(accepted['semanticQuery']==l['semanticQuery'] if accepted else None),
            candidateGrades=[grades.get(k) for k in trace.get('candidates',[])],
            failures=trace.get('failures',[])))
    dev = [x for x in details if x['caseId'].startswith('D')]
    first = [x for x in dev if x['repeat'] == 1]
    by_id = {x['caseId']: x for x in first}
    changed = sorted({x['caseId'] for x in dev if any(
        x[k] != by_id[x['caseId']][k] for k in ('title', 'reason', 'result', 'candidateGrades', 'aiGrade'))})
    times = sorted(x['elapsedMs'] for x in dev)
    summary = dict(firstDevelopment=Counter(x['result'] for x in first),
                   withSuitableCandidate=sum(2 in x['candidateGrades'] for x in first),
                   repeatDifferences=changed,
                   development=Counter(x['result'] for x in dev),
                   edges=Counter(x['result'] for x in details if x not in dev),
                   reasons=Counter(x['reason'] for x in dev),
                   stages=Counter(m['stage'] for r in rows for m in r.get('trace',{}).get('models',[])),
                   medianMs=median(times),p95Ms=times[ceil(.95*len(times))-1],
                   externalCalls=0,externalUSD=0,modelTokens=None)
    if live:
        if any(m.get('model') not in (None, cfg['plan']['provider'])
               for row in rows for m in row.get('trace', {}).get('models', [])):
            raise ValueError('unexpected provider model')
        if (folder/'prefix.json').exists():
            prefix = read(folder/'prefix.json')
            if digest(rows[:prefix['count']]) != prefix['digest']:
                raise ValueError('changed prefix')
        summary.update(live_metrics(rows, labels, aliases))
        summary.update(externalUSD=None, modelTokens=None)
        reviews = load('dev-review')
        votes = {(a['caseId'], a['recipeId']): int(a['choice'])
                 for a in reviews['answers'] if a['choice'] in ('0', '1', '2')}
        summary['reviewHash'] = digest(reviews)
        for detail, row in zip(details, rows):
            rid = (row.get('response', {}).get('source') or {}).get('recipeId')
            detail['humanGrade'] = votes.get((row['caseId'], rid))
            raw = row.get('trace', {}).get('raw')
            detail['conditionsExact'] = (matches(raw, labels[row['caseId']], aliases)
                                         if raw and all(isinstance(raw.get(k), list) for k in
                                             ('requiredIngredients', 'excludedIngredients')) else None)
            detail['chosenRank'] = next((i for i, k in enumerate(
                row.get('trace', {}).get('candidates', []), 1) if k == rid), None)
        eligible = {cid for cid, label in labels.items() if label['expectedReason']=='OK'
                    and any(a['proposedGrade']==2 for a in label['comparisons'])}
        summary['hitAt'] = {str(k): Counter() for k in (1,3)}
        for detail, row in zip(details, rows):
            cid = row['caseId']
            if cid not in eligible:
                continue
            offered = row.get('trace', {}).get('offered', [])
            grades = {a['recipeId']:a['proposedGrade'] for a in labels[cid]['comparisons']}
            ranked = [votes.get((cid,rid),grades.get(rid)) for rid in offered]
            for k in (1,3):
                summary['hitAt'][str(k)][hit(ranked,k)] += 1
        summary['chosenRanks'] = Counter(x['chosenRank'] for x in details if x['chosenRank'])
    return dict(summary=summary,rows=digest(rows),labels=digest(labels),details=details)


if __name__=='__main__':
    import sys
    if len(sys.argv)!=2 or not sys.argv[1].isalnum():
        raise SystemExit('provide a capture name')
    folder=RUNS/sys.argv[1]
    report=score(folder)
    write(folder/'report.json',report)
    print(report['summary'])
