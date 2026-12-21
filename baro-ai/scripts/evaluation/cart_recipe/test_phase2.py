import unittest
from . import phase2_score as p


class Phase2Test(unittest.TestCase):
    def test_hash_drift(self):
        with self.assertRaises(ValueError):
            p.check_digest("abc", b"modified")

    def test_split_cannot_share_a_product_or_query(self):
        a = dict(caseId="D", group="d", cart=[dict(productId="a")], body=dict(query="따뜻한 국"))
        b = dict(a, caseId="F", group="f")
        for c in [dict(b, body=dict(query="국")), dict(b, cart=[], body=dict(query="따뜻한국"))]:
            with self.assertRaises(ValueError):
                p.check_split([a], [c])

    def test_timeout_is_not_absence(self):
        row = dict(status="RECEIVED", response=dict(reason="NO_RECIPE_MATCH"),
                   trace=dict(failures=["choose:timeout"]))
        self.assertEqual(p.grade(row, dict(expectedReason="NO_RECIPE_MATCH")), "CHOICE_FAILURE")

    def test_unseen_is_not_wrong(self):
        row = dict(status="RECEIVED", response=dict(reason="OK", source=dict(recipeId="b"),
                   missingRecommendations=[]), trace=dict(candidates=["b"], offered=["b"]))
        label = dict(expectedReason="OK", comparisons=[], forbiddenPurchaseProductIds=[])
        self.assertEqual(p.grade(row, label), "UNREVIEWED")

    def test_alias_does_not_reverse_a_negation(self):
        label = dict(requiredIngredients=[], excludedIngredients=['계란'])
        aliases = {'달걀': '계란'}
        self.assertTrue(p.matches(dict(label, excludedIngredients=['달걀']), label, aliases))
        self.assertFalse(p.matches(dict(requiredIngredients=['달걀'], excludedIngredients=[]), label, aliases))

    def test_no_automatic_absence_without_exhaustive_review(self):
        row = dict(status='RECEIVED', response=dict(reason='NO_RECIPE_MATCH'))
        label = dict(expectedReason='NO_RECIPE_MATCH')
        self.assertEqual(p.grade(row, label), 'UNPROVEN_ABSENCE')
        self.assertEqual(p.grade(row, dict(label, exhaustive=True)), 'EXPECTED_HOLD')

    def test_live_separates_reversal_and_missing_output(self):
        label = dict(requiredIngredients=['감자'], excludedIngredients=['계란'])
        raw = dict(requiredIngredients=['감자', '달걀'], excludedIngredients=[])
        rows = [dict(caseId='D01', trace=dict(raw=value, models=[dict(
            stage='interpret', attempted=True, ms=12)])) for value in (raw, None)]
        metrics = p.live_metrics(rows, {'D01': label}, {'달걀':'계란'})
        self.assertEqual(metrics['opposite'], 1)
        self.assertEqual(metrics['missingOutput'], 1)
        self.assertEqual(metrics['consistent'], 0)
        self.assertEqual(metrics['unknownUsage'], 2)
        self.assertEqual(metrics['requiredIngredients'], [1, 2])
        self.assertEqual(metrics['excludedIngredients'], [0, 2])

    def test_live_exact_alias_repeat(self):
        label = dict(requiredIngredients=['감자'], excludedIngredients=['계란'])
        other = dict(label, excludedIngredients=['달걀'])
        rows = [dict(caseId='D01', trace=dict(raw=value)) for value in (label, other)]
        metrics = p.live_metrics(rows, {'D01': label}, {'달걀':'계란'})
        self.assertEqual(metrics['consistent'], 1)
        self.assertEqual(metrics['exact'], 2)

    def test_hit_only_counts_full_relevance_and_respects_cutoff(self):
        self.assertEqual(p.hit([0, 2, 2], 1), 'miss')
        self.assertEqual(p.hit([None, 2, 2], 3), 'hit')
        self.assertEqual(p.hit([0, 1, None, 2], 3), 'unjudged')
        self.assertEqual(p.hit([], 3), 'miss')
