"""Integrated purchase intent experiment. Development only."""
import json
import sys
from .phase5 import inputs, RUNS, read, write, probe
from .phase5d import capture, slim, usable

OUT=RUNS/'phase5e'
CONTROLS=[
    '마늘은 다진 마늘만 살래.',
    '마늘은 다지지 않은 깐 마늘만 살래.',
    '마늘은 집에 있어.',
    '마늘도 따로 살게.',
    '마늘은 다진 걸로 사려다가 그냥 집에 있는 마늘을 쓰기로 했어.',
    '마늘은 내가 직접 다질게. 그냥 마늘 사면 돼.',
]
RULES="""
구매 의도는 purchases에 따로 기록한다. 구매 의사나 구매 조건을 직접 밝힌 재료만 넣는다.
key는 재료 일반명, quote는 구매 의사가 담긴 발화의 연속 원문, searchTerm은 재료 일반명이다.
구매 당시 형태를 지정했을 때만 searchTerm을 '손질 상태 + 공백 + 재료 일반명'으로 쓴다.
조리 중 손질, 단순 사용, 집에 있는 재료, 철회한 구매는 구매 형태 요청이 아니다.
구매 의도가 없으면 빈 배열이다. 구매 조건만으로 필수 재료나 요리 선호를 추가하지 않는다.
"""


def run_batch(name,jobs,schemas,paid):
    return capture(name,dict(model='gpt-6-luna',jobs=jobs,schemas=schemas),paid,
                   folder=OUT,limit=280,width=4)


def interpret(rows,paid):
    old=read(RUNS/'interpret01/plan.json')
    schema=old['schema']
    fields=['key','quote','searchTerm']
    schema['required'].append('purchases')
    schema['properties']['purchases']=dict(type='array',items=dict(type='object',
        additionalProperties=False,required=fields,properties={k:dict(type='string') for k in fields}))
    base=next(r for r in rows if r['case']=='D04')
    rows.extend(dict(base,case=f'P{i}',repeat=n,query=base['query']+' '+q)
                for n in (1,2) for i,q in enumerate(CONTROLS,1))
    jobs=[]
    for r in rows:
        cid=r['case']
        original=old['inputs'][cid if cid.startswith('D') else 'D04'][1]
        head,cart=original.split('\n장바구니 재료 ')
        items,query=cart.split('\n발화 ')
        if cid.startswith('D') and json.loads(query)!=[r['query']]:
            raise ValueError('query drift')
        prompt=head+RULES+'\n장바구니 재료 '+items+'\n발화 '+json.dumps([r['query']],ensure_ascii=False)
        jobs.append(dict(case=cid,repeat=r['repeat'],arm='intent',prompt=prompt))
    return run_batch('intent',jobs,dict(intent=schema),paid)


def retrieve(data,rows,results):
    from tempfile import TemporaryDirectory
    from kiwipiepy import Kiwi
    from .interpret_score import java, validate
    from .phase3 import candidates, rank
    from .phase4 import bm25, search
    aliases={k:g[0] for g in data['names'] for k in g}
    for row,res in zip(rows,results,strict=True):
        row['intent']={k:v for k,v in res['raw'].items() if k!='purchases'}
        row['purchases']=res['raw']['purchases']
    with TemporaryDirectory() as work:
        checks=validate(java(work),[dict(caseId=r['case'],raw=r['intent']) for r in rows],
                        {r['case']:r['query'] for r in rows})
    kiwi=Kiwi(num_workers=1)
    def tokens(s):
        return [t.form for t in kiwi.tokenize(s) if t.tag.startswith(('N','V','SL','XR'))]
    recipes=data['recipe']
    index=bm25({k:tokens('\n'.join([v['title'],v['ingredientsText'],*v['steps']]))
                for k,v in sorted(recipes.items())})
    for r,valid in zip(rows,checks,strict=True):
        r['valid']=valid and r['intent']['intent']=='RECOMMEND'
        pool=candidates(recipes.values(),[p['term'] for p in r['products']],r['intent'],aliases)
        base=[x['id'] for x in rank(pool,'id')]
        ids,error=search(base,r['intent']['semanticQuery'],lambda q:index(tokens(q)),None)
        if error:
            raise ValueError(error)
        if r['case'].startswith('P'):
            ids=[x for x in ids if recipes[x]['title']=='감자어묵조림'][:1]
        r['ids']=ids[:3] if r['valid'] else []
        r['docs']=[recipes[x] for x in r['ids']]
        if not all(map(usable,r['docs'])):
            raise ValueError('missing steps')
    return [r for r in rows if r['ids']]


def select(data,rows,paid):
    first=interpret(rows,paid)
    if not first:
        return
    active=retrieve(data,rows,first)
    schema,prompts=probe(data,active)
    del schema['properties']['ingredients']
    schema['required'].remove('ingredients')
    jobs=[dict(case=r['case'],repeat=r['repeat'],arm='D',prompt=slim(p['prompt']))
          for r,p in zip(active,prompts,strict=True)]
    write(OUT/'retrieval.json',rows)
    return run_batch('choice',jobs,dict(D=schema),paid)


if __name__=='__main__':
    select(*inputs(),sys.argv[1:]==['--paid'])
