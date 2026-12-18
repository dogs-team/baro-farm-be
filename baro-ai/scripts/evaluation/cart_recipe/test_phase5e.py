import unittest
from .phase5e_shop import enrich


class PurchaseIntentTest(unittest.TestCase):
    def setUp(self):
        self.row=dict(query='마늘은 깐 마늘만 살게',ids=['r'],products=[],
                      docs=[dict(recipeId='r',steps=['조리'],ingredientEvidence=[dict(key='마늘',quote='마늘 10g')])],
                      intent=dict(homeIngredients=[],excludedIngredients=[],requiredIngredients=['마늘']),
                      purchases=[dict(key='마늘',quote='깐 마늘만 살게',searchTerm='깐 마늘')])
        self.raw=dict(status='MATCH',recipeId='r',answer='조리',stepNumbers=[1])

    def ingredients(self,include=True):
        return enrich(self.row,self.raw,{},include)['ingredients']

    def test_form(self):
        item,=self.ingredients()
        self.assertEqual(item['purchaseFormQuote'],'깐 마늘만 살게')
        self.assertEqual(item['searchTerm'],'깐 마늘')

    def test_required_is_not_explicit(self):
        self.row['purchases']=[]
        self.assertEqual(self.ingredients(False),[])
        self.assertEqual(self.ingredients()[0]['purchaseFormQuote'],'')

    def test_missing_evidence(self):
        self.row['purchases'][0]['quote']='없는 구절'
        self.assertEqual(self.ingredients(),[])

    def test_home_or_excluded(self):
        for field in ['homeIngredients','excludedIngredients']:
            self.row['intent'][field]=['마늘']
            self.assertEqual(self.ingredients(),[])
            self.row['intent'][field]=[]

    def test_cart(self):
        self.row['products']=[dict(productId='a',term='마늘')]
        item,=self.ingredients()
        self.assertEqual(item['state'],'IN_CART')

    def test_no_confirmation_for_plain_purchase(self):
        self.row['purchases'][0]['searchTerm']='마늘'
        self.assertFalse(self.ingredients()[0]['purchaseFormQuote'])
