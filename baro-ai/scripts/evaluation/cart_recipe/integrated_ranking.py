"""Read-only replay of development requests against the actual Java repository and local recipe alias."""
import json
import subprocess
from collections import Counter
from tempfile import TemporaryDirectory
from .interpret import HERE, java
from .phase2 import CATALOG, RUNS, SET, catalog_lock, read, write
from .phase4_es import api
from .phase4_es_score import labels, pool, source


def run():
    data = read(CATALOG)
    lock = read(SET/'lock.json')['catalog']
    if catalog_lock(data) != lock or sorted(api('/recipe/_alias')) != sorted(lock['index']):
        raise ValueError('source drift')
    rows = source()
    inputs = [dict(cart=r['cart'], excluded=r['input']['excludedIngredients'],
                   required=r['input']['requiredIngredients'], preference=r['input']['semanticQuery'])
              for r, _ in rows]
    with TemporaryDirectory() as work:
        cmd = java(work)
        subprocess.run(['javac','-proc:none','-cp',cmd[2],'-d',work,str(HERE/'RankingProbe.java')], check=True)
        cmd[-1] = 'RankingProbe'
        text = subprocess.check_output(cmd, input='\n'.join(map(json.dumps,[data['names'],*inputs])),text=True)
    ids = [json.loads(line[5:]) for line in text.splitlines() if line.startswith('DATA ')]
    grades = labels(pool(),'blind')
    judged = {cid for cid,_ in grades}
    results = []
    for (r,old), top in zip(rows, ids, strict=True):
        if len(top)>3 or len(set(top))!=len(top) or not set(top)<=set(old['ranks']['base']):
            raise ValueError('constraint violation')
        if not r['input']['semanticQuery'].strip() and top!=old['ranks']['base'][:3]:
            raise ValueError('unexpected order')
        values = [grades.get((r['case'],k)) for k in top]
        outcome = ('excluded' if r['case'] not in judged else 'hit' if 2 in values
                   else 'unknown' if None in values else 'miss')
        results.append(dict(case=r['case'], repeat=r['repeat'], ids=top, outcome=outcome,
                            changed=top!=old['ranks']['lex'][:3], violation=bool(set(top)&set(r['violations']))))
    if sorted(api('/recipe/_alias'))!=sorted(lock['index']):
        raise ValueError('alias changed')
    write(RUNS/'integrated-ranking.json',results)
    print(Counter(x['outcome'] for x in results), 'changed',sum(x['changed'] for x in results),
          'original condition violations',sum(x['violation'] for x in results))


if __name__=='__main__':
    run()
