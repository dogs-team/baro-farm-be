import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from . import run
from .integrated_score import paired_success, purchase, score_cards, sheets_for, normalize


class IntegratedEvaluationTest(unittest.TestCase):
    def test_cost_only_pairs_successes_with_full_usage(self):
        def sample(i,reason,**usage):
            return dict(http=200, cart={}, request={'query':'국'}, caseId='D01',repeat=i,elapsedMs=300,response=dict(reason=reason, missingRecommendations=[]),
                        trace=dict(models=[dict(attempted=True,**usage)]))
        old = [sample(1,'OK',costUSD=.002),sample(2,'OK',costUSD=.003)]
        new = [sample(2,'OK'),sample(1,'OK',costUSD=.001)]
        self.assertEqual(paired_success(old,new)['usd'],[.002,.001])
        new[1]['response']['reason']='GENERATION_FAILED'
        self.assertEqual(paired_success(old,new)['count'],0)

    def test_stock_and_card_checks_are_separate(self):
        item = dict(productId='p',productName='생고사리',price=100)
        card = dict(ingredientName='말린 고사리',products=[item])
        response = dict(ingredientMatches=[dict(sourceText='말린 고사리',state='NOT_FOUND_IN_CART')],
                        missingRecommendations=[card,card])
        result = purchase([dict(response=response,cart={})],
                          {'p':dict(id='p',name='생고사리',price=100,stock=False,status="ON_SALE")})
        self.assertEqual((result['distinct'],result['shown'],result['repeated']),(1,2,1))
        self.assertEqual((result['noStock'],result['unlinked'],result['mismatch']),(2,0,0))

    def test_shared_votes_count_each_shown_product(self):
        card = dict(ingredientName='말린 고사리',products=[
            dict(productName=name,productCategoryName='나물') for name in ['건고사리','생고사리']])
        rows = [dict(case='A',repeat=i,query='나물',products=[],ids=['R'],status='MATCH',
                     choice=dict(recipeId='R',answer='a',stepNumbers=[1]),cards=[card]) for i in (1,2)]
        sheets,mapping = sheets_for(rows,dict(recipe={'R':dict(title='t',ingredientsText='a',steps=['s'])}))
        votes = [{'1':[2,'22','',v]} for v in ['20','20','11']]
        stats = score_cards(rows,sheets,mapping,votes)
        self.assertEqual((stats['items'],stats['2'],stats['0'],stats['hasSuitable']),(2,2,2,2))
        votes[0]['1'][3]='2'
        with self.assertRaises(ValueError):
            score_cards(rows,sheets,mapping,votes)

    def test_response_must_match_actual_source(self):
        d = dict(reason='OK',source=dict(recipeId='R'),recipeName='t',ingredients='a',
                 evidenceSteps=[dict(number=1,text='changed')])
        with self.assertRaisesRegex(ValueError,'source mismatch'):
            normalize(dict(trace={},response=d,caseId='F01'),{},
                      dict(recipe={'R':dict(title='t',ingredientsText='a',steps=['s'])}))

    def test_cost_excludes_requests_with_one_missing_call_cost(self):
        def sample(repeat, calls):
            return dict(http=200, cart={}, request={'query':'국'}, caseId='D01', repeat=repeat, elapsedMs=250,
                        response=dict(reason='OK', missingRecommendations=[]), trace=dict(models=calls))

        known = dict(attempted=True, costUSD=.002)
        missing = dict(attempted=True)
        baseline = [sample(1, [known]), sample(2, [known])]
        current = [sample(1, [known, missing]), sample(2, [known, known, dict(attempted=False)])]
        self.assertEqual(paired_success(baseline, current),
                         dict(count=1, usd=[.002, .004], medianMs=[250, 250]))

    def test_two_suitable_products_for_one_ingredient_count_once(self):
        def card(ingredient, names):
            return dict(ingredientName=ingredient, products=[
                dict(productName=name, productCategoryName='채소') for name in names])

        rows = [dict(cards=[card('감자', ['감자 A', '감자 B']), card('양파', ['양파 C'])])]
        sheets = {'1': dict(cards=[('감자', '감자 A', '채소'), ('감자', '감자 B', '채소'),
                                   ('양파', '양파 C', '채소')])}
        mapping = {'1': (None, None, [0])}
        ballots = [{'1': [None, None, None, vote]} for vote in ['220', '221', '112']]
        stats = score_cards(rows, sheets, mapping, ballots)
        self.assertEqual(rows[0]['productMarks'], [2, 2, 1])
        self.assertEqual(stats['hasSuitable'], 1)

    def test_paired_samples_require_unique_matching_inputs(self):
        row = dict(caseId='D', repeat=1, request={'query':'국'}, cart={'p':1}, http=200,
                   elapsedMs=2, response=dict(reason='OK', missingRecommendations=[]), trace=dict(models=[dict(attempted=True,costUSD=.1)]))
        for group in [[row,row], [dict(row,request={'query':'죽'})], [dict(row,cart={'p':2})]]:
            with self.subTest(group=group), self.assertRaises(ValueError):
                paired_success([row],group)
        unknown = dict(row, trace=dict(models=[dict(attempted=True, costUSD=None)]))
        self.assertEqual(paired_success([row],[unknown]), dict(count=0))

    def test_step_numbers_use_one_based_integer_positions(self):
        data = dict(recipe={'r':dict(title='t',ingredientsText='a',steps=['first','last'])})
        response = dict(reason='OK',source=dict(recipeId='r'),recipeName='t',ingredients='a',
                        answer='test',missingRecommendations=[])
        row = dict(trace={'models':[]},caseId='D',repeat=1,response=response,request={'query':'a'},elapsedMs=1)
        for number, text in [(0,'last'),(-1,'first'),(3,'last'),(True,'first'),('1','first')]:
            response['evidenceSteps'] = [dict(number=number,text=text)]
            with self.subTest(number=number), self.assertRaisesRegex(ValueError,'source mismatch'):
                normalize(row, {'D':dict(cart=[])}, data)
        response['evidenceSteps'] = [dict(number=1,text='first'),dict(number=2,text='last')]
        self.assertEqual(normalize(row, {'D':dict(cart=[])}, data)['choice']['stepNumbers'],[1,2])

    def _choose_models(self, attempts, tokens):
        row = {"status": "RECEIVED", "traceId": "t", "cart": {},
               "response": {"reason": "GENERATION_FAILED", "missingRecommendations": []}}
        trace = {"models": [{"stage": "choose", "attempted": True} for _ in range(attempts)],
                 "logs": [f"recipe.model type=SourceSelection model=m promptTokens={n} completionTokens=1"
                          for n in tokens]}
        with TemporaryDirectory() as folder:
            path = Path(folder)
            (path / "t.json").write_text(json.dumps(trace), encoding="utf-8")
            run.enrich(row, path, {})
        return row["trace"]["models"]

    def test_single_choose_keeps_usage(self):
        model, = self._choose_models(1, [10])
        self.assertEqual(model["prompt"], 10)
        self.assertEqual(model["completion"], 1)
        self.assertEqual(model["costUSD"], .0000015)

    def test_repeated_choose_uses_each_log_in_order(self):
        models = self._choose_models(2, [10, 30])
        self.assertEqual([m["prompt"] for m in models], [10, 30])
        self.assertEqual([m["completion"] for m in models], [1, 1])
        self.assertEqual([m["costUSD"] for m in models], [.0000015, .0000035])

    def test_one_log_for_two_choose_attempts_is_unassigned(self):
        models = self._choose_models(2, [10])
        self.assertEqual(len(models), 2)
        for model in models:
            for field in ("prompt", "completion", "costUSD"):
                self.assertIsNone(model.get(field))
