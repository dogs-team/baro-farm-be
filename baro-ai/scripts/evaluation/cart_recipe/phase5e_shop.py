"""Compare explicit purchases with optional cards for required ingredients."""
import sys
from .phase5e import OUT, read, write, probe, inputs, run_batch, json
from .phase5d_shop import anchored
from .phase3 import groups


def enrich(row,raw,aliases,include_required):
    result=anchored(row,raw,aliases)
    if result['status']!='MATCH':
        return result
    doc=row['docs'][row['ids'].index(result['recipeId'])]
    intent=row['intent']
    blocked=groups([p['term'] for p in row['products']]+intent['homeIngredients']
                   +intent['excludedIngredients'],aliases)
    required=groups(intent['requiredIngredients'],aliases)
    for e in doc['ingredientEvidence']:
        term=e['key']
        key=aliases.get(term,term)
        if key in blocked:
            continue
        matches=[p for p in row['purchases'] if aliases.get(p['key'],p['key'])==key]
        quote=''
        search=term
        if matches:
            p=matches[0]
            if len(matches)!=1 or not p['quote'] or p['quote'] not in row['query']:
                continue
            if p['searchTerm']!=p['key']:
                if not p['searchTerm'].endswith(' '+p['key']) or p['key']!=term:
                    continue
                search,quote=p['searchTerm'],p['quote']
        elif not include_required or key not in required:
            continue
        result['ingredients'].append(dict(sourceText=e['quote'],state='NOT_FOUND_IN_CART',
            cartId='',searchTerm=search,purchaseFormQuote=quote))
        blocked.add(key)
    return result


def batches(name):
    rows=[r for f in sorted(OUT.glob(name+'-???.json')) for r in read(f)]
    jobs=read(OUT/(name+'.json'))['jobs']
    for r,j in zip(rows,jobs,strict=True):
        if r.get('error') or any(r[k]!=j[k] for k in ['case','repeat','arm']):
            raise ValueError('unverified response')
    return rows


def shop(paid):
    data,_=inputs()
    aliases={k:g[0] for g in data['names'] for k in g}
    active=[r for r in read(OUT/'retrieval.json') if r['ids']]
    for row,res in zip(active,batches('choice'),strict=True):
        if (row['case'],row['repeat'])!=(res['case'],res['repeat']):
            raise ValueError('order')
        row['answers']={}
        try:
            row['answers']['E']=enrich(row,res['raw'],aliases,True)
            row['answers']['explicit']=enrich(row,res['raw'],aliases,False)
        except (ValueError,KeyError,TypeError):
            row['answers']={}
    _,checks=probe(data,active)
    jobs=[]
    schemas={}
    for row,v in zip(active,checks,strict=True):
        if 'EPrompt' in v:
            schemas['confirm']=v['purchaseSchema']
            jobs.append(dict(case=row['case'],repeat=row['repeat'],arm='confirm',prompt=v['EPrompt']))
    if jobs:
        if (OUT/'confirm.json').exists():
            for job,old in zip(jobs,read(OUT/'confirm.json')['jobs'],strict=True):
                a,b=job['prompt'].rsplit('\n',1)
                c,d=old['prompt'].rsplit('\n',1)
                if a==c and json.loads(b)==json.loads(d):
                    job['prompt']=old['prompt']
        replies=run_batch('confirm',jobs,schemas,paid)
        if not replies:
            return
        bykey={(r['case'],r['repeat']):r['raw'] for r in replies}
        for row in active:
            key=row['case'],row['repeat']
            if key in bykey:
                row['purchaseReplies']=dict(E=bykey[key])
        _,checks=probe(data,active)
    write(OUT/'checked.json',[dict(case=r['case'],repeat=r['repeat'],result=v)
                              for r,v in zip(active,checks,strict=True)])


if __name__=='__main__':
    shop(sys.argv[1:]==['--paid'])
