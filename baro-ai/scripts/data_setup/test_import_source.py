# 공개 레시피를 가져올 때 원문 번호·재료 인용·문단 경계를 보존하는지 검증한다.
import importlib
import os
import subprocess
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import Mock, patch

import import_source
import normalize_ingredients

from import_source import numbered_steps, recipe_document


class CatalogSourceRowsTest(unittest.TestCase):
    def test_wholesale_import_keeps_source_ids_when_ornamental_roses_are_removed(self):
        rows = [{"품목": "감자"}, {"품목": "장미", "품종": "장미(스프레이)"}, {"품목": "식용꽃"}]
        with patch.object(import_source, "rows_for", return_value=rows):
            self.assertEqual(list(import_source.catalog_source_rows("wholesale", None)),
                             [(1, rows[0]), (3, rows[2])])


class RecipeNormalizationTest(unittest.TestCase):
    def test_multiple_recipes_share_one_java_prompt_load(self):
        with patch("subprocess.run", wraps=subprocess.run) as run:
            importlib.reload(normalize_ingredients)
            self.assertEqual(run.call_count, 0)
            first = normalize_ingredients.extraction_request(self.recipe())
            second = normalize_ingredients.extraction_request(self.recipe("감자 1개"))
            self.assertEqual(run.call_count, 1)
        instructions = first["messages"][0]["content"]
        self.assertEqual(instructions, second["messages"][0]["content"])
        self.assertIn("재료표에서 식별할 수 있는 모든 재료", instructions)
        self.assertFalse(instructions.endswith("\n"))

    def test_java_is_required_only_for_extraction(self):
        with patch.dict(os.environ, PATH=""):
            importlib.reload(normalize_ingredients)
            self.assertEqual(normalize_ingredients.form_of("감자"), "INGREDIENT")
            with self.assertRaisesRegex(RuntimeError, "JDK 21"):
                normalize_ingredients.extraction_request(self.recipe())

    @staticmethod
    def recipe(ingredients="강원도찰옥수수 알맹이 80g"):
        return {"recipeId": "fixture-1", "ingredientsText": ingredients, "steps": ["옥수수 알을 익힌다."]}

    def test_republish_reuses_same_source_and_extracts_edited_source(self):
        with TemporaryDirectory() as cache_dir:
            cache = Path(cache_dir)
            extract = Mock(return_value={
                "ingredients": [{"key": "옥수수", "quote": "강원도찰옥수수 알맹이 80g"}],
                "steps": [{"stepNumber": 1, "key": "옥수수", "quote": "옥수수 알"}],
            })
            first, second = self.recipe(), self.recipe()
            import_source.enrich_recipe(first, cache, extract)
            import_source.enrich_recipe(second, cache, extract)
            self.assertEqual(first["ingredientKeys"], ["옥수수"])
            self.assertEqual(first["ingredientEvidence"], [dict(extract.return_value["ingredients"][0], form="INGREDIENT")])
            self.assertEqual(first["stepIngredientKeys"], ["옥수수"])
            self.assertEqual(second, first)
            self.assertEqual(extract.call_count, 1)

            edited = self.recipe("옥수수전분 1큰술")
            extract.return_value = {
                "ingredients": [{"key": "옥수수전분", "quote": "옥수수전분 1큰술"}],
                "steps": [{"stepNumber": 1, "key": "옥수수", "quote": "옥수수 알"}],
            }
            import_source.enrich_recipe(edited, cache, extract)
            self.assertEqual(edited["ingredientKeys"], ["옥수수전분"])
            self.assertEqual(edited["stepIngredientKeys"], ["옥수수"])
            self.assertEqual(extract.call_count, 2)

    def test_minced_garlic_found_only_in_a_step_keeps_its_quote_and_one_based_number(self):
        doc = {"recipeId": "garlic-step", "ingredientsText": "토마토 1개",
               "steps": ["토마토를 으깬다.", "다진 마늘을 넣고 끓인다."]}
        extraction = {
            "ingredients": [{"key": "토마토", "quote": "토마토 1개"}],
            "steps": [{"stepNumber": 2, "key": "마늘", "quote": "다진 마늘"}],
        }
        with TemporaryDirectory() as folder:
            import_source.enrich_recipe(doc, Path(folder), lambda _: extraction)

        self.assertEqual(doc["stepIngredientEvidence"], [
            {"stepNumber": 2, "key": "마늘", "quote": "다진 마늘"},
        ])
        self.assertEqual(doc["ingredientKeys"], ["토마토"])
        self.assertEqual(doc["stepIngredientKeys"], ["마늘"])

    def test_updated_prompt_reextracts_red_onion_and_keeps_the_original_quotes(self):
        doc = {"recipeId": "onion", "ingredientsText": "적양파1½개, 양파가루 1작은술",
               "steps": ["적양파와 양파가루를 볶는다."]}

        def extraction(onion_key):
            return {"ingredients": [{"key": onion_key, "quote": "적양파1½개"},
                                    {"key": "양파가루", "quote": "양파가루 1작은술"}],
                    "steps": [{"key": onion_key, "quote": "적양파", "stepNumber": 1}]}

        model = Mock(side_effect=[extraction("적양파"), extraction("양파")])
        with TemporaryDirectory() as folder:
            with patch("normalize_ingredients.recipe_instructions", return_value="기존 게시 프롬프트"):
                import_source.enrich_recipe(doc, Path(folder), model)
            self.assertIn("적양파", doc["ingredientKeys"])
            import_source.enrich_recipe(doc, Path(folder), model)

        self.assertEqual(model.call_count, 2)
        self.assertEqual(doc["ingredientKeys"], ["양파", "양파가루"])
        self.assertEqual(doc["stepIngredientKeys"], ["양파"])
        self.assertEqual([(e["key"], e["quote"]) for e in doc["ingredientEvidence"]],
                         [("양파", "적양파1½개"), ("양파가루", "양파가루 1작은술")])

    def test_omitted_step_ingredient_still_publishes_the_verified_ingredient(self):
        doc = {"recipeId": "omitted-garlic", "ingredientsText": "토마토 1개",
               "steps": ["토마토에 다진 마늘을 넣는다."]}
        extraction = {"ingredients": [{"key": "토마토", "quote": "토마토 1개"}], "steps": []}
        with TemporaryDirectory() as folder:
            import_source.enrich_recipe(doc, Path(folder), lambda _: extraction)

        self.assertEqual(doc["ingredientKeys"], ["토마토"])
        self.assertEqual(doc["stepIngredientKeys"], [])
        self.assertEqual(doc["stepIngredientEvidence"], [])

    def test_processed_names_stay_distinct_even_if_the_model_returns_a_raw_key(self):
        entries = [("토마토케첩", "토마토케첩 1큰술"), ("토마토", "토마토케첩 2큰술"),
                   ("옥수수전분", "옥수수전분 1큰술"), ("다진 마늘", "다진 마늘 5g")]
        doc = self.recipe(", ".join(quote for _, quote in entries))
        extraction = {"ingredients": [dict(key=key, quote=quote) for key, quote in entries], "steps": []}
        with TemporaryDirectory() as folder:
            import_source.enrich_recipe(doc, Path(folder), lambda _: extraction)
        self.assertCountEqual(doc["ingredientKeys"], ["토마토케첩", "옥수수전분", "마늘"])
        self.assertCountEqual([pair["form"] for pair in doc["ingredientEvidence"]], ["SAUCE", "STARCH", "INGREDIENT"])

    def test_ingredient_ending_and_form_must_match_at_one_occurrence(self):
        for text, expected in [("감자탕, 감자 전분, 소금", ["소금"]),
                               ("감자 전분, 감자, 소금", ["감자", "소금"])]:
            with self.subTest(text=text), TemporaryDirectory() as folder:
                doc = self.recipe(text)
                import_source.enrich_recipe(doc, Path(folder), lambda _: {
                    "ingredients": [{"key": "감자", "quote": "감자"}, {"key": "소금", "quote": "소금"}],
                    "steps": [],
                })
                self.assertCountEqual(doc["ingredientKeys"], expected)

    def test_partial_processed_quote_cannot_create_a_fresh_key_in_either_field(self):
        doc = {"recipeId": "sauce", "ingredientsText": "감자 1개, 토마토 케첩 1큰술",
               "steps": ["토마토케첩을 섞는다."]}
        partial = {"key": "토마토", "quote": "토마토"}
        result = {"ingredients": [{"key": "감자", "quote": "감자 1개"}, partial],
                  "steps": [dict(partial, stepNumber=1)]}
        with TemporaryDirectory() as folder:
            import_source.enrich_recipe(doc, Path(folder), lambda _: result)
        self.assertEqual(doc["ingredientKeys"], ["감자"])
        self.assertEqual(doc["stepIngredientKeys"], [])

    def test_no_accepted_ingredient_does_not_create_a_cache_entry(self):
        doc = self.recipe("토마토케첩 1큰술")
        result = {"ingredients": [{"key": "토마토", "quote": doc["ingredientsText"]}], "steps": []}
        with TemporaryDirectory() as folder:
            with self.assertRaises(ValueError):
                import_source.enrich_recipe(doc, Path(folder), lambda _: result)
            self.assertEqual(list(Path(folder).iterdir()), [])

    def test_verified_quote_ends_before_particle_in_a_sentence_ingredient_list(self):
        doc = self.recipe("감자랑 치커리 랑 마늘 조금이에요 그리고 간을 할 소금이 필요해요")
        extraction = {"ingredients": [{"key": "감자", "quote": "감자"},
                                      {"key": "마늘", "quote": "마늘 조금"},
                                      {"key": "소금", "quote": "소금"}], "steps": []}
        with TemporaryDirectory() as cache:
            import_source.enrich_recipe(doc, Path(cache), lambda _: extraction)
        self.assertCountEqual(doc["ingredientKeys"], ["감자", "마늘", "소금"])

    def test_a_truncated_compound_does_not_discard_other_verified_ingredients(self):
        doc = self.recipe("감자 1개, 옥수수전분 10g")
        result = {"ingredients": [{"key": "감자", "quote": "감자 1개"},
                                  {"key": "옥수수", "quote": "옥수수"}], "steps": []}
        with TemporaryDirectory() as cache:
            import_source.enrich_recipe(doc, Path(cache), lambda _: result)
        self.assertEqual(doc["ingredientKeys"], ["감자"])
        self.assertEqual(doc["ingredientsText"], "감자 1개, 옥수수전분 10g")

    def test_shared_quote_cannot_assign_two_ingredients_to_one_span(self):
        with TemporaryDirectory() as folder:
            entries = [{"key": key, "quote": "국간장·소금약간씩"} for key in ("국간장", "소금")]
            with self.assertRaises(ValueError):
                import_source.enrich_recipe(self.recipe("국간장·소금약간씩"), Path(folder),
                                            lambda _: {"ingredients": entries, "steps": []})

    def test_partial_quote_cannot_turn_cornstarch_into_fresh_corn(self):
        with TemporaryDirectory() as folder:
            partial = {"ingredients": [{"key": "옥수수", "quote": "옥수수"}], "steps": []}
            with self.assertRaises(ValueError):
                import_source.enrich_recipe(self.recipe("옥수수전분 1큰술"), Path(folder), lambda _: partial)

    def test_unquoted_ingredient_is_rejected_and_retry_can_publish_correct_result(self):
        with TemporaryDirectory() as cache_dir:
            cache = Path(cache_dir)
            extract = Mock(return_value={
                "ingredients": [{"key": "감자", "quote": "감자 한 알"}], "steps": [],
            })
            with self.assertRaises(ValueError):
                import_source.enrich_recipe(self.recipe(), cache, extract)

            extract.return_value = {
                "ingredients": [{"key": "옥수수", "quote": "강원도찰옥수수 알맹이 80g"}],
                "steps": [{"stepNumber": 1, "key": "옥수수", "quote": "옥수수 알"}],
            }
            retry = self.recipe()
            import_source.enrich_recipe(retry, cache, extract)
            self.assertEqual(retry["ingredientKeys"], ["옥수수"])
            self.assertEqual(extract.call_count, 2)


class NumberedStepsTest(unittest.TestCase):
    # 목록 앞의 글머리표만 제거하고 조리 단계의 순서를 유지한다.
    def test_numbered_bullets_are_removed_at_step_boundaries(self):
        self.assertEqual(
            numbered_steps("•1. 재료를 씻는다.•2. 물에 삶는다."),
            ["재료를 씻는다.", "물에 삶는다."],
        )

    # 조리법 본문에서 앞 단계를 가리키는 번호는 그대로 둔다.
    def test_inline_references_stay_inside_the_numbered_step(self):
        self.assertEqual(
            numbered_steps("1. 반죽한다. 2. ①에 ②를 넣고 섞는다."),
            ["반죽한다.", "①에 ②를 넣고 섞는다."],
        )

    # 동그라미 번호로 시작하는 단계와 문장 안의 같은 번호를 구별한다.
    def test_circled_labels_are_steps_but_inline_references_are_preserved(self):
        self.assertEqual(
            numbered_steps("① 반죽한다. ② 기름을 두른다.③ 팬에 ①을 부어 익힌다. ②의 기름을 더한다."),
            ["반죽한다.", "기름을 두른다.", "팬에 ①을 부어 익힌다. ②의 기름을 더한다."],
        )

    # 문장부호가 없어도 HTML 줄바꿈 뒤에서 새 단계를 찾는다.
    def test_html_breaks_mark_step_starts_even_without_sentence_punctuation(self):
        recipe = recipe_document("expert", "digest", 1, {
            "제목": "감자볶음",
            "내용": "|| ||&#10102; 감자를<br>작게 썬다<br>&#10103; ①을 볶는다||감자||제공처",
            "등록일": "2026-01-01",
        })
        self.assertEqual(recipe["steps"], ["감자를 작게 썬다", "①을 볶는다"])

    # 빠진 단계 번호를 본문에 등장한 참조 번호로 채우지 않는다.
    def test_missing_steps_are_rejected_even_with_inline_references(self):
        for body in (
            "•1. 재료를 씻는다. •3. ②에 넣는다.",
            "① 준비한다. ③ ②와 함께 섞는다.",
            "2. 재료를 씻는다.",
        ):
            with self.subTest(body=body):
                with self.assertRaisesRegex(ValueError, "nonconsecutive_steps"):
                    numbered_steps(body)

    # 번호만 있고 조리 설명이 비어 있는 단계는 거절한다.
    def test_blank_numbered_step_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "empty_step"):
            numbered_steps("1. 재료를 씻는다. 2. 3. 익힌다.")

    # 쉼표가 붙은 단계 번호를 읽을 때 분량의 천 단위 쉼표를 보존한다.
    def test_expert_comma_numbering_preserves_order_and_quantities(self):
        steps = self.expert_steps("1, 물 1,000ml를 붓는다.<br>2, 썰어 둔 무를 넣는다.<br>3ㅡ 끓인다.")
        self.assertEqual(steps, ["물 1,000ml를 붓는다.", "썰어 둔 무를 넣는다.", "끓인다."])

    # 전문가 원문의 글머리표와 자유 서술 순서를 유지한다.
    def test_expert_bullets_and_prose_preserve_source_order(self):
        self.assertEqual(
            self.expert_steps("ㅁ 감자를 씻는다.<br>ㅁ ①을 썰어 익힌다."),
            ["감자를 씻는다.", "①을 썰어 익힌다."],
        )
        prose = "감자를 썬다. 팬에 기름을 두르고 노릇하게 볶는다."
        self.assertEqual(self.expert_steps(prose), [prose])

    # 다른 형식을 시도해도 빠진 번호나 빈 단계는 허용하지 않는다.
    def test_expert_fallback_does_not_accept_numbered_gaps_or_empty_bullets(self):
        for text in (
            "1, 먼저 씻는다.<br>3, 팬에 볶는다.",
            "1, 먼저 씻는다.<br>3. 팬에 볶는다.",
            "조리법<br>2. 재료를 팬에서 볶는다. 3. 그릇에 담는다.",
            "ㅁ 먼저 씻는다.<br>ㅁ<br>ㅁ 끓인다.",
            "ㅁ 1. 먼저 씻는다.<br>ㅁ 3. 끓인다.",
            "ㅁ 먼저 씻는다.<br>ㅁ ③에 재료를 넣고 끓인다.",
        ):
            with self.subTest(text=text):
                with self.assertRaises(ValueError):
                    self.expert_steps(text)

    # 한 행에 다른 요리들이 섞였거나 대체 재료 안내만 있으면 조리법으로 게시하지 않는다.
    def test_expert_prose_rejects_separate_dishes_and_substitution_only_text(self):
        with self.assertRaisesRegex(ValueError, "multiple_recipes_in_one_row"):
            self.expert_steps(
                "감자볶음 : 감자를 썰어 볶는다. 두부국 : 두부를 넣고 끓인다.",
                title="감자볶음 & 두부국",
            )
        with self.assertRaisesRegex(ValueError, "substitution_only_method"):
            self.expert_steps("숙주, 미나리 대신, 서양 채소를 넣거나 초간장 대신 겨자 소스로 버무린다.")

    # 첫 문단에서 다시 시작한 하위 번호는 상위 조리 단계 안에 보존한다.
    def test_expert_preserves_restarted_substeps_within_the_first_paragraph(self):
        steps = self.expert_steps(
            "1.1. 감자를 씻는다. 2. 감자를 썬다. 3. 팬에 굽는다."
            "<br><br>2. 양념을 얹는다.<br><br>3. 그릇에 담는다."
        )
        self.assertEqual(steps, [
            "1. 감자를 씻는다. 2. 감자를 썬다. 3. 팬에 굽는다.",
            "양념을 얹는다.",
            "그릇에 담는다.",
        ])
        with self.assertRaisesRegex(ValueError, "nonconsecutive_steps"):
            self.expert_steps("1.1. 감자를 씻는다. 2. 팬에 굽는다.<br><br>3. 양념을 얹는다.")
        with self.assertRaisesRegex(ValueError, "nonconsecutive_steps"):
            self.expert_steps(
                "1.1. 감자를 씻는다. 3. 팬에 굽는다.<br><br>2. 양념을 얹는다."
            )

    # 전문가 자료 한 행을 구성해 실제 문서 변환 경로에서 조리 단계만 꺼낸다.
    @staticmethod
    def expert_steps(text, *, title="감자볶음"):
        return recipe_document("expert", "digest", 1, {
            "제목": title,
            "내용": f"|| ||{text}||감자||제공처",
            "등록일": "2026-01-01",
        })["steps"]

    # 검토한 기사 문단만 재료표와 조리 단계로 가져온다.
    def test_reviewed_article_uses_only_confirmed_sections(self):
        raw = "<p>소개글</p><p>재료: 감자</p><p>1...감자를 씻는다.</p><p>2. 익힌다.</p><p>후기</p>"
        self.assertEqual(
            import_source.article_parts(raw, ((1, 2),), ((2, 4),)),
            ("재료: 감자", ["감자를 씻는다.", "익힌다."]),
        )

    # 재료표가 따로 없을 때는 실제 조리 본문에 있는 재료 구절만 발췌한다.
    def test_reviewed_article_can_extract_ingredients_written_in_method_text(self):
        raw = "<p>감자 1개를 썬다.</p><p>올리브유를 두르고 감자를 볶는다.</p>"
        self.assertEqual(
            import_source.article_parts(raw, (), ((0, 2),), ingredient_texts=("감자 1개", "올리브유")),
            ("감자 1개\n올리브유", ["감자 1개를 썬다.\n올리브유를 두르고 감자를 볶는다."]),
        )
        with self.assertRaisesRegex(ValueError, "ingredient_excerpt_missing_in_source"):
            import_source.article_parts(raw, (), ((0, 2),), ingredient_texts=("양파",))

    # 첫 단계 번호 앞의 준비 과정도 실제 원문에 적힌 순서로 보존한다.
    def test_reviewed_article_keeps_preparation_before_number_one(self):
        raw = "<p>두부</p><p>소스를 만든다.</p><p>1: 두부를 썬다.</p><p>2: 소스를 얹는다.</p>"
        self.assertEqual(
            import_source.article_parts(raw, ((0, 1),), ((1, 4),)),
            ("두부", ["소스를 만든다.\n두부를 썬다.", "소스를 얹는다."]),
        )

    # 문단을 직접 지정한 기사에서도 건너뛴 조리 번호는 거절한다.
    def test_reviewed_article_with_a_number_gap_stays_excluded(self):
        with self.assertRaisesRegex(ValueError, "nonconsecutive_steps"):
            import_source.article_parts("감자<br>1. 씻는다.<br>3. 익힌다.", ((0, 1),), ((1, 3),))

    # 식약처 원문의 조리 단계 필드가 중간에 비어 있으면 제외한다.
    def test_mfds_still_rejects_missing_source_steps(self):
        row = {
            "RCP_NM": "사과 새우 북엇국",
            "RCP_SEQ": "33",
            "RCP_PARTS_DTLS": "사과, 새우, 북어",
            "MANUAL02": "재료를 손질한다.",
            "MANUAL03": "육수를 끓인다.",
            "MANUAL05": "그릇에 담는다.",
        }
        with self.assertRaisesRegex(ValueError, "nonconsecutive_steps"):
            recipe_document("mfds", "digest", 1, row)
