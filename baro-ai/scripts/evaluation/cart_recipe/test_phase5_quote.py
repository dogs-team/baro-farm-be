import unittest
from .phase5_quote_grouped import variants
from .phase5_quote import display, plan, digest
from .phase5_quote_score import check_vote, purchase_violation, review, summarize


class QuoteTest(unittest.TestCase):
    def test_baseline_and_quote_see_same_evidence(self):
        r = dict(case='D11',repeat=1,arm='reason')
        ref = dict(r,prompt='old\n상품 [1]')
        old = dict(inputHash='h',model='m',schemas={'reason':{}},jobs=[ref])
        items = [r,dict(r,arm='quote')]
        prompts = [dict(prompt=ref['prompt'],schema={}),dict(prompt='recommendationReason\n상품 [1]',schema={'x':1})]
        self.assertEqual(len(plan(old,items,prompts)['jobs']),2)
        for i in range(2):
            bad = list(prompts)
            bad[i] = dict(bad[i],prompt=bad[i]['prompt']+'changed')
            with self.assertRaises(ValueError):
                plan(old,items,bad)

    def test_display_does_not_expand_excerpt(self):
        entry = dict(cited=[1],steps=['두부를 넣고 익힌다.'])
        raw = dict(evidence=[dict(stepNumber=1,quote='두부를 넣고')])
        self.assertEqual(display(entry,raw,'quote'),raw['evidence'])
        self.assertEqual(display(entry,raw,'reason')[0]['quote'],entry['steps'][0])
        raw['evidence'][0]['quote'] = '두부를  넣고'
        with self.assertRaises(ValueError):
            display(entry,raw,'quote')

    def test_rejected_calls_count_against_joint_not_grounding(self):
        row = dict(status='MATCH',ok=True,joint=True,grounded=True,sufficient=True,evaluated=True,ms=1,
                   spanCount=1,usd=.1,violation=False,duplicate=False,banned=False,input=1,output=1)
        rows = [row]*110+[dict(row,evaluated=False)]*2+[dict(row,status='STEP_QUOTE',ok=False,joint=False)]*2
        rows[:5] = [dict(row,grounded=False,sufficient=False,joint=False)]*5
        metrics = summarize(rows)
        self.assertTrue(metrics['meets95'])
        self.assertEqual(metrics['joint'],105)
        rows[5] = rows[0]
        self.assertFalse(summarize(rows)['meets95'])

    def test_duplicate_product_or_cart_ingredient(self):
        row = dict(ingredients=[dict(state='IN_CART',sourceText='감자')],cards=[
            dict(ingredientName='양파',products=[dict(productId='p')])])
        self.assertFalse(purchase_violation(row,set()))
        self.assertTrue(purchase_violation(row,{'p'}))
        row['cards'][0]['ingredientName'] = '감자'
        self.assertTrue(purchase_violation(row,set()))

    def test_preference_uses_shuffled_mapping_and_majority(self):
        pair = {'A': ('D03',1,'quote'), 'B': ('D03',1,'reason')}
        choices = {'A':{'answer':'a'},'B':{'answer':'b'}}
        rows = {k:dict(case='D03',repeat=1,arm=k[-1],id='r',status='MATCH',token=digest([{},choices[l]])[:20])
                for l,k in pair.items()}
        votes = [{'t':dict(A=[1,1],B=[1,0],pick=p,note='')} for p in 'ABA']
        wins, agreed = review(rows,{'t':dict(choices=choices)}, {'t':pair}, votes)
        self.assertEqual(wins, {'quote':1})
        self.assertEqual(agreed['preference'],0)
        with self.assertRaises(ValueError):
            review(rows,{'t':dict(choices=choices)}, {'t':pair}, votes[:2])
        choices['A']['answer'] = 'changed'
        with self.assertRaises(ValueError):
            review(rows,{'t':dict(choices=choices)}, {'t':pair}, votes)

    def test_same_step_replay_preserves_distinct_spans_only(self):
        first = dict(stepNumber=1, quote='양파를 절인다.')
        second = dict(stepNumber=1, quote='부추로 소를 만든다.')
        raw = dict(evidence=[first,second],recommendationReason='양파소박이')
        self.assertEqual(variants(raw)['span1'],dict(raw,evidence=[second]))
        self.assertEqual(len(raw['evidence']),2)
        for invalid in [[first], [first,first], [first,dict(second,stepNumber=2)]]:
            with self.assertRaises(ValueError):
                variants(dict(raw,evidence=invalid))

    def test_unpaired_outputs_do_not_get_a_preference_win(self):
        k = ('D01',1,'quote')
        rows = {k:dict(case='D01',repeat=1,arm='quote',status='MATCH',token=digest([{},{}])[:20])}
        votes = [{'t':dict(A=[1,v],pick='-',note='')} for v in (0,0,1)]
        wins,agreement = review(rows,{'t':dict(choices={'A':{}})}, {'t':{'A':k}}, votes)
        self.assertFalse(wins)
        self.assertFalse(rows[k]['sufficient'])
        self.assertEqual(agreement['grounded'],1)
        with self.assertRaises(ValueError):
            check_vote(dict(A=[0,1],pick='-',note=''),['A'])
