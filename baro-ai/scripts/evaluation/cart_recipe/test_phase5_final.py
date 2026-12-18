import unittest
from .phase5_final import direct, review_record


class FinalTest(unittest.TestCase):
    def setUp(self):
        self.row=dict(ids=['r','s'],query='국물',docs=[
            dict(recipeId=rid,title=title,ingredientsText='감자',steps=['끓인다'])
            for rid,title in [('r','국'),('s','탕')]])

    def test_direct(self):
        self.assertEqual(direct(self.row)['recipeId'],'r')

    def test_grounding_is_blind(self):
        item=review_record(self.row,dict(recipeId='s',stepNumbers=[1],answer='끓인다'))
        self.assertEqual(item['title'],'탕')
        self.assertEqual(set(item),{'request','title','ingredients','steps','cited','answer'})
