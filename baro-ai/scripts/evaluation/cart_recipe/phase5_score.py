"""Replay server validation over frozen Phase 5 outputs. No API calls."""
from collections import Counter
from math import ceil
from statistics import mean, median
from time import perf_counter
from .phase5 import inputs, probe, fixed, choice, outcome, card_state, ARMS, DIR
from .phase2 import SET, RUNS, load, read, write, digest
from .phase4_score import inputs as grades_input

ALL = ('direct',*ARMS)


def grades():
    _,g,blind=grades_input()
    notes=read(SET.parent/'phase4-dev-provisional.json')
    if digest(blind)!=notes['source']:
        raise ValueError('stale labels')
    for x in notes['reviews']:
        g[x['case']][x['id']]=x['grade']
    for x in load('dev-review')['answers']:
        g[x['caseId']][x['recipeId']]=int(x['choice'])
    return g


def server_fields(row,raw,alias):
    # Match the locked cart to exact indexed quotes. Java verifies forms and fills omitted items.
    anchors=[]
    seen=set()
    for item in row['docs'][0]['ingredientEvidence']:
        key=alias.get(item['key'],item['key'])
        matches=[p for p in row['products'] if alias.get(p['term'],p['term'])==key]
        if len(matches)==1 and key not in seen:
            seen.add(key)
            anchors.append(dict(sourceText=item['quote'],state='IN_CART',cartId=matches[0]['productId'],
                                searchTerm='',purchaseFormQuote=''))
    return dict(raw,ingredients=anchors)


def batches(partial):
    plan=read(DIR/'plan.json')
    results=[r for f in sorted(DIR.glob('batch*.json')) if f.stat().st_size for r in read(f)]
    if not partial and read(DIR/'complete.json')!=dict(plan=digest(plan),rows=digest(results)):
        raise ValueError('unverified capture')
    if any((r['case'],r['repeat'],r['arm'])!=(j['case'],j['repeat'],j['arm'])
           for r,j in zip(results,plan['jobs'])):
        raise ValueError('pair drift')
    return plan,{(r['case'],r['repeat'],r['arm']):r for r in results}


def audit(partial=False):
    data,rows=inputs()
    plan,results=batches(partial)
    if digest(rows)!=plan['inputHash']:
        raise ValueError('source changed')
    aliases={k:g[0] for g in data['names'] for k in g}
    recorded={(r['caseId'],r['repeat']):r for r in read(RUNS/'interpret01/rows.json') if r['arm']=='B'}
    phase3={(r['case'],r['repeat']):r for r in read(RUNS/'phase3.json')['rows']}
    checks=[]
    for row in rows:
        key=(row['case'],row['repeat'])
        if recorded[key]['raw']!=row['intent']:
            raise ValueError('interpretation drift')
        answers={}
        row.update(answers=answers,errors={})
        if not row['ids']:
            continue
        for arm in ALL:
            start=perf_counter()
            if arm=='direct':
                doc=row['docs'][0]
                raw=dict(answer=f"{doc['title']} · 원문 재료표와 조리 순서를 확인해 주세요.",stepNumbers=[1])
            else:
                result=results.get((*key,arm))
                if result is None:
                    if partial:
                        continue
                    raise ValueError('missing arm')
                if result.get('error'):
                    row['errors'][arm]=result['error']
                    continue
                raw=result['raw']
            try:
                item=choice(row,arm,raw)
                answers[arm]=item if arm=='choose' else server_fields(row,item,aliases)
            except (KeyError,ValueError,TypeError):
                row['errors'][arm]='invalid_reference'
            if arm=='direct':
                row['directMs']=(perf_counter()-start)*1000
        # Diagnostic only: keep the selected source and explanation, recompute ingredient fields locally.
        chosen=answers.get('choose')
        if chosen and chosen['status']=='MATCH':
            source=row['docs'][row['ids'].index(chosen['recipeId'])]
            answers['diagnostic']=server_fields(dict(row,docs=[source]),chosen,aliases)
        if len(checks)==0:
            first=answers['direct']
            answers.update(bad_step=dict(first,stepNumbers=[99999]),bad_id=dict(first,recipeId='invalid'),
                           bad_title=dict(first,answer=row['docs'][1]['title']))
        checks.append(row)
    _,verified=probe(data,checks)
    if any(verified[0][k] is not None for k in ('bad_step','bad_id','bad_title')):
        raise ValueError('fault passed')
    bykey={(r['case'],r['repeat']):v for r,v in zip(checks,verified,strict=True)}
    labels=grades()
    forbidden={x['caseId']:set(x['forbiddenPurchaseProductIds']) for x in load('dev-labels')}
    out=[]
    for row in rows:
        cid,rep=row['case'],row['repeat']
        key=(cid,rep)
        checked=bykey.get(key,{})
        doc_ids=row['ids']
        if doc_ids and not checked['eligible']:
            raise ValueError('unusable basket evidence '+cid)
        result=dict(case=cid,repeat=rep,ids=doc_ids,query=row['query'],semantic=row['intent']['semanticQuery'],
                    interpretationMs=recorded[key]['ms'],interpretationUsd=recorded[key]['usd'],
                    grades=[labels[cid][i] for i in doc_ids] if cid in labels else None,arms={})
        for arm in ALL:
            call=results.get((*key,arm),{})
            value=checked.get(arm)
            status=outcome(row['errors'].get(arm),value) if doc_ids else 'no_candidate'
            ms=call.get('ms',0)
            valid=status=='MATCH'
            rid=value['recipeId'] if valid else None
            cards=checked.get(arm+'Cards',[])
            products=[p for c in cards for p in c['products']]
            quote_targets=[i['sourceText'] for i in value['ingredients'] if
                           i['state']=='NOT_FOUND_IN_CART' and i['searchTerm']] if valid else []
            card=card_state('OK',products,bool(quote_targets),forbidden[cid])
            raw=call.get('raw') or {}
            picked=raw.get('recipeId') if arm=='choose' else (doc_ids[0] if doc_ids else None)
            result['arms'][arm]=dict(status=status,id=rid,grade=labels.get(cid,{}).get(rid),ms=ms,
                picked=picked,rawGrade=labels.get(cid,{}).get(picked) if picked in doc_ids else None,
                rejection=checked.get(arm+'Reason'),
                usd=call.get('usd',0),late=ms>3000,checkMs=checked.get(arm+'CheckMs',0),
                templateMs=row.get('directMs',0) if arm=='direct' else 0,
                violation=rid in phase3[key]['violations'],answer=value['answer'] if valid else '',
                steps=value['stepNumbers'] if valid else [],targets=quote_targets,card=card,
                cards=[c['ingredientName'] for c in cards],used=[i['sourceText'] for i in value['ingredients']
                        if i['state']=='IN_CART'] if valid else [])
        diagnostic=checked.get('diagnostic')
        result['diagnostic']=bool(diagnostic and diagnostic['status']=='MATCH')
        out.append(result)
    return out


if __name__=='__main__':
    rows=audit()
    write(DIR/'validated.json',rows)
