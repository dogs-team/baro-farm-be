"""Same development retrieval, compare step references against exact excerpts."""
import sys
from .phase5 import RUNS, digest, probe, read, write
from .phase5_final import rows, key
from .phase5_reason import validate
from .phase5_brief import OUT as PRIOR, uid
from .phase5d import capture

OUT = RUNS / 'phase5-quote'
ARMS = ('reason', 'quote')


def prepare():
    old = read(PRIOR/'triples.json')
    data, inputs = rows()
    if old['inputHash'] != digest(inputs) or old['model'] != 'gpt-6-luna':
        raise ValueError('changed baseline')
    active = [r for r in inputs if r['mode'] == 'lex']
    items = [dict(r, arm=a, personalized=True, quoted=a == 'quote')
             for i,r in enumerate(active) for a in (ARMS if i%2 == 0 else ARMS[::-1])]
    if len(items) != 228 or len(set(map(uid, items))) != 228:
        raise ValueError('sample mismatch')
    _, prompts = probe(data, items)
    return data, items, plan(old, items, prompts)


def plan(old, items, prompts):
    refs = {key(j): j['prompt'] for j in old['jobs'] if j['arm'] == 'reason'}
    schemas = {'reason':old['schemas']['reason']}
    jobs = []
    for r,p in zip(items, prompts, strict=True):
        a = r['arm']
        ref = refs[key(r)]
        if p['schema'] != schemas.setdefault(a, p['schema']):
            raise ValueError('schema drift')
        text = p['prompt']
        if a == 'reason' and ref != text:
            raise ValueError('baseline drift')
        if a == 'quote' and ('recommendationReason' not in text or '\n상품 [' not in ref
                or text.partition('\n상품 [')[2] != ref.partition('\n상품 [')[2]):
            raise ValueError('changed candidate data')
        jobs.append(dict(case=r['case'], repeat=r['repeat'], arm=a, prompt=text))
    return dict(model=old['model'], schemas=schemas, inputHash=old['inputHash'], jobs=jobs)


def display(entry, raw, arm):
    if arm == 'reason':
        return [dict(stepNumber=n,quote=entry['steps'][n-1]) for n in entry['cited']]
    spans = raw['evidence']
    if [s['stepNumber'] for s in spans] != entry['cited']:
        raise ValueError('inconsistent references')
    for span in spans:
        text = entry['steps'][span['stepNumber']-1]
        if not span['quote'].strip() or span['quote'] not in text:
            raise ValueError('unverified quote')
    return spans


def export(data, items, calls):
    if [uid(c) for c in calls] != [uid(r) for r in items]:
        raise ValueError('changed pairs')
    records, entries = validate(data, items, calls)
    by_case = {}
    for r,c in zip(records,calls,strict=True):
        if r['token']:
            entry = entries[r['token']]
            shown = display(entry, c['raw'], r['arm'])
            source = {k:v for k,v in entry.items() if k not in ('cited','answer')}
            choice = dict(answer=entry['answer'], shown=shown)
            r['token'] = digest([source,choice])[:20]
            r['spanCount'] = len(shown)
            by_case.setdefault(key(r),[]).append((r,source,choice))
    sheets, mapping = {}, {}
    for k, results in by_case.items():
        grouped = {}
        for r, src, choice in results:
            grouped.setdefault(r['id'], []).append((r,src,choice))
        for rid, group in grouped.items():
            group.sort(key=lambda t:digest([k,t[0]['arm'],'display']))
            token = digest([k,rid,[x[0]['token'] for x in group]])[:16]
            sheets[token] = dict(group[0][1],choices={l:x[2] for l,x in zip('AB',group)})
            mapping[token] = {l:uid(x[0]) for l,x in zip('AB',group)}
    write(OUT/'validated.json',records)
    write(OUT/'blind.json',dict(sorted(sheets.items())))
    write(OUT/'mapping.json',mapping)
    print('answers',sum(map(len,mapping.values())),'paired',sum(len(x)==2 for x in mapping.values()))


if __name__ == '__main__':
    data, items, p = prepare()
    calls = capture('pairs',p,sys.argv[1:] == ['--paid'],folder=OUT,limit=228,width=2,budget=.15)
    if calls:
        print(len(calls),round(sum(x['usd'] for x in calls),7))
        export(data,items,calls)
