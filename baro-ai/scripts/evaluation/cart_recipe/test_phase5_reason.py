import unittest
from unittest.mock import patch
from tempfile import TemporaryDirectory
from pathlib import Path

from . import phase5_reason as reason
from . import phase5_reason_score as score
from .phase5 import write


class ReasonTest(unittest.TestCase):
    def setUp(self):
        self.row = dict(case='D01', repeat=1)
        self.d = '조리\n상품 [1]'
        self.r = '추천하는 이유\n상품 [1]'
        self.old = dict(model='model', inputHash='h', schemas={'D': {}},
                        jobs=[dict(self.row, arm='D', prompt=self.d)])

    def plan(self, d, r):
        rows = [dict(self.row, arm=a) for a in reason.ARMS]
        values = [dict(prompt=s, schema={}) for s in (d, r)]
        with patch.object(reason, 'read', return_value=self.old), \
                patch.object(reason, 'probe', return_value=(None, values)):
            return reason.plan({}, rows, 'h')

    def test_only_instruction_changes(self):
        self.assertEqual(len(self.plan(self.d, self.r)['jobs']), 2)
        for d, r in [(self.r, self.r), (self.d, self.d), (self.d, self.r + 'changed')]:
            with self.assertRaises(ValueError):
                self.plan(d, r)

    def test_invalid_or_missing_marks_stop_scoring(self):
        with TemporaryDirectory() as folder, patch.object(score, 'OUT', Path(folder)), \
                patch.object(score, 'DATA', Path(folder)):
            write(score.OUT/'blind0.json', {'token': {}})
            for bad in [{}, {'token': [0, 1, 1, 1, '근거 부족']}, {'token': [1, 1, 2, 1, '']}]:
                write(score.OUT/'marks0.json', bad)
                with self.assertRaises(ValueError):
                    score.reviews()

    def test_budget_stops_before_next_batch(self):
        with TemporaryDirectory() as folder, patch.dict('os.environ', OPENAI_API_KEY='test'), \
                patch('cart_recipe.batch.call', return_value=dict(self.row, arm='D', usd=.15)) as call:
            from .test_safeguards import approved_fixture
            plan = dict(jobs=[self.old['jobs'][0]]*2)
            with approved_fixture(Path(folder), 'phase5/'+Path(folder).name+'/pairs', plan), self.assertRaisesRegex(ValueError, 'budget'):
                reason.capture('pairs', plan, True,
                               folder=Path(folder), width=1, budget=.15)
            call.assert_called_once()
