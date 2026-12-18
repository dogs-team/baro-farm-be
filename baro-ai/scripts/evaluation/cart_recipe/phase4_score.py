"""Join independent files only after retrieval. Export a method-blind review pool."""

from math import ceil
from statistics import mean

from .phase4 import MODES, quality, check_version
from .phase2 import CATALOG, RUNS, SET, digest, load, read, write


def inputs():
    data = read(CATALOG)['recipe']
    previous = read(RUNS/'phase3.json')
    variants = {}
    for name in ('full','title'):
        run = read(RUNS/f'phase4-{name}.json')
        check_version(run['source'],digest(previous))
        variants[name] = run['rows']
        for r,prev in zip(run['rows'],previous['rows'],strict=True):
            check_version((r['case'],r['repeat']),(prev['case'],prev['repeat']))
            basket = {x['id']:x['score']/x['cartSize'] for x in prev['pool']}
            r['use'] = {}
            for method,ids in r['ranks'].items():
                check_version(sorted(ids), sorted(basket))
                if ids:
                    r['use'][method] = basket[ids[0]]
    cases = {c['caseId']: c['body']['query'] for c in load('dev')}
    grades = {c['caseId']:{x['recipeId']:x['proposedGrade'] for x in c['comparisons']}
              for c in load('dev-labels') if c['expectedReason']=='OK'}
    for x in read(SET.parent/'phase3-dev-provisional.json')['reviews']:
        doc = data[x['recipeId']]
        check_version(x['sourceHash'],digest([cases[x['caseId']],doc['ingredientsText'],doc['steps']]))
        grades[x['caseId']][x['recipeId']] = x['grade']
    pool = sorted({(r['case'],k) for rows in variants.values() for r in rows if r['case'] in grades
                   for ids in r['ranks'].values() for k in ids[:3]})
    blind = [dict(case=i,id=k,request=cases[i],title=data[k]['title'],ingredients=data[k]['ingredientsText'],
                  steps=data[k]['steps']) for i,k in pool if k not in grades[i]]
    return variants, grades, blind


def summarize(rows, grades, mode):
    graded = [quality(r['ranks'][mode], grades[r['case']]) for r in rows if r['case'] in grades]
    timings = sorted(r['times'][mode] for r in rows)
    return dict(use=round(mean(r['use'][mode] for r in rows if r['use']),5), n=len(graded), hit1=sum(x['hit1'] for x in graded), hit3=sum(x['hit3'] for x in graded),
                **{key:round(mean(x[key] for x in graded),5) for key in ('precision','recall','ndcg')},
                violations=sum(bool(set(r['ranks'][mode][:3]) & set(r['violations'])) for r in rows),
                empty=sum(not r['ranks'][mode] for r in rows), failures=sum(mode in r['errors'] for r in rows),
                p95=round(timings[ceil(len(timings)*.95)-1],3))


def score():
    variants, grades, blind = inputs()
    write(RUNS/'phase4-blind.json',blind)
    labels = SET.parent/'phase4-dev-provisional.json'
    if not labels.exists():
        print('pending',len(blind))
        return
    notes = read(labels)
    check_version(notes['source'],digest(blind))
    for x,n in zip(blind,notes['reviews'],strict=True):
        check_version((x['case'],x['id']),(n['case'],n['id']))
        if n['grade'] not in (0,1,2):
            raise ValueError('Invalid grade')
        grades[x['case']][x['id']] = n['grade']
    human = {i:dict(v) for i,v in grades.items()}
    for q in load('dev-review')['answers']:
        human[q['caseId']][q['recipeId']] = int(q['choice'])
    report = {}
    for name, rows in variants.items():
        report[name] = {}
        for key, subset in [('all',rows),('ai',rows),('active',[r for r in rows if r['query'].strip()]),
                            ('exact',[r for r in rows if r['exact']]),('first',[r for r in rows if r['repeat']==1]),
                            ('second',[r for r in rows if r['repeat']==2])]:
            report[name][key] = {m:summarize(subset, grades if key=='ai' else human,m) for m in MODES}
    write(RUNS/'phase4-score.json',report)
    for m,stats in report['full']['all'].items():
        print(m,stats)


if __name__ == '__main__':
    score()
