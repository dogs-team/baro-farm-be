"""최초 사전의 수명과 레시피 게시 성공 시 Java에 넘기는 근거 해시 계약."""
import io
import json
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

import import_source
from normalize_ingredients import enrich_recipe


def recipe(number, name, title=None):
    return {"RCP_SEQ": str(number), "RCP_NM": title or name + " 요리", "RCP_PARTS_DTLS": name + " 1개",
            "MANUAL01": name + "을 손질한다.", "MANUAL02": "담아서 낸다."}


def fixed_extraction(doc):
    name = doc["ingredientsText"].split()[0]
    return {"ingredients": [{"key": name, "quote": doc["ingredientsText"]}],
            "steps": [{"stepNumber": 1, "key": name, "quote": name}]}


class RecipePublicationTest(unittest.TestCase):
    def test_submits_normalized_sources_to_java_publisher(self):
        rows = [recipe(1, "달걀"), recipe(2, "넙치")]
        with TemporaryDirectory() as cache:
            with patch.object(import_source, "recipes_from_mysql", side_effect=lambda kind, _:
                              list(enumerate(rows, 1)) if kind == "mfds" else []), \
                    patch.object(import_source, "enrich_recipe", side_effect=lambda doc, _:
                                 enrich_recipe(doc, Path(cache), extract=fixed_extraction)), \
                    patch.object(import_source.alias_events, "admin", return_value="recipe-index") as submit, \
                    redirect_stdout(io.StringIO()):
                import_source.publish_recipes("expert", "mfds")
        command, documents = submit.call_args.args
        self.assertEqual(command, "recipes")
        self.assertEqual([["달걀"], ["넙치"]], [doc["ingredientKeys"] for doc in documents])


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
