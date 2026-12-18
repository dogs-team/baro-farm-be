import unittest
from .phase4 import fuse, search, check_version, bm25, quality
from .phase3 import candidates


class Phase4Test(unittest.TestCase):
    def test_eligibility(self):
        docs = [dict(recipeId=k,title=k,ingredientKeys=['감자'],stepIngredientKeys=s)
                for k,s in [('a',[]),('b',['달걀'])]]
        pool = candidates(docs,['감자'],{'excludedIngredients':['계란']},{'달걀':'계란'})
        self.assertEqual(fuse([x['id'] for x in pool], ['b','a'], ['b']), ['a'])

    def test_empty_skips_both(self):
        def unexpected(q):
            self.fail('unnecessary search')
        self.assertEqual(search(['b','a'],' ',unexpected,unexpected)[0], ['b','a'])
        self.assertEqual(search([], '국',unexpected,unexpected)[0], [])

    def test_version(self):
        with self.assertRaises(ValueError):
            check_version({'model':'v1'}, {'model':'v2'})

    def test_fallback(self):
        def failed(q):
            raise RuntimeError('unavailable')
        result, error = search(['a','b'],'국',None,failed)
        self.assertEqual((result,error), (['a','b'],'RuntimeError'))
        self.assertEqual(search(['a','b'],'국',lambda q:['b'],failed)[0], ['b','a'])

    def test_rank_and_missing(self):
        self.assertEqual(fuse(['a','b','c'], ['c']), ['c','a','b'])
        self.assertEqual(fuse(['a','b'], ['b','a']), ['a','b'])
        self.assertEqual(bm25({'a':['국'],'b':['밥']})(['국']), ['a'])

    def test_grades(self):
        m = quality(['a','b'],{'a':1,'b':2,'c':2})
        self.assertEqual((m['hit1'],m['hit3'],m['precision'],m['recall']), (0,1,1/3,0.5))
        self.assertLess(m['ndcg'],1)
        with self.assertRaises(ValueError):
            quality(['x'],{'a':2})
