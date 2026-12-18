"""Paid C/D pairs, then isolated shopping controls. No retries."""
import sys
from copy import deepcopy
from .batch import capture
from .phase5 import RUNS, DIR, inputs, digest, read

OUT = RUNS/'phase5d'


def slim(prompt):
    head, sep, rest = prompt.partition('\n각 재료 sourceText')
    _, marker, payload = rest.partition('\n상품 [')
    if not sep or not marker:
        raise ValueError('changed prompt')
    return (head.replace('stepNumbers와 ingredients가','stepNumbers가')
            .replace('아래 구매 검색어에만 적용하고','별도 처리하므로')
            .replace(' quote를 그대로 인용한다.', '') + '\n' + marker + payload)


def usable(doc):
    return bool(doc.get('steps')) and all(s and s.strip() for s in doc['steps'])


def plan(rows, schema, prompts):
    small=deepcopy(schema)
    del small['properties']['ingredients']
    small['required'].remove('ingredients')
    jobs=[]
    for i,(row,p) in enumerate(zip(rows,prompts,strict=True)):
        if not all(map(usable,row['docs'])):
            raise ValueError('missing steps, regenerate both candidate sets')
        for arm in (('choose','D') if i%2==0 else ('D','choose')):
            jobs.append(dict(case=row['case'],repeat=row['repeat'],arm=arm,
                             prompt=p if arm=='choose' else slim(p)))
    return dict(model='gpt-6-luna',schemas=dict(choose=schema,D=small),jobs=jobs,inputHash=digest(rows))


def main(paid):
    data,rows=inputs()
    prev=read(DIR/'plan.json')
    if digest(rows)!=prev['inputHash']:
        raise ValueError('input drift')
    active=[r for r in rows if r['ids']]
    prompts=[j for j in prev['jobs'] if j['arm']=='choose']
    if len(active)!=114 or any((r['case'],r['repeat'])!=(j['case'],j['repeat'])
                              for r,j in zip(active,prompts,strict=True)):
        raise ValueError('pair drift')
    p=plan(active,prev['schemas']['choose'],[j['prompt'] for j in prompts])
    return data,active,capture('pairs',p,paid,folder=OUT)


if __name__=='__main__':
    main(sys.argv[1:]==['--paid'])
