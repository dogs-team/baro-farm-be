import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

from . import phase5_brief_preference as preference
from .phase5_brief import ARMS, make_plan
from .phase5_brief_score import majority, paired, summarize, review_tokens
from .phase5 import digest


class BriefTest(unittest.TestCase):
    def setUp(self):
        self.rows = [dict(case='D11', repeat=1, arm=arm) for arm in ARMS]
        self.prompts = [dict(schema={}, prompt=s+'\n상품 [1]')
                        for s in ['조리', '추천', '한 문장만']]
        self.old = dict(model='m', schemas={'D': {}}, inputHash='h',
                        jobs=[dict(r, prompt=p['prompt']) for r,p in zip(self.rows[:2], self.prompts)])

    def test_prior_prompts_and_payload_must_match(self):
        plan = make_plan(self.old, self.rows, self.prompts)
        self.assertEqual(len(plan['jobs']), 3)
        for i in range(3):
            altered = list(self.prompts)
            altered[i] = dict(altered[i], prompt=altered[i]['prompt']+'changed')
            with self.assertRaises(ValueError):
                make_plan(self.old, self.rows, altered)
        self.prompts[2]['schema'] = {'different': True}
        with self.assertRaises(ValueError):
            make_plan(self.old, self.rows, self.prompts)

    def test_blind_material_cannot_change_after_review(self):
        value = dict(answer='감자와 어묵을 같이 볶아요.', cited=[1])
        token = digest(dict(title='볶음', **value))[:20]
        group = dict(title='볶음', answers=[dict(value, token=token)])
        self.assertEqual(review_tokens([group]), [token])
        with self.assertRaises(ValueError):
            review_tokens([group, group])
        group['answers'][0]['cited'] = [2]
        with self.assertRaises(ValueError):
            review_tokens([group])

    def test_majority_and_unanimity_are_distinct(self):
        ballots = [{'a': [1, x, 0, '']} for x in (1, 0, 1)]
        results, agreement = majority(['a'], ballots)
        self.assertEqual(results['a'], dict(grounded=True, cited=True, useful=False))
        self.assertEqual(agreement, dict(grounded=1, cited=0, useful=1))
        for wrong in [{}, {'a': [0, 1, 0, '']}, {'a': [1, 1, 2, '']}]:
            with self.assertRaises(ValueError):
                majority(['a'], ballots[:2]+[wrong])

    def test_tie_and_split_are_separate_from_a_win(self):
        with TemporaryDirectory() as folder, patch.object(preference, 'OUT', Path(folder)), \
                patch.object(preference, 'DATA', Path(folder)):
            order = dict(A='brief', B='D', C='reason')
            mapping = dict(first=order, second=order, third=order)
            for i, choices in enumerate(('ATA', 'BTC', 'ACB')):
                preference.write(Path(folder)/f'pick{i}.json',
                                 {t:[v, 'review'] for t,v in zip(mapping, choices)})
            with patch('builtins.print'):
                preference.score(mapping)
            result = preference.read(Path(folder)/'preference.json')
            self.assertEqual(result['majority'], dict(brief=1, tie=1, split=1))

    def test_no_match_counts_against_selection_but_has_no_text(self):
        row = dict(id='r', status='MATCH', evaluated=True, ok=True, grade=2, joint=True, chars=20,
                   grounded=True, cited=True, useful=True, ms=1200, usd=.0002, input=1000, output=200,
                   violation=False, banned=False, cards=[], ingredients=[])
        sample = {i:row for i in range(112)}
        sample[1] = dict(row, status='NO_MATCH', id=None, ok=False, grade=None, joint=False,
                         grounded=False, cited=False, useful=False, chars=0)
        sample[112] = dict(row, evaluated=False, grade=None, ok=False, joint=False)
        result = summarize(sample)
        self.assertEqual((result['answers'], result['selected'], result['joint']), (112,111,111))
        other = dict(sample)
        other[1] = row
        other[2] = dict(row, id='other')
        pairs = paired({'D':sample, 'brief':other}, 'D')
        self.assertEqual(pairs['same'], 111)
        self.assertEqual(pairs['joint'], {'01':1,'11':111})
