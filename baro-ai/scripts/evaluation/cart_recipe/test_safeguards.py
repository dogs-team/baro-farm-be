import json
import os
import unittest
from hashlib import sha256
from pathlib import Path
from contextlib import contextmanager
from tempfile import TemporaryDirectory
from unittest.mock import patch

from zipfile import ZipFile

from . import evidence
from .evidence import digest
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


class EvidenceTest(unittest.TestCase):
    def test_load_rejects_changed_bytes_even_if_json_is_equivalent(self):
        with TemporaryDirectory() as folder, patch.object(evidence, 'SET', Path(folder)):
            original = b'{"a":1}'
            lock = {'sha256': {'dev.json': sha256(original).hexdigest()}}
            (Path(folder) / 'lock.json').write_text(json.dumps(lock))
            path = Path(folder) / 'dev.json'
            path.write_bytes(original)
            self.assertEqual(evidence.load('dev'), {'a': 1})

            path.write_bytes(b'{"a": 1}')
            with self.assertRaisesRegex(ValueError, 'digest mismatch'):
                evidence.load('dev')

    def test_shared_group_or_case_id_rejects_final_sample(self):
        dev = dict(group='국', caseId='D1', cart=[], body={})
        final = dict(group='찜', caseId='F1', cart=[], body={})
        for field in ('group', 'caseId'):
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, 'split leakage'):
                evidence.check_split([dev], [final | {field: dev[field]}])

    def test_same_value_in_different_fields_is_allowed(self):
        dev = dict(group='A', caseId='D1', cart=[], body={})
        final = dict(group='B', caseId='F1', cart=[dict(productId='A')], body={})
        evidence.check_split([dev], [final])


class IntegrityTest(unittest.TestCase):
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
    """임시 승인 파일과 장부로 유료 호출 전후의 한도를 확인한다."""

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
        invalid_approvals = [
            dict(inputs='wrong'), dict(scope='other'), dict(maxCalls=True),
            dict(stopUSD=float('nan')), dict(stopUSD=0), dict(id='../old'),
        ]
        for change in invalid_approvals:
            with self.subTest(change=change), self.assertRaises(ValueError):
                self.start(**change)
        self.assertEqual(list(self.folder.glob('*.jsonl')), [])

    def test_reserve_before_sending_and_no_restart(self):
        guard = self.start()
        guard.reserve(2)
        with self.assertRaises(ValueError):
            guard.reserve(1)
        with self.assertRaises(ValueError):
            self.start()

    def test_rejected_reservation_leaves_the_full_allowance_available(self):
        guard = self.start(maxCalls=2)
        for size in (True, 0, -1, 3):
            with self.subTest(size=size), self.assertRaisesRegex(ValueError, 'budget'):
                guard.reserve(size)

        guard.reserve(2)
        self.assertEqual(guard.pending, 2)

    def test_invalid_results_keep_the_reservation_and_block_new_calls(self):
        guard = self.start()
        guard.reserve(2)
        for costs, error in [
            ([], 'missing or unexpected model calls'),
            ([.01, .01, .01], 'missing or unexpected model calls'),
            ([.01, -.01], 'invalid cost'),
            ([.01, float('inf')], 'invalid cost'),
        ]:
            with self.subTest(costs=costs), self.assertRaisesRegex(ValueError, error):
                guard.record(costs)
        with self.assertRaisesRegex(ValueError, 'pending requests'):
            guard.reserve(1)

        ledger = [json.loads(line) for line in guard.file.read_text().splitlines()]
        self.assertEqual(ledger[1:], [dict(calls=0, pending=2, unknown=0, knownUSD='0')])

    def test_unused_reservations_are_released_but_unknown_costs_still_count(self):
        guard = self.start(maxCalls=3)
        # 모델을 두 번 호출할 수 있도록 예약해도 요청 해석에서 끝나면 한 번만 사용한다.
        guard.reserve(2)
        guard.record([None])
        guard.reserve(2)
        guard.record([.005, .005])

        with self.assertRaisesRegex(ValueError, 'budget'):
            guard.reserve(1)
        last_entry = json.loads(guard.file.read_text().splitlines()[-1])
        self.assertEqual(last_entry, dict(calls=3, pending=0, unknown=1, knownUSD='0.010'))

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

    def test_integrated_rejects_before_local_or_paid_calls(self):
        from . import integrated_live as live
        with patch.dict(os.environ, OPENAI_API_KEY='fake'), patch.object(live,'load',return_value=[]), patch.object(live,'snapshot') as snapshot, \
                patch.object(live,'plan',return_value={}):
            with self.assertRaisesRegex(ValueError, 'BARO_EVAL_APPROVAL'):
                live.capture(self.folder/'new',['dev'],240,.20)
            snapshot.assert_not_called()

    def test_phase5_blocks_without_approval_and_limits_attempts(self):
        from . import batch
        plan = dict(jobs=[dict(case='A',arm='D',repeat=1)]*2)
        folder = self.folder/'demo'
        with patch.dict(os.environ, OPENAI_API_KEY='fake'), patch.object(batch,'call',
                return_value=dict(plan['jobs'][0],usd=.001)) as send:
            with self.assertRaisesRegex(ValueError,'BARO_EVAL_APPROVAL'):
                batch.capture('pairs',plan,True,folder=folder,width=1)
            send.assert_not_called()
            with approved_fixture(self.folder,'phase5/demo/pairs',plan,1), self.assertRaisesRegex(ValueError,'budget'):
                batch.capture('pairs',plan,True,folder=folder,width=1)
            send.assert_called_once()


class IntegratedBuildTest(unittest.TestCase):
    @contextmanager
    def live_fixture(self):
        from . import app, integrated_live as live
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            jar = root/'build/libs/baro-ai-test.jar'
            jar.parent.mkdir(parents=True)
            with ZipFile(jar, 'w') as archive:
                for name, symbol in [('RecipeRecommendService', 'RecipePurchaseService'),
                                     ('RecipePurchaseService', 'PurchaseTarget'),
                                     ('RecipeChoiceValidator', 'singleQuoteIn'),
                                     ('RecipePrompts', ''), ('IngredientPrompts', ''),
                                     ('LlmClientConfig', 'gpt-6-luna')]:
                    archive.writestr(f'BOOT-INF/classes/{name}.class', symbol)
            java = root/'EvaluationApp.java'
            java.write_bytes(b'class EvaluationApp {}')
            with patch.object(app, 'ROOT', root), patch.object(live, 'ROOT', root), \
                    patch.object(app, '__file__', str(root/'app.py')), \
                    patch.dict(os.environ, OPENAI_API_KEY='fake'), \
                    patch.object(live, 'load', return_value=[]), patch.object(live, 'snapshot') as snapshot, \
                    patch.object(live, 'catalog_lock', return_value=live.read(live.SET/'lock.json')['catalog']), \
                    patch.object(app.subprocess, 'run') as compiler, \
                    patch.object(app.subprocess, 'Popen', side_effect=RuntimeError('JVM started')) as start:
                snapshot.return_value = {'meta': {'version': 1}}
                with approved_fixture(root, 'integrated/run', live.plan({'dev': []})):
                    yield live, root, {'java': java, 'jar': jar}, snapshot, compiler, start

    def test_plan_tracks_java_and_jar_contents(self):
        for target in ('java', 'jar'):
            with self.subTest(target=target), self.live_fixture() as (live, _, files, *_):
                before = live.plan({'dev': []})['build']
                files[target].write_bytes(files[target].read_bytes() + b' ')
                self.assertNotEqual(live.plan({'dev': []})['build'], before)

    def test_capture_rejects_replaced_java_or_jar_before_jvm_start(self):
        for target in ('java', 'jar'):
            with self.subTest(target=target), self.live_fixture() as (live, root, files, snapshot, compiler, start):
                def replace_after_approval():
                    files[target].write_bytes(files[target].read_bytes() + b' ')
                    return snapshot.return_value

                snapshot.side_effect = replace_after_approval
                with self.assertRaisesRegex(ValueError, 'build'):
                    live.capture(root/'run', ['dev'], 2, .2)
                compiler.assert_not_called()
                start.assert_not_called()

    def test_capture_starts_jvm_with_approved_java_and_jar(self):
        with self.live_fixture() as (live, root, files, _, compiler, start):
            def compile_after_source_change(args, **kwargs):
                approved = files['java'].read_bytes()
                files['java'].write_bytes(b'changed')
                self.assertEqual(Path(args[-1]).read_bytes(), approved)

            compiler.side_effect = compile_after_source_change
            with self.assertRaisesRegex(RuntimeError, 'JVM started'):
                live.capture(root/'run', ['dev'], 2, .2)
            start.assert_called_once()
