import unittest
from .phase5d import plan, usable
from .phase5d_shop import anchored
from .phase5d_score import products


class Phase5DTest(unittest.TestCase):
    def setUp(self):
        self.row=dict(case='sample',repeat=1,ids=['1','2'],products=[dict(term='감자',productId='p')],
                      docs=[dict(recipeId=str(n),steps=['조리'],ingredientEvidence=[dict(key=k,quote=k)])
                            for n,k in enumerate(['배','감자'],1)])
        self.raw=dict(status='MATCH',answer='조리',recipeId='2',stepNumbers=[1])

    def test_steps(self):
        for value in [None,[],[''],['조리',' ']]:
            self.assertFalse(usable(dict(steps=value)))
        self.assertTrue(usable(dict(steps=['여러\n줄'])))

    def test_use_chosen_source(self):
        item=anchored(self.row,self.raw,{})
        self.assertEqual(item['ingredients'][0]['sourceText'],'감자')
        self.assertEqual(item['ingredients'][0]['cartId'],'p')
        self.assertFalse(item['ingredients'][0]['purchaseFormQuote'])

    def test_invalid_reference(self):
        for change in [dict(recipeId='3'),dict(stepNumbers=[]),dict(stepNumbers=[2])]:
            with self.assertRaises(ValueError):
                anchored(self.row,dict(self.raw,**change),{})

    def test_no_match(self):
        item=anchored(self.row,dict(status='NO_MATCH',answer='',recipeId='',stepNumbers=[]),{})
        self.assertEqual(item['ingredients'],[])

    def test_plan_preserves_payload(self):
        prompt='원문\n각 재료 sourceText 안내\n상품 [동일 입력]'
        schema=dict(properties=dict(ingredients={},answer={}),required=['ingredients','answer'])
        p=plan([self.row]*2,schema,[prompt]*2)
        self.assertEqual([j['arm'] for j in p['jobs']],['choose','D','D','choose'])
        self.assertEqual(p['jobs'][0]['prompt'],prompt)
        self.assertTrue(p['jobs'][1]['prompt'].endswith('상품 [동일 입력]'))
        self.assertIn('ingredients',schema['properties'])
        self.assertNotIn('ingredients',p['schemas']['D']['required'])

    def test_compare_product_identity(self):
        cards=[dict(ingredientName='마늘',products=[dict(productId=k) for k in ['a','b']])]
        changed=[dict(ingredientName='마늘',products=[dict(productId='a')])]
        self.assertNotEqual(products(cards),products(changed))
