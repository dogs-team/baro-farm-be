"""서비스 빌드와 과거 실험 보존본을 각각 사용하는 오프라인 재생 검사."""
import json
import subprocess
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

from . import phase5_final_score, phase6
from .interpret import java
from .phase2 import ROOT, RUNS
from .phase5 import probe


class ProbeTest(unittest.TestCase):
    @unittest.skipUnless(any((ROOT/'build/libs').glob('baro-ai-*.jar')), 'requires baro-ai:bootJar')
    def test_current_interpretation(self):
        raw = dict(intent='RECOMMEND', items=[], excludedIngredients=[], homeIngredients=[],
                   requiredIngredients=['감자'], excludedTools=[], conditionEvidence=[], semanticQuery='')
        records = [dict(query=query, raw=raw) for query in ('감자를 넣어 줘', '양파를 넣어 줘')]
        payload = ''.join(json.dumps(record) + '\n' for record in records)
        with TemporaryDirectory() as work:
            command = java(work)

            def run(mode):
                return subprocess.check_output([*command, mode], input=payload, text=True).splitlines()

            self.assertEqual([s for s in run('validate') if s.startswith('validation=')],
                             ['validation=true', 'validation=false'])
            normalized = [json.loads(s.removeprefix('normalized=')) for s in run('normalized')
                          if s.startswith('normalized=')]
            self.assertEqual(len(normalized), 2)
            self.assertEqual(normalized[0]['requiredIngredients'], ['감자'])
            self.assertIsNone(normalized[1])

    @unittest.skipUnless(any((RUNS/'phase6/archive').glob('baro-ai-*.jar')), 'requires Phase 6 archive')
    def test_historical_choice_schema(self):
        schema, rows = probe({'names': []}, [])
        self.assertIn('recipeId', schema['properties'])
        self.assertEqual(rows, [])

    def test_builds_with_the_same_filename_remain_distinct(self):
        with TemporaryDirectory() as folder:
            current = Path(folder)/'baro-ai-test.jar'
            archived = Path(folder)/'archive'/current.name
            archived.parent.mkdir()
            current.write_bytes(b'current')
            archived.write_bytes(b'archived')
            with patch.object(phase6, 'historical_jar', return_value=archived):
                hashes = phase6.experiment_hashes([current])
            self.assertNotEqual(hashes[current.name], hashes[f'phase6/archive/{current.name}'])

    @unittest.skipUnless((RUNS/'phase5-final/regression.json').exists()
                         and any((RUNS/'phase6/archive').glob('baro-ai-*.jar')), 'requires saved Phase 5 replay')
    def test_saved_choices_and_cards(self):
        expected = json.loads((RUNS/'phase5-final/regression.json').read_text())
        with TemporaryDirectory() as folder, patch.object(phase5_final_score, 'OUT', Path(folder)):
            phase5_final_score.regression()
            actual = json.loads((Path(folder)/'regression.json').read_text())
        self.assertEqual(actual, expected)
