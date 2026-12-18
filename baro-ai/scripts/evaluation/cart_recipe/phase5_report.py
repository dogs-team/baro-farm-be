"""Quality counts use paired requests. The 3 s cutoff is a simulation, not a service timing."""
from collections import Counter
from math import ceil
from statistics import median
from .phase2 import RUNS, read, write
from .phase5_score import ALL, DIR, batches


def percentile(xs):
    return [round(median(xs),2),round(sorted(xs)[ceil(.95*len(xs))-1],2)] if xs else None


def paired(rows, arm, cutoff=False):
    counts=Counter()
    for r in rows:
        if r['grades'] is None:
            continue
        a=r['arms'][arm]
        first=r['grades'][0]==2
        success=a['grade']==2 and not (cutoff and a['late'])
        counts['total']+=1
        counts['success']+=int(success)
        counts['rescued' if success and not first else 'lost' if first and not success
               else 'kept' if first else 'both_failed']+=1
        if not success and first:
            counts['lost_'+('late' if cutoff and a['late'] else a['status'])]+=1
        if a['status']=='NO_MATCH':
            counts['false_abstention' if 2 in r['grades'] else 'correct_abstention']+=1
        if 2 not in r['grades'] and a['status']=='MATCH':
            counts['served_without_suitable']+=1
    return dict(counts)


def stats(rows, results, arm):
    active=[r for r in rows if r['ids']]
    calls=[r for r in results.values() if r['arm']==arm]
    values=[r['arms'][arm] for r in active]
    valid=[v for v in values if v['status']=='MATCH']
    raw=[r for r in calls if r.get('raw') and r['raw'].get('status')!='NO_MATCH']
    used=[r['usage'] for r in calls if r.get('usage')]
    charge=sum(r['usd'] or 0 for r in calls)
    return dict(quality=paired(rows,arm), timely=paired(rows,arm,True),
                rawSuccess=sum(v['rawGrade']==2 for v in values),
                rejectedCorrect=sum(v['rawGrade']==2 and v['grade']!=2 for v in values),
                rejectedReasons=Counter(v['rejection'] for v in values if v['rejection']),
                preference=paired([r for r in rows if r['semantic']],arm),
                noPreference=paired([r for r in rows if not r['semantic']],arm),
                first=paired([r for r in rows if r['repeat']==1],arm),
                second=paired([r for r in rows if r['repeat']==2],arm),
                status=Counter(v['status'] for v in values), violations=sum(v['violation'] for v in valid),
                missingCards=Counter(v['card'] for v in valid),
                missingTargets=sum(len(v['targets']) for v in valid),
                displayed=sum(len(v['cards']) for v in valid),
                matched=len(valid),generated=len(raw),late=sum(v['late'] for v in values),
                callCount=len(calls),unknownCost=len(calls)-len(used),usd=round(charge,7),
                input=sum(u['prompt_tokens'] for u in used),output=sum(u['completion_tokens'] for u in used),
                stageMs=percentile([v['ms'] for v in values]) if calls else None,
                templateCheckMs=percentile([v['templateMs']+v['checkMs'] for v in values]),
                combinedMs=percentile([r['interpretationMs']+r['arms'][arm]['ms'] for r in rows]),
                combinedKnownUSD=round(sum(r['interpretationUsd'] for r in rows)+charge,7))


def faults():
    history=read(RUNS/'v3base01/rows.json')
    expectations={'E05':('products:IllegalStateException','OK'),
                  'E06':('choose:timeout','GENERATION_FAILED'),'E09':('interpret:timeout','GENERATION_FAILED')}
    out=Counter()
    for row in history:
        cid=row['caseId']
        if cid not in expectations:
            continue
        error,status=expectations[cid]
        response=row['response']
        if error not in row['trace']['failures'] or response['reason']!=status or response['missingRecommendations']:
            raise ValueError('edge regression')
        if (cid=='E05')!=bool(response['recipeName'] and response['ingredientMatches']):
            raise ValueError('source regression')
        out[cid]+=1
    if out!=Counter(dict.fromkeys(expectations,2)):
        raise ValueError('missing faults')
    return out


def report(rows, results):
    summary={arm:stats(rows,results,arm) for arm in ALL}
    matched=[r for r in rows if all(r['arms'][a]['status']=='MATCH' for a in ('explain','short'))]
    summary['length']=dict(paired=len(matched),sameUsed=sum(
        r['arms']['explain']['used']==r['arms']['short']['used'] for r in matched),
        sameSteps=sum(set(r['arms']['explain']['steps'])==set(r['arms']['short']['steps']) for r in matched))
    plan=read(DIR/'plan.json')
    prompts={(j['case'],j['repeat'],j['arm']):j['prompt'] for j in plan['jobs']}
    changed=[r for r in rows if r['ids'] and prompts[r['case'],r['repeat'],'short']!=prompts[r['case'],r['repeat'],'explain']]
    summary['shortened']=dict(n=len(changed))
    for a in ('explain','short'):
        calls=[cap for (cid,rep,arm),cap in results.items() if arm==a and
               any((r['case'],r['repeat'])==(cid,rep) for r in changed)]
        summary['shortened'][a]=dict(tokens=sum(c['usage']['prompt_tokens'] for c in calls if 'usage' in c),
            latency=percentile([c['ms'] for c in calls]),match=sum(r['arms'][a]['status']=='MATCH' for r in changed))
    summary['diagnostic']=dict(recovered=sum(r['diagnostic'] and r['arms']['choose']['status']!='MATCH'
                                            and r['arms']['choose']['rawGrade']==2 for r in rows),
                               lost=sum(not r['diagnostic'] and r['arms']['choose']['grade']==2 for r in rows))
    summary['shared']=dict(interpretationMs=percentile([r['interpretationMs'] for r in rows]),
                            interpretationUSD=round(sum(r['interpretationUsd'] for r in rows),7),
                            active=sum(bool(r['ids']) for r in rows),
                            rescuePossible=sum(bool(r['grades']) and r['grades'][0]!=2 and 2 in r['grades'] for r in rows))
    summary['faults']=faults()
    return summary


if __name__=='__main__':
    _, cap=batches(False)
    rows=read(DIR/'validated.json')
    summary=report(rows,cap)
    write(DIR/'report.json',summary)
    for arm in ALL:
        print(arm,summary[arm]['quality'],summary[arm]['timely'])
