import unittest
from .phase3 import candidates, rank, hit, compare


def recipe(name, keys, steps=()):
    return dict(recipeId=name, title=name, ingredientKeys=keys, stepIngredientKeys=steps)


class RankingTest(unittest.TestCase):
    def test_alias_and_quantity(self):
        docs = [recipe('a', ['계란', '달걀']), recipe('b', ['육우육포']), recipe('c', ['감자전분'])]
        pool = candidates(docs, ['달걀', '달걀', '계란', '소고기'], {}, {'달걀': '계란'})
        self.assertEqual([(r['id'], r['score']) for r in pool], [('a', 1)])
        self.assertFalse(candidates(docs, ['육우육포', '감자전분'], {'requiredIngredients': ['감자']}, {}))

    def test_before_cutoff(self):
        docs = [recipe(i, ['감자', i, '물']) for i in 'abc'] + [recipe('d', ['감자'])]
        pool = candidates(docs, ['감자'], {}, {})
        self.assertEqual(rank(pool, 'id')[0]['id'], 'a')
        for policy in ('coverage', 'missing'):
            self.assertEqual(rank(pool, policy)[0]['id'], 'd')

    def test_filter_and_home(self):
        docs = [recipe('a', ['감자'], ['계란']), recipe('b', ['감자', '마늘'])]
        raw = dict(excludedIngredients=['달걀'], homeIngredients=['마늘'])
        rows = candidates(docs, ['감자', '계란'], raw, {'달걀': '계란'})
        self.assertEqual([(r['id'], r['score'], r['missing'], r['cartSize']) for r in rows],
                         [('b', 1, [], 1)])

    def test_unknown_and_empty(self):
        top = [{'id': 'a'}, {'id': 'b'}]
        self.assertIsNone(hit(top, {'b': 1}))
        self.assertFalse(hit([], {}))
        self.assertTrue(hit(top, {'b': 2}))

    def test_validation_is_separate(self):
        rows = [dict(acceptedA=True, acceptedC=False, exact=False),
                dict(acceptedA=True, acceptedC=False, exact=True)]
        self.assertEqual(compare(rows), dict(caught=1, overblocked=1))

    def test_potato_and_onion(self):
        docs = [recipe('a', ['감자', '어묵', '간장', '마늘']),
                recipe('b', ['감자', '어묵', '양파'])]
        raw = {'requiredIngredients': ['감자', '어묵']}
        one = candidates(docs, ['감자'], raw, {})
        two = candidates(docs, ['감자', '양파'], raw, {})
        self.assertEqual([x['score'] for x in one], [1, 1])
        self.assertEqual([x['score'] for x in two], [1, 2])
        self.assertIn('양파', one[1]['missing'])
        self.assertNotIn('양파', two[1]['missing'])
        self.assertEqual(rank(one, 'id')[0]['id'], 'a')
        self.assertEqual(rank(two, 'id')[0]['id'], 'b')

    def test_home_can_make_tie_breakers_disagree(self):
        docs = [recipe('a', ['감자', '소금', '식초']),
                recipe('b', ['감자', '마늘', '양파', '간장', '물', '깨'])]
        rows = candidates(docs, ['감자'], {'homeIngredients': ['마늘', '양파']}, {})
        self.assertEqual(rank(rows, 'coverage')[0]['id'], 'b')
        self.assertEqual(rank(rows, 'missing')[0]['id'], 'a')
