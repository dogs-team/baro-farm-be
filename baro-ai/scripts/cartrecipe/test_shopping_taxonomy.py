import unittest

from prepare_catalog import mapping
from shopping_taxonomy import ROOT, assignments, category_rows, category_sql, load_shelves


class FixedCatalogTest(unittest.TestCase):
    def test_every_listing_selects_a_registered_second_level_shelf(self):
        shelves = load_shelves()
        rows = list(assignments(shelves))
        self.assertEqual(21257, len(rows))
        self.assertEqual(54, len(shelves))
        self.assertEqual(10, len({s.root for s in shelves.values()}))
        self.assertEqual(64, len(list(category_rows(shelves))))
        for _, _, shelf in rows:
            projection = shelf.projection()
            self.assertEqual(2, len(projection['productCategoryPathCodes']))
            self.assertEqual(projection['productCategoryPathCodes'][-1], projection['productCategoryCode'])

    def test_docker_bootstrap_seeds_the_identical_ids(self):
        sql = (ROOT / 'scripts/init-db/02-init-categories.sql').read_text()
        self.assertIn(category_sql(load_shelves()), sql)


    def test_seed_keeps_product_evidence_readable_without_indexing_its_contents(self):
        properties = mapping()['mappings']['properties']
        self.assertEqual({'type': 'object', 'enabled': False}, properties['ingredientNormalization'])
        self.assertEqual({'type': 'keyword'}, properties['normalizedIngredientName'])
        self.assertNotIn('recipeIngredientName', properties)
