import json
import os
import unittest
from pathlib import Path
from contextlib import contextmanager
from tempfile import TemporaryDirectory
from unittest.mock import patch

from .evidence import SET, digest
from .integrity import validate, check_repeats
from .paid import authorize


@contextmanager
def approved_fixture(folder, scope, plan, calls=2, stop=.2):
    permit = folder/'permit.json'
    permit.write_text(json.dumps(dict(id='test', scope=scope, inputs=digest(plan), maxCalls=calls, stopUSD=stop)))
    with patch.dict(os.environ, BARO_EVAL_APPROVAL=str(permit)), patch('cart_recipe.paid.LEDGER',folder):
        yield


def sample(name):
    if name == 'plan':
        return {'repeats': 2}
    if name == 'dev-review':
        return {'answers': []}
    split = name.split('-')[0]
    cases = [dict(caseId=f'{split}{i}', group=f'{split}{i}', cart=[],
                  body=dict(query=f'{split} query {i}'))
             for i in range({'dev': 60, 'edge': 10, 'final': 30}[split])]
    if name.endswith('-labels'):
        return [dict(caseId=c['caseId'], inputHash=digest(c), comparisons=[dict(proposedGrade=1)])
                for c in cases]
    return cases


class IntegrityTest(unittest.TestCase):
    @unittest.skipUnless((SET / 'lock.json').exists(), 'v3 dataset not installed')
    def test_actual_dataset(self):
        self.assertEqual(validate()['cases'], 100)

    def test_corruption_after_relocking(self):
        for field in ['duplicate', 'leak', 'hash', 'grade', 'missing']:
            with self.subTest(field=field), self.assertRaises(ValueError):
                dev, labels = sample('dev'), sample('dev-labels')
                if field == 'duplicate':
                    dev[1]['caseId'] = labels[1]['caseId'] = dev[0]['caseId']
                    labels[1]['inputHash'] = digest(dev[1])
                if field == 'leak':
                    dev[0]['body'] = sample('final')[0]['body']
                    labels[0]['inputHash'] = digest(dev[0])
                if field == 'hash':
                    labels[0]['inputHash'] = 'stale'
                if field == 'grade':
                    labels[0]['comparisons'][0]['proposedGrade'] = True
                if field == 'missing':
                    dev.pop()
                validate(lambda name: {'dev':dev, 'dev-labels':labels}.get(name) or sample(name))

    def test_unjudged_is_not_a_failure(self):
        labels = sample('dev-labels')
        labels[0]['comparisons'][0]['proposedGrade'] = None
        self.assertEqual(validate(lambda n: labels if n=='dev-labels' else sample(n))['unjudged'], 1)

    def test_repeated_case_does_not_hide_missing_repeat(self):
        with self.assertRaises(ValueError):
            check_repeats([dict(case='D01',repeat=1)]*2, ['D01'], 2)


class BudgetTest(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.folder = Path(tmp.name)
        self.path = self.folder/'approval.json'
        self.plan = {'cases':['A']}
        self.approval = dict(id='new-run', scope='example', inputs=digest(self.plan), maxCalls=4, stopUSD=.02)
        self.env = patch.dict(os.environ, BARO_EVAL_APPROVAL=str(self.path))
        self.env.start()
        self.addCleanup(self.env.stop)

    def start(self, **changes):
        self.path.write_text(json.dumps(self.approval | changes))
        return authorize('example', self.plan, self.folder)

    def test_absent_or_wrong_scope_or_invalid_limits_fail_closed(self):
        with self.assertRaises(ValueError):
            authorize('example', self.plan, self.folder)
        for change in [dict(inputs='wrong'), dict(scope='other'),dict(maxCalls=True),
                       dict(stopUSD=float('nan')),dict(stopUSD=0),dict(id='../old')]:
            with self.assertRaises(ValueError):
                self.start(**change)

    def test_reserve_before_sending_and_no_restart(self):
        guard = self.start()
        guard.reserve(2)
        with self.assertRaises(ValueError):
            guard.reserve(1)
        with self.assertRaises(ValueError):
            self.start()

    def test_usage_missing_and_stop_before_next_batch(self):
        guard = self.start()
        guard.reserve(2)
        guard.record([None,.01])
        self.assertEqual((guard.calls,guard.unknown),(2,1))
        with self.assertRaisesRegex(ValueError,'budget'):
            guard.reserve(3)
        guard.reserve(2)
        guard.record([.01])
        with self.assertRaisesRegex(ValueError,'budget'):
            guard.reserve(1)

    def test_missing_usage_does_not_release_an_attempt(self):
        guard = self.start(maxCalls=1)
        guard.reserve(1)
        guard.record([None])
        with self.assertRaisesRegex(ValueError,'budget'):
            guard.reserve(1)

    @unittest.skipUnless(Path(__file__).with_name('integrated_live.py').exists(), 'optional integrated_live runner')
    def test_integrated_rejects_before_local_or_paid_calls(self):
        from . import integrated_live as live
        with patch.dict(os.environ, OPENAI_API_KEY='fake'), patch.object(live,'snapshot') as snapshot, \
                patch.object(live,'plan',return_value={}):
            with self.assertRaisesRegex(ValueError, 'BARO_EVAL_APPROVAL'):
                live.capture(self.folder/'new',['dev'],240,.20)
            snapshot.assert_not_called()

    @unittest.skipUnless(Path(__file__).with_name('phase5d.py').exists(), 'optional phase5d runner')
    def test_phase5_blocks_without_approval_and_limits_attempts(self):
        from . import phase5d
        plan = dict(jobs=[dict(case='A',arm='D',repeat=1)]*2)
        folder = self.folder/'demo'
        with patch.dict(os.environ, OPENAI_API_KEY='fake'), patch.object(phase5d,'call',
                return_value=dict(plan['jobs'][0],usd=.001)) as send:
            with self.assertRaisesRegex(ValueError,'BARO_EVAL_APPROVAL'):
                phase5d.capture('pairs',plan,True,folder=folder,width=1)
            send.assert_not_called()
            with approved_fixture(self.folder,'phase5/demo/pairs',plan,1), self.assertRaisesRegex(ValueError,'budget'):
                phase5d.capture('pairs',plan,True,folder=folder,width=1)
            send.assert_called_once()

    def test_legacy_retry_uses_one_slot_per_attempt(self):
        from goldenset import run_goldenset as legacy
        guard = self.start(maxCalls=1)
        with patch.object(legacy.urllib.request,'urlopen',side_effect=TimeoutError) as send, \
                patch.object(legacy.time,'sleep'), self.assertRaisesRegex(SystemExit,'budget'):
            legacy.call_openai('fake',legacy.DEFAULT_MODEL,'hello',{},(guard,(.1,.5)))
        self.assertEqual((send.call_count,guard.calls,guard.unknown),(1,1,1))
