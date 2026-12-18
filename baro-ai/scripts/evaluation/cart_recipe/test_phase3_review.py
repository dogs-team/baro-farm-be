import unittest
from .phase3_review import merge, paired, merchandise


class ReviewTest(unittest.TestCase):
    def test_does_not_overwrite_grade(self):
        with self.assertRaises(ValueError):
            merge({'D01': {'x': 1}}, [dict(caseId='D01', recipeId='x', grade=2)], set())

    def test_ungraded_is_not_a_miss(self):
        top = [{'id':'x'}]
        with self.assertRaises(ValueError):
            paired([dict(case='D01', top=dict(id=top, missing=top))], {'D01': {}}, 1)

    def test_name_link_is_not_stock(self):
        p = dict(productId='x', productName='대란', status='ON_SALE', price=5,
                 normalizedIngredientName='달걀')
        self.assertEqual(merchandise([p, dict(p, status='SOLD_OUT', normalizedIngredientName='굴')],
                                     {'달걀':'계란'}), {'계란'})
