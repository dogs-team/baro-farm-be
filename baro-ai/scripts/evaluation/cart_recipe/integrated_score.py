"""추천 API의 실제 응답을 채점한다. 검색과 모델 호출을 따로 측정한 6단계 결과와 구분한다."""
from collections import Counter
from math import ceil
from statistics import median
import sys

from .integrated_live import OUT, LocalApi, SHOP, load, read, write, digest, RUNS, SET
from .phase2_score import live_metrics
from .metrics import index_rows, matched, metric_row, totals
from .phase6 import products, DATA
from .phase6_score import captured, blind, reviews, evaluate, summarize

RESULT = SET.parent/'integrated-live'


def rows_for(split):
    rows = read(OUT/(split+'.json'))
    expected = [(c['caseId'], i, c['body'], {p['productId']:p['quantity'] for p in c['cart']})
                for c in load(split) for i in (1,2)]
    if (digest(rows) != read(OUT/(split+'-complete.json')) or
            [(r['caseId'],r['repeat'],r['request'],r['cart']) for r in rows] != expected):
        raise ValueError('unexpected capture')
    return rows


def normalize(row, cases, data):
    t, d = row['trace'], row['response']
    rid = (d.get('source') or {}).get('recipeId')
    choice = {}
    if d['reason']=='OK':
        doc = data['recipe'][rid]
        steps = d['evidenceSteps']
        if (d['recipeName']!=doc['title'] or d['ingredients']!=doc['ingredientsText'] or
                any(type(s.get('number')) is not int or not 1 <= s['number'] <= len(doc['steps'])
                    or s['text'] != doc['steps'][s['number'] - 1] for s in steps)):
            raise ValueError('source mismatch '+row['caseId'])
        choice = dict(recipeId=rid,answer=d['answer'],stepNumbers=[s['number'] for s in steps])
    return dict(case=row['caseId'],repeat=row['repeat'],arm='new',query=row['request']['query'],
                products=products(cases[row['caseId']],data),intent=t.get('accepted'),ids=t.get('offered',[]),
                status='MATCH' if choice else d['reason'],choice=choice,cards=d['missingRecommendations'],
                calls=[dict(ms=m['ms'],usd=m.get('costUSD'),usage=dict(prompt_tokens=m.get('prompt',0),
                            completion_tokens=m.get('completion',0))) for m in t['models'] if m['attempted']],
                searchMs=t.get('searchPublicMs',0),httpMs=row['elapsedMs'])


def cards(row):
    for g in row['cards']:
        for p in g['products']:
            yield g['ingredientName'],p['productName'],p['productCategoryName']


def sheets_for(rows,data):
    sheets,mapping = blind(rows,data)
    for k,(_,_,shown) in mapping.items():
        sheets[k]['cards'] = sorted({p for i in shown for p in cards(rows[i])})
    return sheets,mapping


def measure(rs,data,split):
    aliases = {t:g[0] for g in data['names'] for t in g}
    labels = {l['caseId']:l for l in load(split+'-labels')}
    times = sorted(r['elapsedMs'] for r in rs)
    result = live_metrics(rs,labels,aliases)
    result.update(http=[median(times),times[ceil(.95*len(rs))-1]],
                  codes=Counter(r['http'] for r in rs),models=Counter(
                      m.get('model','unknown') for r in rs for m in r['trace']['models']),
                  reasons=Counter(r['response']['reason'] for r in rs),
                  withCards=sum(bool(r['response']['missingRecommendations']) for r in rs))
    return result


def check_products(rows):
    cache = {}
    api = LocalApi()
    for r in rows:
        for g in r['response']['missingRecommendations']:
            for p in g['products']:
                pid = p['productId']
                if pid not in cache:
                    d = api(SHOP+'/products/'+pid)[1]['data']
                    cache[pid] = dict(id=d['id'],name=d['productName'],price=d['price'],status=d['productStatus'],
                                      stock=any(i['quantity']>0 for i in d['inventoryOptions']))
    write(OUT/'products.json',cache)


def purchase(rs, cache):
    """추천 상품의 판매 정보를 대조한다. 같은 응답에서 상품이 중복돼도 repeated는 한 번만 증가한다."""
    stats = Counter()
    distinct_ids = set()
    for row in rs:
        response = row['response']
        missing = {match['sourceText'] for match in response['ingredientMatches']
                   if match['state'] == 'NOT_FOUND_IN_CART'}
        shown = []
        for card in response['missingRecommendations']:
            stats['cards'] += 1
            stats['unlinked'] += card['ingredientName'] not in missing
            for product in card['products']:
                product_id = product['productId']
                shown.append(product_id)
                catalog = cache[product_id]
                displayed = product_id, product['productName'], product['price']
                expected = catalog['id'], catalog['name'], catalog['price']
                stats['mismatch'] += displayed != expected
                stats['noStock'] += not catalog['stock']
                stats['notOnSale'] += catalog['status'] != 'ON_SALE'
                stats['cart'] += product_id in row['cart']

        distinct_ids.update(shown)
        stats['shown'] += len(shown)
        stats['repeated'] += len(shown) != len(set(shown))
    return dict(stats, distinct=len(distinct_ids))


def _product_marks(items, votes, sheet_id, stats):
    for vote in votes:
        if len(vote) != len(items) or set(vote) - set('012'):
            raise ValueError('bad product votes ' + sheet_id)

    marks = {}
    for position, item in enumerate(items):
        scores = [int(vote[position]) for vote in votes]
        marks[item] = median(scores)
        stats['agreement'] += len(set(scores)) == 1
        stats['items'] += 1
    return marks


def score_cards(rows, sheets, mapping, ballots):
    """같은 평가표에 한 번만 채점한 상품도 추천에 나온 횟수만큼 집계한다."""
    stats = Counter()
    for sheet_id, (_, _, row_indices) in mapping.items():
        items = sheets[sheet_id]['cards']
        votes = [ballot[sheet_id][3] for ballot in ballots]
        marks = _product_marks(items, votes, sheet_id, stats)

        for index in row_indices:
            row = rows[index]
            scores = [marks[item] for item in cards(row)]
            row['productMarks'] = scores
            stats.update(str(score) for score in scores)

            # 한 재료에 2점짜리 상품이 여럿 있어도 그 재료는 한 번만 센다.
            start = 0
            for card in row['cards']:
                end = start + len(card['products'])
                stats['hasSuitable'] += 2 in scores[start:end]
                start = end
    return stats


def paired_success(before, after):
    """동일한 장바구니와 발화로 양쪽 모두 성공하고 비용이 확인된 회차만 비교한다."""
    previous, current = [index_rows(map(metric_row, rows)) for rows in (before, after)]
    shared = matched(previous, current)
    if not shared:
        return dict(count=0)
    stats = [totals([group[key] for key in shared]) for group in (previous, current)]
    return dict(count=len(shared), usd=[float(round(g['usd'], 7)) for g in stats],
                medianMs=[round(g['median'], 2) for g in stats])


def development(rs):
    from .phase4_es_score import labels, pool
    grades = labels(pool(),'blind')
    judged = {cid for cid,_ in grades}
    counts = Counter()
    for r in rs:
        cid = r['caseId']
        if cid not in judged:
            continue
        ids = r['trace'].get('offered',[])
        selected = (r['response'].get('source') or {}).get('recipeId')
        for key,items in [('hit',ids),('selected',[selected] if selected else [])]:
            scores = [grades.get((cid,k)) for k in items]
            counts[key+('Yes' if 2 in scores else 'Unknown' if None in scores else 'No')] += 1
    return counts


def main(mode):
    data,prior,cases = captured()
    final = rows_for('final')
    rows = [normalize(r,cases,data) for r in final]
    sheets,mapping = sheets_for(rows,data)
    if mode=='--blind':
        RESULT.mkdir(exist_ok=True)
        write(OUT/'blind.json',sheets)
        print(len(sheets),sum(len(s['answers']) for s in sheets.values()),sum(len(s['cards']) for s in sheets.values()))
        return
    splits = {s:rows_for(s) for s in read(OUT/'plan.json')['inputs']}
    complete = read(OUT/'complete.json')
    if mode=='--inventory':
        check_products([r for rs in splits.values() for r in rs])
        return
    if mode!='--score' or digest(sheets)!=digest(read(OUT/'blind.json')):
        raise ValueError('review drift or missing mode')
    ballots = [read(RESULT/f'marks{i}.json') for i in range(3)]
    grades,stats = reviews(rows,sheets,mapping,[{k:v[:3] for k,v in b.items()} for b in ballots])
    card_votes = score_cards(rows,sheets,mapping,ballots)
    archive = read(DATA/'result.json')
    known = {(c,r):g for c,r,g in archive['grades'].values()}
    stats['newPairs'] = len(grades.keys()-known.keys())
    stats['different'] = sum(known[k]!=grades[k] for k in grades.keys()&known.keys())
    history = {(r['case'],r['repeat']):r for r in archive['rows'] if r['arm']=='new'}
    old = [dict(r,arm='old',sufficient=history[r['case'],r['repeat']].get('sufficient',False))
           for r in prior if r['arm']=='new']
    # Keep the original recipe judgments on shared pairs. Re-evaluate only new answers and new recipes.
    changes = evaluate(data,old+rows,cases,{**grades,**known})
    if any(sum(r[k] for r in old)!=archive['summary']['new'][k] for k in changes):
        raise ValueError('reference scoring drift')
    fresh = [r.copy() for r in rows]
    evaluate(data,old+fresh,cases,{**known,**grades})
    cache = read(OUT/'products.json')
    report = dict(capture=complete,plan=read(OUT/'plan.json'),build=read(OUT/'app/build.json'),
                  votes=digest(ballots),blind=digest(sheets),review=stats,cardVotes=card_votes,
                  prior=archive['summary']['new'],paired=changes,integrated=summarize(rows),
                  fresh={k:sum(r[k] for r in fresh) for k in changes},
                  inventoryHash=digest(cache),
                  http={s:measure(rs,data,s) for s,rs in splits.items()},
                  purchases={s:purchase(rs,cache) for s,rs in splits.items()},
                  hashes={s:digest(rs) for s,rs in splits.items()})
    if 'dev' in splits:
        base = read(RUNS/'v3live03/rows.json')
        if digest(base)!=read(RUNS/'v3live03/complete.json')['rows']:
            raise ValueError('baseline drift')
        report.update(phase2=measure(base,data,'dev'),pairedSuccess=paired_success(base,splits['dev']),
                      devGrades=[development(rs) for rs in (base,splits['dev'])])
    for split,rs in splits.items():
        inputs = {c['caseId']:c for c in load(split)}
        for r in rs:
            normalize(r,inputs,data)
    if sum(m['externalCalls'] for m in report['http'].values())!=complete['calls']:
        raise ValueError('call count drift')
    print(report)
    report['requests'] = {s:[dict(case=r['caseId'], repeat=r['repeat'], http=r['http'],
                            ms=r['elapsedMs'], reason=r['response']['reason'],
                            title=r['response']['recipeName'], cards=len(r['response']['missingRecommendations']),
                            failures=r['trace']['failures'], usage=[m.get('costUSD') for m in r['trace']['models']])
                            for r in rs] for s,rs in splits.items()}
    report['rows'] = [{k:v for k,v in r.items() if k not in ('products','calls','intent','time')} for r in rows]
    report['mapping'] = {k:[c,r,known.get((c,r),grades[c,r]),shown] for k,(c,r,shown) in mapping.items()}
    path = RESULT/'result.json'
    if path.exists() and digest(read(path))!=digest(report):
        raise ValueError('archived report changed')
    write(path,report)


if __name__=='__main__':
    main(sys.argv[1])
