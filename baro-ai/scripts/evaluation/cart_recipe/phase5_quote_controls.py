"""Isolated offline corruption checks, excluded from model quality metrics."""
from collections import Counter
from .phase5_quote import OUT, read, write, probe, rows, uid, key


def controls(raw):
    first = raw['evidence'][0]
    return {
        'original': raw,
        'badId': dict(raw, recipeId='INVALID_ID'),
        'badStep': dict(raw, evidence=[dict(first,stepNumber=0)]),
        'badQuote': dict(raw, evidence=[dict(first,quote=first['quote']+' [없는 구절]')]),
        'badIngredient': dict(raw, ingredientQuotes=['[없는 재료]']),
        'badMeaning': dict(raw, recommendationReason='원문은 마지막에 트러플 오일 37mL를 넣으라고 안내합니다.'),
    }


def main():
    data, inputs = rows()
    valid = {uid(x) for x in read(OUT/'validated.json') if x['arm']=='quote' and x['status']=='MATCH'}
    calls = {key(x):x['raw'] for f in OUT.glob('pairs-???.json') for x in read(f) if uid(x) in valid}
    active = []
    for r in inputs:
        if r['mode']=='lex' and key(r) in calls:
            raw = calls[key(r)]
            source = data['recipe'][raw['recipeId']]
            if any('37mL' in s for s in source['steps']):
                raise ValueError('unexpected control ingredient')
            active.append(dict(r,quoted=True,personalized=True,answers=controls(raw)))
    if not active or len(active)!=len(valid):
        raise ValueError('wrong control sample')
    _, checked = probe(data,active)
    results = {arm:Counter((v.get(arm) or {}).get('status', v.get(arm+'Reason','rejected'))
                           for v in checked) for arm in active[0]['answers']}
    write(OUT/'controls.json',results)
    print(results)
    for a,expected in dict(original='MATCH',badId='SOURCE_ID',badStep='STEP_NUMBERS',
                           badQuote='STEP_QUOTE',badIngredient='INGREDIENT_QUOTE').items():
        if results[a] != {expected:len(active)}:
            raise ValueError('unexpected control '+a)


if __name__=='__main__':
    main()
