"""Budgeted model comparisons. Reuse completed batches only for an identical plan."""
from concurrent.futures import ThreadPoolExecutor
import json
import os
from time import monotonic, time
from urllib.request import Request, urlopen
from urllib.error import HTTPError

from .evidence import read, write
from .paid import authorize


def call(p,job):
    arm=job['arm']
    payload=dict(model=p['model'],reasoning_effort='none',store=False,
                 max_completion_tokens=512 if arm=='intent' else (384 if arm in ('short','explain') else 2048),
                 messages=[dict(role='user',content=job['prompt'])],
                 response_format=dict(type='json_schema',json_schema=dict(
                     name='RecipeInterpretation' if arm=='intent' else ('Explanation' if arm in ('short','explain') else 'RecipeChoice'),strict=True,schema=p['schemas'][arm])))
    req=Request('https://api.openai.com/v1/chat/completions',data=json.dumps(payload).encode(),
                headers={'Content-Type':'application/json','Authorization':'Bearer '+os.environ['OPENAI_API_KEY']})
    row={k:job[k] for k in ('case','repeat','arm')}
    row.update(start=time(),usd=None,raw=None)
    start=monotonic()
    try:
        with urlopen(req,timeout=15) as res:
            response=json.load(res)
        u=response['usage']
        row.update(model=response['model'],usage=u,usd=(u['prompt_tokens']+5*u['completion_tokens'])*.1/1e6)
        row['raw']=json.loads(response['choices'][0]['message']['content'])
    except HTTPError as e:
        row['error']=str(e.code)
    except (OSError,TypeError,KeyError,ValueError) as e:
        row['error']=type(e).__name__
    row.update(ms=round((monotonic()-start)*1000,2),end=time())
    return row


def capture(name,p,paid, *, folder, limit=240, width=2, budget=.20):
    folder.mkdir(parents=True, exist_ok=True)
    path=folder/(name+'.json')
    if path.exists() and read(path)!=p:
        raise ValueError('plan changed')
    if not path.exists():
        write(path,p)
    if not paid and not (folder/f'{name}-000.json').exists():
        print(name,len(p['jobs']))
        return []
    prior=[r for f in folder.glob('*-???.json') for r in read(f)] if paid else []
    if any(r.get('error') for r in prior):
        raise ValueError('review errors before continuing')
    permit = None
    results=[]
    with ThreadPoolExecutor(max_workers=width) as pool:
        for i in range(0,len(p['jobs']),width):
            f=folder/f'{name}-{i:03}.json'
            pair=p['jobs'][i:i+width]
            if f.exists():
                batch=read(f)
            else:
                if not paid or not os.environ.get('OPENAI_API_KEY'):
                    raise ValueError('incomplete capture')
                if len(prior)+len(pair)>limit or sum(r['usd'] for r in prior)>=budget:
                    raise ValueError('budget')
                if permit is None:
                    permit = authorize('phase5/'+folder.name+'/'+name, p)
                permit.reserve(len(pair))
                with f.open('x') as stream:
                    batch=list(pool.map(lambda job:call(p,job),pair))
                    permit.record([r['usd'] for r in batch])
                    json.dump(batch,stream,ensure_ascii=False)
                prior.extend(batch)
                if i%20==0:
                    print(name,len(prior),sum(r['usd'] or 0 for r in prior),flush=True)
            for j,r in zip(pair,batch,strict=True):
                if r.get('error') or any(r[k]!=j[k] for k in ('case','repeat','arm')):
                    raise ValueError('capture failure '+str(r.get('error')))
            results.extend(batch)
    return results
