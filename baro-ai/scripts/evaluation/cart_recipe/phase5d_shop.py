"""Two purchase form contrasts. D+ isolates extraction from final recipe selection."""
import json
import sys
from .phase5d import OUT, capture, plan
from .phase5_score import server_fields
from .phase5 import choice, inputs, probe, read, write


def anchored(row, raw, aliases):
    item=choice(row,'choose',raw)
    if item['status']=='NO_MATCH':
        return dict(item,ingredients=[])
    source=row['docs'][row['ids'].index(item['recipeId'])]
    return server_fields(dict(row,docs=[source]),item,aliases)


def controls(data,rows,paid):
    base=next(r for r in rows if r['case']=='D04' and r['repeat']==1)
    doc=next(x for x in base['docs'] if x['title']=='감자어묵조림')
    cases=[dict(base,case='P'+str(i),docs=[doc],ids=[doc['recipeId']],
                query=base['query']+' '+q) for i,q in enumerate(
                    ['마늘은 다진 마늘만 살래.', '마늘은 다지지 않은 깐 마늘만 살래.'],1)]
    schema,prompts=probe(data,cases)
    p=plan(cases,schema,[x['prompt'] for x in prompts])
    calls=capture('shopping',p,paid,folder=OUT)
    if not calls:
        return
    fields=['key','searchTerm','purchaseFormQuote']
    hint=dict(type='object',properties={f:dict(type='string') for f in fields},
              additionalProperties=False,required=fields)
    jobs=[dict(case=r['case'],repeat=1,arm='form',prompt=(
        '사용자가 구매할 손질 상태를 명시한 재료 하나만 추출한다. key는 원재료명, searchTerm은 손질 상태와 공백과 원재료명, '
        'purchaseFormQuote는 조건과 재료가 있는 발화 그대로다. 없으면 세 값 모두 빈 문자열이다. 발화 '+r['query'])) for r in cases]
    hints=capture('forms',dict(model=p['model'],schemas=dict(form=hint),jobs=jobs),paid,folder=OUT)
    if not hints:
        return
    aliases={k:g[0] for g in data['names'] for k in g}
    for row,h in zip(cases,hints,strict=True):
        raw={r['arm']:r['raw'] for r in calls if r['case']==row['case']}
        d=anchored(row,raw['D'],aliases)
        row['answers']=dict(C=raw['choose'],D=d)
        form=h['raw']
        entries=[e for e in doc['ingredientEvidence'] if e['key']==form['key']]
        if (d['status']=='MATCH' and len(entries)==1 and form['purchaseFormQuote']
                and form['purchaseFormQuote'] in row['query']
                and form['searchTerm'].endswith(' '+form['key'])):
            extra=dict(sourceText=entries[0]['quote'],state='NOT_FOUND_IN_CART',cartId='',
                       searchTerm=form['searchTerm'],purchaseFormQuote=form['purchaseFormQuote'])
            row['answers']['plus']=dict(d,ingredients=d['ingredients']+[extra])
    _,checked=probe(data,cases)
    jobs=[]
    schemas={}
    for row,v in zip(cases,checked,strict=True):
        for arm in row['answers']:
            if arm+'Prompt' in v:
                schemas[arm]=v['purchaseSchema']
                jobs.append(dict(case=row['case'],repeat=1,arm=arm,prompt=v[arm+'Prompt']))
    if jobs:
        # Java Map.of may serialize the three keys in a different order on each JVM.
        if (OUT/'confirm.json').exists():
            for job,saved in zip(jobs,read(OUT/'confirm.json')['jobs'],strict=True):
                prefix,body=job['prompt'].rsplit('\n',1)
                original,payload=saved['prompt'].rsplit('\n',1)
                if prefix==original and json.loads(body)==json.loads(payload):
                    job['prompt']=saved['prompt']
        replies=capture('confirm',dict(model=p['model'],schemas=schemas,jobs=jobs),paid,folder=OUT)
        if not replies:
            return
        for row in cases:
            row['purchaseReplies']={r['arm']:r['raw'] for r in replies if r['case']==row['case']}
        _,checked=probe(data,cases)
    write(OUT/'products.json',checked)
    # Expected product names from the snapshot are used only after all decisions.
    expected=['다진마늘 1kg 1팩','마늘/깐마늘 대서 10kg 포']
    for row,v,name in zip(cases,checked,expected,strict=True):
        for arm in ['C','D','plus']:
            names=[p['productName'] for card in v.get(arm+'Cards',[])
                   if '마늘' in card['ingredientName'] for p in card['products']]
            print(row['case'],arm,'confirmed',arm+'Prompt' in v,'exact',names==[name],names)


if __name__=='__main__':
    controls(*inputs(),sys.argv[1:]==['--paid'])
