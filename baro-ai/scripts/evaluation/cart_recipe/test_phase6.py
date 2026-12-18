import unittest
from .phase6 import verify, paired, check_budget


class FinalTest(unittest.TestCase):
    def test_snapshot_and_split(self):
        row = dict(caseId='f', group='g', cart=[], body={})
        verify([row], [], 1, 1)
        with self.assertRaises(ValueError):
            verify([row], [], 2, 1)
        with self.assertRaises(ValueError):
            verify([row], [dict(row, caseId='d')], 1, 1)

    def test_failures_stay(self):
        rows = [dict(case='x', repeat=i, arm=a, ok=a=='new' and i==1)
                for i in [1,2] for a in ['old','new']]
        self.assertEqual(paired(rows,['x'],'ok'), [1,1,0])
        with self.assertRaises(ValueError):
            paired(rows[:-1],['x'],'ok')

    def test_stop(self):
        for count, usd in [(300,0),(290,.2)]:
            with self.assertRaises(ValueError):
                check_budget(count, usd, 1)

class ReviewTest(unittest.TestCase):
    def test_majority_and_blinding(self):
        from .phase6_score import blind, reviews
        rows=[dict(case='F',ids=['rid'],arm=a,status='MATCH',query='test',repeat=1,products=[],
                   choice=dict(recipeId='rid',answer='test',stepNumbers=[1])) for a in ['old','new']]
        sheets,mapping=blind(rows,{'recipe':{'rid':dict(steps=['step'],title='title',ingredients='',
                                                         ingredientsText='')}})
        self.assertNotIn('arm',sheets['1'])
        votes=[{'1':[2,'21','T']},{'1':[1,'20','B']},{'1':[2,'11','T']}]
        grades,stats=reviews(rows,sheets,mapping,votes)
        self.assertEqual((grades['F','rid'],stats['tie']),(2,1))
        self.assertEqual(sum(r['sufficient'] for r in rows),1)
        with self.assertRaises(ValueError):
            reviews(rows,sheets,mapping,votes[:2])
