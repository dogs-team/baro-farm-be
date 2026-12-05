import json
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

import evaluate_baskets as evaluation
from import_source import recipe_document


class RecipeSourceComparisonTest(unittest.TestCase):
    def setUp(self):
        self.row = {"RCP_SEQ": 7, "RCP_NM": "감자국", "RCP_PARTS_DTLS": "감자 1개",
                    "MANUAL01": "감자를 씻는다.", "MANUAL02": "감자를 끓인다."}
        self.raw = recipe_document("mfds", "digest", 2, self.row)
        self.indexed = dict(self.raw, normalizationVersion="ko-v2", ingredientKeys=["감자"],
                            stepIngredientKeys=["감자"], ingredientEvidence=[{"key": "감자", "quote": "감자 1개"}],
                            stepIngredientEvidence=[{"key": "감자", "quote": "감자", "stepNumber": 1}])

    @staticmethod
    def docs(recipe):
        return {recipe["recipeId"]: recipe}

    def test_enrichment_preserves_both_mysql_provenance_and_frozen_content_hash(self):
        with patch.object(evaluation, "recipes_from_mysql", return_value=[(2, self.row)]):
            evaluation.check_originals(self.docs(self.indexed))
        self.assertEqual(evaluation.document_hash(self.docs(self.raw)), evaluation.document_hash(self.docs(self.indexed)))

    def test_source_edits_and_unsubstantiated_optional_source_fields_are_detected(self):
        for change in ({"steps": list(reversed(self.raw["steps"]))}, {"ingredientsText": "감자전분"},
                       {"servingCount": 2}, {"sourceTip": "새 조리법"}):
            with self.subTest(change=change):
                changed = dict(self.indexed, **change)
                with patch.object(evaluation, "recipes_from_mysql", return_value=[(2, self.row)]):
                    with self.assertRaisesRegex(ValueError, "Source mismatch"):
                        evaluation.check_originals(self.docs(changed))
                self.assertNotEqual(evaluation.document_hash(self.docs(self.raw)),
                                    evaluation.document_hash(self.docs(changed)))

    def test_missing_field_in_index_cannot_match_original(self):
        changed = self.indexed.copy()
        del changed["sourceCredit"]
        with patch.object(evaluation, "recipes_from_mysql", return_value=[(2, self.row)]):
            with self.assertRaisesRegex(ValueError, "Source mismatch"):
                evaluation.check_originals(self.docs(changed))


class CurrentRetrievalTest(unittest.TestCase):
    def test_ranks_distinct_stored_names_and_excludes_both_ingredient_fields(self):
        query = evaluation.source_query(["감자", " 감자 ", None, "옥수수"], ["옥수수"], "previous")
        self.assertEqual(query["bool"]["should"], [{"constant_score": {"filter": {"term": {"ingredientKeys": "감자"}}}}])
        self.assertEqual(query["bool"]["minimum_should_match"], 1)
        self.assertEqual(query["bool"]["must_not"], [{"term": {"ingredientKeys": "옥수수"}},
                                                     {"term": {"stepIngredientKeys": "옥수수"}},
                                                     {"term": {"recipeId": "previous"}}])
        self.assertIsNone(evaluation.source_query(["옥수수"], ["옥수수"]))

    def test_raw_product_title_and_old_commodity_do_not_replace_missing_names(self):
        doc = {"productId": "p", "productName": "실제 판매 상품", "status": "ON_SALE", "price": 1000,
               "normalizedIngredientName": "꽁치"}
        items = [doc, dict(doc, productId="q", status="SOLD_OUT"),
                 dict(doc, productId="s", productName="감자깡", normalizedIngredientName=None),
                 dict(doc, productId="t", price=None), dict(doc, productId="x", productName="")]
        hits = [{"found": True, "_id": d["productId"], "_source": d} for d in items]
        hits.append({"found": False, "_id": "not-found"})
        products = [{"productId": row["_id"], "listedItem": "오래된 품목명"} for row in hits]
        with patch.object(evaluation, "local_es", return_value={"docs": hits}):
            self.assertEqual(evaluation.basket_ingredients("products", products), ["꽁치"])

    def test_card_uses_verified_recipe_quote_and_normalized_sku_name(self):
        recipe = {"ingredientsText": "감자 1개, 다진 마늘 2쪽", "ingredientKeys": ["감자", "마늘"],
                  "ingredientEvidence": [{"quote": "다진 마늘 2쪽", "key": "마늘"}]}
        hits = {"hits": {"hits": [{"_id": "sku", "_source": {"productName": "다진 마늘 1통"}}]}}
        with patch.object(evaluation, "local_es", return_value=hits) as es:
            self.assertTrue(evaluation.verified_card_source("products", recipe, "다진 마늘 2쪽", "sku"))
            filters = es.call_args.args[-1]["query"]["bool"]["filter"]
            self.assertIn({"term": {"normalizedIngredientName": "마늘"}}, filters)
            self.assertIn({"term": {"productId": "sku"}}, filters)
            self.assertFalse(evaluation.verified_card_source("products", recipe, "마늘", "sku"))
            recipe["ingredientEvidence"].append({"quote": "다진 마늘 2쪽", "key": "감자"})
            self.assertFalse(evaluation.verified_card_source("products", recipe, "다진 마늘 2쪽", "sku"))
            self.assertEqual(es.call_count, 1)

    def test_score_records_conflicting_keys_separately_from_frozen_reference_and_step_grounding(self):
        case = {"caseId": "test", "split": "dev", "products": [{"productId": "sku"}],
                "turns": [{"messages": ["마늘 없이"], "excluded": ["마늘"]}]}
        recipe = {"ingredientsText": "감자 1개", "ingredientKeys": ["감자"], "stepIngredientKeys": ["마늘"],
                  "ingredientEvidence": [{"quote": "감자 1개", "key": "감자"}], "steps": ["다진 마늘을 넣는다."]}
        trace = {"caseId": "test", "arm": "rag", "turn": 1, "run": 1, "reason": "OK", "elapsedMs": 12,
                 "recipeIndex": "recipes", "selectedId": "r", "candidateIds": ["r"], "cards": [],
                 "evidenceSteps": [{"number": 1, "text": recipe["steps"][0]}]}
        frozen = ({"evaluatedIndex": "recipes", "productIndex": "products"}, [case], {"test": [[]]})
        with TemporaryDirectory() as tmp:
            folder = Path(tmp)
            path = folder / "trace.jsonl"
            path.write_text(json.dumps(trace))
            historical = folder / "endpoint-scores.json"
            historical.write_text("earlier result")
            with (patch.object(evaluation, "load_set", return_value=frozen),
                  patch.object(evaluation, "documents", return_value={"r": recipe}),
                  patch.object(evaluation, "require_keyword_fields"),
                  patch.object(evaluation, "basket_ingredients", return_value=["감자"]),
                  patch("builtins.print")):
                evaluation.score(folder, path, repeats=1)
            row = json.loads((folder / "endpoint-exact-scores.json").read_text())["runs"][0]
            self.assertEqual(row["outsideExactMatchIds"], ["r"])
            self.assertEqual(row["outsideReferenceIds"], ["r"])
            self.assertTrue(row["groundedSteps"])
            self.assertEqual(historical.read_text(), "earlier result")


if __name__ == "__main__":
    unittest.main()
