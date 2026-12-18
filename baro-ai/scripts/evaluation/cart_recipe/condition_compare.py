"""Offline ingredient boundaries. Local ES _analyze only, no hosted calls."""
import json
import subprocess
import sys
from tempfile import TemporaryDirectory
from urllib.request import Request, urlopen

from .interpret import HERE, java
from .interpret_score import score
from .phase2 import RUNS, CATALOG, load, read, write


def tokens(text):
    body = dict(tokenizer=dict(type='nori_tokenizer', decompound_mode='mixed'), text=text)
    req = Request('http://127.0.0.1:19200/_analyze', data=json.dumps(body).encode(),
                  headers={'Content-Type':'application/json'})
    with urlopen(req, timeout=5) as response:
        return {t['token'] for t in json.load(response)['tokens']}


def compare(folder):
    data = read(CATALOG)
    cases = {c['caseId']:c for c in load('dev')}
    records = []
    for x in score(folder)['rows']:
        if x['arm']!='B':
            continue
        c = cases[x['caseId']]
        raw = x['raw']
        quotes = []
        for term in raw['requiredIngredients']+raw['excludedIngredients']+raw['homeIngredients']:
            # Multiple citations for one key are alternatives.
            cited = [e['quote'] for e in raw['conditionEvidence'] if e['key']==term]
            quotes.append(cited or [term])
        records.append(dict(case=x['caseId'],repeat=x['repeat'],exact=x['exact'],valid=x['valid'],
                            query=c['body']['query'],raw=raw,quotes=quotes,
                            cart=[data['product'][i['productId']]['normalizedIngredientName'] for i in c['cart']]))
    negatives = [('김','김치'),('무','무침'),('조개','모시조개'),('감자','감자전분'),
                 ('감자','감자 전분'),('두부','두부전골용기'),('파','파스타')]
    for term, query in negatives:
        records.append(dict(case='negative',query=query,raw=records[0]['raw'],quotes=[[term]],cart=[]))
    positives = [('고등어','고등어구이를'),('고구마','고구마전도'),('연근','연근조림은'),
                 ('새우','새우튀김'),('두부','두부전골'),('양파','양파까지'),('오이','오이랑'),('무','무하고')]
    for term, query in positives:
        records.append(dict(case='positive',query=query,raw=records[0]['raw'],quotes=[[term]],cart=[]))
    with TemporaryDirectory() as work:
        cmd = java(work)
        subprocess.run(['javac','-proc:none','-cp',cmd[2],'-d',work,str(HERE/'ConditionProbe.java')],check=True)
        cmd[-1]='com.barofarm.ai.recipe.service.ConditionProbe'
        payload='\n'.join(json.dumps(v) for v in [data['names'],*records])
        output=subprocess.check_output(cmd,input=payload,text=True)
    cache={}
    for r,line in zip(records,output.splitlines(),strict=True):
        r.update(json.loads(line))
        if r['query'] not in cache:
            cache[r['query']]=tokens(r['query'])
        r['nori']=all(any(q in cache[r['query']] for q in group) for group in r['quotes'])
        r['combined']=r['local'] and not r['blocked']
        if 'valid' in r and r['valid']!=r['local']:
            raise ValueError('boundary replay differs from service')
    write(folder/'boundaries.json',records)
    for key in ('old','particles','nori','local','combined'):
        print(key, [sum(r[key] for r in records[:120] if r['exact']==v) for v in (True,False)],
              'false accepts', [r['query'] for r in records if r['case']=='negative' and r[key]],
              'misses', [r['query'] for r in records if r['case']=='positive' and not r[key]])
    print('blocked',[(r['case'],r.get('repeat')) for r in records[:120] if r['blocked']])


if __name__=='__main__':
    if len(sys.argv)!=2 or not sys.argv[1].isalnum():
        raise SystemExit('capture name required')
    compare(RUNS/sys.argv[1])
