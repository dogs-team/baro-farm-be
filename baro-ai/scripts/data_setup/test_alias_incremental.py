"""최초 사전의 수명과 레시피 게시 성공 시 Java에 넘기는 근거 해시 계약."""
import io
import os
import json
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

import import_source
import normalize_ingredients


def recipe(number, name, title=None):
    return {"RCP_SEQ": str(number), "RCP_NM": title or name + " 요리", "RCP_PARTS_DTLS": name + " 1개",
            "MANUAL01": name + "을 손질한다.", "MANUAL02": "담아서 낸다."}


def fixed_extraction(doc):
    name = doc["ingredientsText"].split()[0]
    return {"ingredients": [{"key": name, "quote": doc["ingredientsText"]}],
            "steps": [{"stepNumber": 1, "key": name, "quote": name}]}


class RecipePublicationTest(unittest.TestCase):
    def test_publication_rejects_missing_settings_or_insufficient_approval_before_extraction(self):
        rows = [recipe(1, "감자"), recipe(2, "감자"), recipe(3, "소금")]
        local = "http://127.0.0.1:18098"
        for url, token, limit in [(local, "", 2), (local, "  ", 2), (local, "test", None), (local, "test", 1),
                                  ("http://localhost:oops", "test", 2), ("http://127.0.0.1:65537", "test", 2),
                                  (local, "invalid\r\nheader", 2)]:
            with self.subTest(url=url, token=token, limit=limit), TemporaryDirectory() as folder, \
                    patch.dict(os.environ, {"BARO_RECIPE_INGREDIENT_CACHE": folder,
                                            "BARO_AI_ADMIN_URL": url,
                                            "BARO_AI_ADMIN_TOKEN": token, "OPENAI_API_KEY": "test"}), \
                    patch.object(import_source, "recipes_from_mysql", side_effect=lambda kind, _:
                                 list(enumerate(rows, 1)) if kind == "mfds" else []), \
                    redirect_stderr(io.StringIO()), \
                    patch.object(import_source.alias_events, "admin") as submit, \
                    patch.object(normalize_ingredients, "urlopen", side_effect=AssertionError("unapproved call")) as request:
                kwargs = {} if limit is None else {"max_calls": limit}
                with self.assertRaises((ValueError, RuntimeError)):
                    import_source.publish_recipes("expert", "mfds", **kwargs)
                request.assert_not_called()
                submit.assert_not_called()

    def test_warns_when_every_row_from_a_source_is_filtered_before_approval(self):
        invalid = {"제목": "손질법", "내용": "a||b||||||c"}
        with TemporaryDirectory() as folder, redirect_stderr(io.StringIO()) as errors, \
                patch.dict(os.environ, {"BARO_RECIPE_INGREDIENT_CACHE": folder,
                                        "BARO_AI_ADMIN_URL": "http://localhost", "BARO_AI_ADMIN_TOKEN": "test"}), \
                patch.object(import_source, "recipes_from_mysql", side_effect=lambda kind, _:
                             [(1, invalid if kind == "expert" else recipe(1, "감자"))]), \
                patch.object(import_source.alias_events, "admin") as submit, \
                patch.object(normalize_ingredients, "urlopen") as request:
            with self.assertRaisesRegex(ValueError, "require approval"):
                import_source.publish_recipes("expert", "mfds")
            self.assertRegex(errors.getvalue(), r"경고.*expert 읽은 1건.*missing_ingredients_or_steps.*전달 예정 0건")
            self.assertNotRegex(errors.getvalue(), r"경고.*mfds")
            request.assert_not_called()
            submit.assert_not_called()

    def test_publication_charges_once_per_uncached_request_and_reuses_cache_without_approval(self):
        rows = [recipe(1, "달걀"), recipe(2, "넙치"), recipe(3, "달걀")]

        errors = io.StringIO()

        def respond(request, timeout):
            diagnostic = errors.getvalue()
            self.assertIn("경고", diagnostic)
            self.assertRegex(diagnostic, r"expert[^\n]*읽은 0[^\n]*제외[^\n]*전달 예정 0")
            self.assertIn("mfds", diagnostic)
            self.assertNotIn("forest", diagnostic)
            doc = json.loads(json.loads(request.data)["messages"][1]["content"])
            message = {"content": json.dumps(fixed_extraction(doc))}
            return io.BytesIO(json.dumps({"choices": [{"message": message}]}).encode())

        with TemporaryDirectory() as folder, \
                patch.dict(os.environ, {"BARO_RECIPE_INGREDIENT_CACHE": folder,
                                        "BARO_AI_ADMIN_URL": "http://localhost:18098",
                                        "BARO_AI_ADMIN_TOKEN": "test", "OPENAI_API_KEY": "test"}), \
                patch.object(import_source, "recipes_from_mysql", side_effect=lambda kind, _:
                             list(enumerate(rows, 1)) if kind == "mfds" else []), \
                patch.object(import_source.alias_events, "admin", return_value="recipe-index") as submit, \
                patch.object(normalize_ingredients, "urlopen", side_effect=respond) as request, \
                redirect_stderr(errors), redirect_stdout(io.StringIO()) as output:
            import_source.publish_recipes("expert", "mfds", max_calls=2)
            self.assertEqual(json.loads(output.getvalue())["index"], "recipe-index")
            self.assertEqual(request.call_count, 2)
            command, documents = submit.call_args.args
            self.assertEqual(command, "recipes")
            self.assertEqual([["달걀"], ["넙치"], ["달걀"]], [doc["ingredientKeys"] for doc in documents])
            request.reset_mock()
            import_source.publish_recipes("expert", "mfds")
            request.assert_not_called()
            rows.append(recipe(4, "두부"))
            import_source.publish_recipes("expert", "mfds", max_calls=1)
            self.assertEqual(request.call_count, 1)


class ChangeNotificationTest(unittest.TestCase):
    def test_partial_bulk_queues_only_committed_ids_before_waking(self):
        import alias_events
        with patch.object(alias_events, "admin") as wake:
            jobs = []

            def accept(request, timeout):
                wake.assert_not_called()
                if request.get_method() == "GET":
                    return io.BytesIO(b'{"cluster_uuid":"local"}')
                if request.get_method() == "POST":
                    jobs.append(json.loads(request.data))
                    self.assertIn("refresh=true", request.full_url)
                return io.BytesIO(b'{"result":"created"}')

            response = {"items": [{"update": {"_id": "updated", "status": 200}},
                                  {"delete": {"_id": "removed", "status": 404}},
                                  {"update": {"_id": "failed", "status": 409}}]}
            with patch.object(alias_events, "urlopen", side_effect=accept):
                alias_events.record_bulk(response)
            self.assertEqual([{"products": ["updated", "removed"]}], jobs)
            wake.assert_called_once_with("resume", {"cluster": "local"})
