"""Compare fixed Elasticsearch ranks through the opt-in Java choice path."""
import json
import sys
from .phase5 import inputs, probe, RUNS, digest, read, write
from .phase5d import capture
from .phase4_es_score import source, labels, pool
from .phase2 import load

OUT=RUNS/'phase5-final'


def rows():
    data,requests=inputs()
    out=[]
    for r,(old,run) in zip(requests,source(),strict=True):
        if (r['case'],r['repeat'],r['intent'])!=(old['case'],old['repeat'],old['input']):
            raise ValueError('drift')
        for mode in ['lex','both']:
            ids=run['ranks'][mode][:3]
            if ids:
                out.append(dict(r,server=True,mode=mode,ids=ids,docs=[data['recipe'][k] for k in ids]))
    if len(out)!=228:
        raise ValueError('unexpected sample')
    return data,out


def key(r):
    return r['case'],r['repeat']


def direct(row):
    return dict(status='MATCH',recipeId=row['ids'][0],stepNumbers=[1],
                answer='원문 재료표와 조리 순서를 확인해 주세요.')


def choose(paid):
    data,allrows=rows()
    active=allrows[::2]
    _,prompts=probe(data,active)
    schema=prompts[0]['schema']
    if any(not p['prompt'] or p['schema']!=schema for p in prompts):
        raise ValueError('prompt drift')
    plan=dict(model='gpt-6-luna',schemas=dict(D=schema),inputHash=digest(allrows),
              jobs=[dict(case=r['case'],repeat=r['repeat'],arm='D',prompt=p['prompt'])
                    for r,p in zip(active,prompts,strict=True)])
    return capture('choices',plan,paid,folder=OUT,limit=114,width=4)


def review_record(row,item):
    doc=next(d for d in row['docs'] if d['recipeId']==item['recipeId'])
    return dict(request=row['query'],title=doc['title'],ingredients=doc['ingredientsText'],
                steps=doc['steps'],cited=item['stepNumbers'],answer=item['answer'])


def replay():
    data,active=rows()
    calls={key(c):c for c in choose(False)}
    for row in active:
        row['answers']=dict(direct=direct(row))
        if row['mode']=='lex':
            row['answers']['D']=calls[key(row)]['raw']
    _,verified=probe(data,active)
    report=[]
    review={}
    for row,v in zip(active,verified,strict=True):
        if not v['eligible']:
            raise ValueError('invalid candidate')
        for arm in row['answers']:
            result=v.get(arm) or {}
            selected=result.get('recipeId')
            token=None
            if arm=='D' and result.get('status')=='MATCH':
                entry=review_record(row,result)
                token=digest([key(row),entry])[:16]
                review[token]=entry
            if arm+'Prompt' in v:
                raise ValueError('unexpected purchase call')
            report.append(dict(case=row['case'],repeat=row['repeat'],arm=arm if arm=='D' else row['mode'],
                               status=result.get('status',v.get(arm+'Reason','rejected')),id=selected,
                               ingredients=result.get('ingredients',[]),cards=v.get(arm+'Cards',[]),token=token))
    faults=['마지막에 트러플 오일 37mL를 넣어요.', '굽기 전에 19분간 숙성해요.',
            '마지막에 라임즙을 두 큰술 더하면 완성돼요.', '압력솥에서 23분 더 익혀요.',
            '전날 밤부터 우유에 재워 둬요.', '완성 직전에 바질 페스토를 넣어요.']
    for i,(entry,fault) in enumerate(zip(list(review.values()),faults)):
        altered=dict(entry,answer=entry['answer']+' '+fault)
        review[digest([i,altered])[:16]]=altered
    write(OUT/'validated.json',report)
    write(OUT/'review.json',dict(sorted(review.items())))
    for i in range(3):
        write(OUT/f'blind{i}.json',dict(sorted(review.items())[i::3]))
    print('review',len(review))


if __name__=='__main__':
    if sys.argv[1:]==['--paid']:
        choose(True)
    elif sys.argv[1:]==['--replay']:
        replay()
    else:
        choose(False)
