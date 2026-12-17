"""No real network or credentials in these checks."""
import os
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import evaluate_hybrid as hybrid


class HybridGuardTest(unittest.TestCase):
    def setUp(self):
        folder = TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.args = SimpleNamespace(out=Path(folder.name)/'run.json', keyword='kw', hybrid='hy',
                                    query_vectors=hybrid.DATA/'mackerel-query-vectors.json',
                                    repeats=5, es='es', source_hash='snapshot', usd_per_million=1)

    def test_missing_approval(self):
        with patch.dict(os.environ, BARO_EVAL_APPROVAL=''), patch.object(hybrid, 'request') as net, \
                patch.object(hybrid, 'verify') as verify:
            with self.assertRaisesRegex(ValueError, 'BARO_EVAL_APPROVAL'):
                hybrid.run(self.args)
            net.assert_not_called()
            verify.assert_not_called()
            self.assertFalse(self.args.out.exists())

    def test_existing_result(self):
        self.args.out.write_text('previous')
        with patch.object(hybrid, 'evaluate') as evaluate:
            with self.assertRaises(FileExistsError):
                hybrid.run(self.args)
            evaluate.assert_not_called()
        self.assertEqual(self.args.out.read_text(), 'previous')

    def test_plan_is_offline(self):
        self.args.plan = True
        with patch.object(hybrid, 'request') as net, patch('builtins.print') as output:
            hybrid.run(self.args)
            self.assertEqual(hybrid.json.loads(output.call_args.args[0])['maxCalls'], 33)
            net.assert_not_called()
            self.assertFalse(self.args.out.exists())

    def test_cost_stop_before_next_search(self):
        from cart_recipe.paid import Budget
        budget = Budget(dict(id='test', scope='hybrid', inputs='hash', maxCalls=3, stopUSD=.000002), self.args.out.parent)
        def reading(n):
            return {'baro.search.embedding.calls': n, 'baro.search.embedding.tokens': n*2}
        with patch.object(hybrid, 'counters', side_effect=[reading(0), reading(1), reading(1)]), \
                patch.object(hybrid, 'search') as search:
            hybrid.measured_search('hy', 'q', 5, budget, 1)
            with self.assertRaisesRegex(ValueError, 'budget'):
                hybrid.measured_search('hy', 'q', 5, budget, 1)
            search.assert_called_once()
