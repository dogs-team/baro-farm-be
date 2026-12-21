"""Offline v3 validation. The Git hook reads the index, never the working tree's data."""
from collections import Counter
import json
import subprocess
import sys

from .evidence import SET, load, read, digest, check_digest, check_split

COUNTS = {'dev':60, 'edge':10, 'final':30}
PREFIX = 'baro-ai/data/cart-recipe/golden/'


def validate(fetch=load):
    groups, seen, unknown = {}, set(), 0
    for split, size in COUNTS.items():
        cases = groups[split] = fetch(split)
        if len(cases)!=size:
            raise ValueError('case count: '+split)
        for case,label in zip(cases,fetch(split+'-labels'),strict=True):
            cid = case['caseId']
            if not cid or cid in seen or label['caseId']!=cid or label['inputHash']!=digest(case):
                raise ValueError('duplicate ID or stale label: '+cid)
            seen.add(cid)
            if split!='edge' and (set(case['body'])!={'query'} or not case['body']['query'].strip()):
                raise ValueError('query only: '+cid)
            for item in label['comparisons']:
                grade = item['proposedGrade']
                if grade is None:
                    unknown += 1
                elif type(grade)!=int or grade not in (0,1,2):
                    raise ValueError('invalid grade: '+cid)
    check_split(groups['dev']+groups['edge'],groups['final'])
    dev = {c['caseId'] for c in groups['dev']}
    pairs = set()
    for item in fetch('dev-review')['answers']:
        key = item['caseId'], item['recipeId']
        if key in pairs or key[0] not in dev or item['choice'] not in ('0','1','2'):
            raise ValueError('invalid review: '+str(key))
        pairs.add(key)
    if fetch('plan')['repeats']!=2:
        raise ValueError('v3 requires two repeats')
    return dict(cases=len(seen),unjudged=unknown)


def check_repeats(rows, ids, repeats, arms=(None,)):
    actual = Counter((r['case'],r['repeat'],r.get('arm')) for r in rows)
    expected = Counter((cid,i,a) for cid in ids for i in range(1,repeats+1) for a in arms)
    if actual!=expected:
        raise ValueError('missing, duplicate or unexpected repeats')


def verify_results(get, fetch):
    ids = {s:[c['caseId'] for c in fetch(s)] for s in ('dev','final')}
    for name in ('phase6','integrated-live'):
        result = get(name+'/result.json')
        if result is None:
            continue
        if name=='phase6':
            check_repeats(result['rows'],ids['final'],2,('old','new'))
        else:
            check_repeats(result['rows'],ids['final'],2,('new',))
            if set(result['requests'])!=set(result['plan']['inputs']):
                raise ValueError('incomplete result')
            for split,rows in result['requests'].items():
                if digest(fetch(split))!=result['plan']['inputs'][split]:
                    raise ValueError('result input drift')
                check_repeats(rows,ids[split],2)


def check(staged=False):
    if staged:
        def git(*args):
            return subprocess.check_output(['git',*args])
        paths = set(git('ls-files','--full-name','--',':(top)'+PREFIX).decode().splitlines())
        def source(path):
            return git('show',':'+PREFIX+path)
        def get(path):
            return json.loads(source(path)) if PREFIX+path in paths else None
        lock = json.loads(source('v3/lock.json'))
        def fetch(name):
            raw = source('v3/'+name+'.json')
            check_digest(lock['sha256'][name+'.json'],raw)
            return json.loads(raw)
    else:
        fetch = load
        def get(path):
            file = SET.parent/path
            return read(file) if file.exists() else None
    report = validate(fetch)
    verify_results(get,fetch)
    return report


if __name__=='__main__':
    if sys.argv[1:] not in ([],['--staged']):
        raise SystemExit('usage: python3 -m cart_recipe.integrity [--staged]')
    print(check(bool(sys.argv[1:])))
