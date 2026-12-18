import unittest
from . import interpret as p


class ProbeTest(unittest.TestCase):
    def test_balanced(self):
        rows = p.order(['D01', 'D02'])
        self.assertEqual(len(set(rows)), 16)
        self.assertEqual({k[2] for k in rows[:4]}, set('ABCD'))

    def test_input_does_not_contain_labels(self):
        c = dict(body=dict(query='국'), cart=[dict(productId='p')], answer='secret')
        data = p.message(c, {'p':dict(normalizedIngredientName='무')}, 'start')
        self.assertNotIn('secret', data)
        self.assertIn('"term":"무"', data)

    def test_consistent_errors_are_not_correct(self):
        from .interpret_score import summarize
        r = dict(caseId='D01', ms=3200, valid=True, raw={'x':1}, terms=[[],[]],
                 correct=[0,0], expected=[2,0], extra=[0,0], exact=False, usd=0)
        score = summarize([r,r])
        self.assertEqual((score['same'],score['exact'],score['slow']),(1,0,2))

    def test_correct_but_rejected_is_not_usable(self):
        from .interpret_score import summarize
        r = dict(caseId='D01', ms=1000, valid=False, raw={'x':1}, terms=[['무'],[]],
                 correct=[1,0], expected=[1,0], extra=[0,0], exact=True, usd=0)
        score = summarize([r,r])
        self.assertEqual((score['exact'],score['exactValid'],score['under3']),(2,0,0))

    def test_production_prompt_does_not_duplicate_the_experiment_suffix(self):
        extra = (p.HERE / 'interpret-v2.txt').read_text()
        self.assertEqual(p.variants('base' + extra), ['base', 'base' + extra])
