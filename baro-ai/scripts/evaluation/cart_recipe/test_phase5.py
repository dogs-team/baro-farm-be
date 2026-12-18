import unittest
from .phase5 import fixed, choice, outcome, card_state


class Phase5Test(unittest.TestCase):
    def setUp(self):
        self.doc = dict(recipeId='a', title='국', steps=['끓인다'], ingredientsText='감자')
        self.row = dict(ids=['a','b'], docs=[self.doc,dict(self.doc, recipeId='b')])

    def test_pairs(self):
        self.assertEqual(fixed(self.row,'choose'), ['a','b'])
        self.assertEqual(fixed(self.row,'explain'), ['a'])
        with self.assertRaises(ValueError):
            fixed(dict(self.row,ids=['b','a']),'direct')

    def test_bad_id_or_step(self):
        for rid, step in [('c',1),('a',2)]:
            with self.assertRaises(ValueError):
                choice(self.row,'choose',dict(status='MATCH',recipeId=rid,stepNumbers=[step],answer='국'))

    def test_timeout(self):
        self.assertEqual(outcome('timeout',None),'timeout')
        self.assertEqual(outcome(None,None),'reject')

    def test_purchase(self):
        self.assertEqual(card_state('OK',[],True), 'missing')
        self.assertEqual(card_state('OK',[{'productId':'x'}],True,{'x'}), 'forbidden')
        self.assertEqual(card_state('OK',[],False), 'not_required')

    def test_recovery_is_not_timeout_success(self):
        from .phase5_report import paired
        rows = [dict(grades=[0,2],arms={'choose':dict(status='MATCH',grade=2,late=True)}),
                dict(grades=[2,0],arms={'choose':dict(status='NO_MATCH',grade=None,late=False)})]
        self.assertEqual(paired(rows,'choose')['rescued'],1)
        self.assertEqual(paired(rows,'choose')['lost'],1)
        self.assertEqual(paired(rows,'choose',True)['success'],0)
        self.assertEqual(paired(rows,'choose')['false_abstention'],1)

    def test_only_explanation_is_shortened(self):
        from .phase5 import explanation
        self.row['query']='감자국'
        self.doc['steps']=['가'*121,'두 번째']
        self.assertNotIn('가'*121,explanation(self.row,True))
        self.assertIn('두 번째',explanation(self.row,True))
        self.assertIn('가'*121,explanation(self.row,False))
        self.assertEqual(self.doc['steps'][0],'가'*121)

    def test_explanation_cannot_switch(self):
        parsed=choice(self.row,'explain',dict(recipeId='b',answer='설명',stepNumbers=[1]))
        self.assertEqual(parsed['recipeId'],'a')

    def test_home_and_cart_confirmation_are_distinct(self):
        from .phase5_score import server_fields
        row=dict(products=[dict(productId='p',term='달걀')],docs=[dict(
            ingredientEvidence=[dict(key='계란',quote='계란 1개'),dict(key='마늘',quote='마늘 1쪽')])])
        output=server_fields(row,{}, {'달걀':'계란'})
        self.assertEqual([x['sourceText'] for x in output['ingredients']], ['계란 1개'])
