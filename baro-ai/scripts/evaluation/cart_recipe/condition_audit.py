"""Local deterministic probes, separate from the sealed evaluation split."""
import json
import re
import subprocess
from tempfile import TemporaryDirectory

from .interpret import HERE, java
from .phase2 import RUNS, CATALOG, load, read, write


def cases(data):
    seen = {a['title'] for label in load('dev-labels') for a in label['comparisons']}
    names = {p.get('normalizedIngredientName') for p in data['product'].values()} - {None, ''}
    titles = set()
    for r in data['recipe'].values():
        title = r['title']
        if not re.fullmatch('[가-힣]+', title) or title in seen:
            continue
        keys = [k for k in r['ingredientKeys'] if k in names and len(k)>=2
                and title.startswith(k) and title!=k and k in r['ingredientsText']]
        if keys:
            titles.add((title, max(keys,key=len)))
    for title, name in sorted(titles):
        yield 'title', title+' 만드는 법 알려줘', name, []
    for suffix in ('이랑', '하고', '으로는', '까지', '만으로', '이라도', '이랑은', '부터', '도', '말고', '이나', '만큼'):
        yield 'particle', '버섯' + suffix, '버섯', []
    for sentence in [
            '당근은 빼고 만들어 줘', '당근 없이 볶아 줘', '당근은 안 쓰고 싶어', '당근 넣지 말고 만들어 줘',
            '당근은 제외해 줘', '당근만 빼 주세요', '당근 넣지 말아주세요', '당근 빼주세요',
            '당근은 넣지 마', '당근은 안 넣고 싶어', '당근은 내일 먹을 거니까 빼 줘', '당근 없는 요리로 부탁해']:
        yield 'omitted', sentence, '당근', ['당근']
        yield 'off_cart', sentence, '당근', ['감자']
    for sentence in [
            '당근은 넣어 줘', '당근 빼지 말고 만들어 줘', '당근을 빼고 싶지 않아', '당근은 꼭 넣어야 해',
            '당근 없이 못 먹어. 꼭 넣어 줘', '당근 없이 말고 당근 넣은 걸로', '당근을 빼고 싶지는 않아',
            '당근 없이 만드는 건 싫어', '당근을 빼고 싶었던 건 아니야', '당근 없이 먹는 건 별로라 꼭 넣어 줘',
            '당근은 안 쓰고 싶지 않아', '당근 없이 만들지 마']:
        yield 'not_excluded', sentence, '당근', ['당근']
    for quote,key in [('햇감자','감자'),('수미감자','감자'),('깐감자','감자'),('완숙토마토','토마토'),
                      ('다진 마늘','마늘'),('대란','달걀'),('찰옥수수','옥수수'),('흰 양파','양파')]:
        yield 'normalization', quote+' 없이 만들어줘', key, []


def run():
    data = read(CATALOG)
    records = []
    for kind,query,term,cart in cases(data):
        quote = query.split(' 없이')[0] if kind=='normalization' else term
        raw = dict(intent='RECOMMEND',items=[],homeIngredients=[],excludedTools=[],semanticQuery='',
                   requiredIngredients=[term] if kind in ('title', 'not_excluded') else [],
                   excludedIngredients=[term] if kind=='normalization' else [],
                   conditionEvidence=[dict(key=term,quote=quote)] if kind=='normalization' else [])
        records.append(dict(kind=kind,query=query,cart=cart,quotes=[[quote]],raw=raw))
    replay = [r for r in read(RUNS / 'interpret01/boundaries.json') if re.fullmatch(r'D[0-9]+', r['case'])]
    ids = {r['case'] for r in replay}
    pairs = {(r['case'], r['repeat']) for r in replay}
    if len(ids) != 60 or len(replay) != 120 or pairs != {(i, n) for i in ids for n in (1, 2)}:
        raise ValueError('Expected 60 development cases with two responses each')
    for row in replay:
        base = {key: row[key] for key in ('case', 'repeat', 'exact', 'query', 'cart', 'quotes', 'raw')}
        records.append(dict(base, kind='both'))
        records.append(dict(base, kind='evidence_only', cart=[]))
        records.append(dict(base, kind='cart_only', raw=dict(row['raw'], conditionEvidence=[])))
    with TemporaryDirectory() as work:
        cmd = java(work)
        # Replay the current service validator as well as the historical checks.
        result = subprocess.check_output(
            [*cmd, 'validate'], input='\n'.join(map(json.dumps, replay)), text=True)
        accepted = [line == 'validation=true' for line in result.splitlines()
                    if line.startswith('validation=')]
        for row, valid in zip((r for r in records if r['kind'] == 'both'), accepted, strict=True):
            row['acceptedA'] = valid
        subprocess.run(['javac','-proc:none','-cp',cmd[2],'-d',work,str(HERE/'ConditionProbe.java')],check=True)
        cmd[-1]='com.barofarm.ai.recipe.service.ConditionProbe'
        lines=subprocess.check_output(cmd,input='\n'.join(map(json.dumps,[data['names'],*records])),text=True)
    for row,line in zip(records,lines.splitlines(),strict=True):
        row.update(json.loads(line))
    for k in dict.fromkeys(r['kind'] for r in records):
        group=[r for r in records if r['kind']==k]
        if 'case' in group[0]:
            print(k, 'blocked', [(r['case'], r['repeat']) for r in group if r['blocked']])
            if k == 'both':
                for r, saved in zip(group, replay, strict=True):
                    r['acceptedC'] = r['acceptedA'] and not r['blocked']
                    if r['acceptedC'] != saved['combined'] or r['local'] != saved['local']:
                        raise ValueError(f"Replay changed for {r['case']} repeat {r['repeat']}")
                print('changed', [(r['case'], r['repeat']) for r in group
                                  if r['acceptedA'] != r['acceptedC']])
                for m in ('old', 'particles', 'local', 'acceptedA', 'acceptedC'):
                    print(m, 'passed exact / mismatched',
                          [sum(r[m] for r in group if r['exact'] == v) for v in (True, False)])
            continue
        print(k,len(group),{m:sum(r[m] for r in group) for m in ['old','particles','local','blocked']})
        print([r['query'] for r in group if r['local'] and k in ('particle','title') or r['blocked']])
    write(RUNS/'condition-audit.json',records)


if __name__=='__main__':
    run()
