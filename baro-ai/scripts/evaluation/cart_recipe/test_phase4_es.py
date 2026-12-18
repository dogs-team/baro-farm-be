import unittest
from .phase4_es import filters, combine, base_query, verify


class EsTest(unittest.TestCase):
    def setUp(self):
        self.row=dict(cart=['계란','달걀','감자'],input=dict(requiredIngredients=['감자'],
            excludedIngredients=['달걀'],semanticQuery='국물'))
        self.alias={'달걀':'달걀','계란':'달걀'}

    def test_same_constraints(self):
        q=filters(self.row,self.alias)['bool']
        self.assertEqual(q['minimum_should_match'],1)
        self.assertEqual(len(q['should']),1)
        self.assertEqual(q['filter'],[{'term':{'keys':'감자'}}])
        self.assertEqual(len(q['must_not']),2)
        self.assertEqual(base_query(self.row,self.alias)['query']['bool'],q)

    def test_no_leak(self):
        with self.assertRaises(ValueError):
            combine(['a'],['a'],['b'])

    def test_no_preference(self):
        self.row['input']['semanticQuery']=''
        self.assertEqual(verify(self.row,['a'],lambda *_: self.fail()),(['a'],[],[]))

    def test_duplicate(self):
        with self.assertRaises(ValueError):
            combine(['a'],['a','a'],[])

    def test_selection_requires_two_improved_rounds_and_budget(self):
        from .phase4_es_score import select
        stats={m:dict(hit=100,top=90,p95=30,repeat=[50,50]) for m in ('base','lex','vec','both')}
        stats['lex'].update(repeat=[52,52],hit=104)
        stats['vec'].update(repeat=[55,55],hit=110,p95=101)
        stats['both'].update(repeat=[50,56],hit=106)
        self.assertEqual(select(stats),'lex')

    def test_unresolved_is_not_a_negative_label(self):
        from .phase4_es_score import evaluate
        rows=[(dict(case='q',repeat=1,violations=['b']),
               dict(ranks={'lex':['a','b']},times={'lex':2}))]
        grades={('q','a'):None,('q','b'):2}
        self.assertEqual(evaluate(rows,grades,'lex',1)['unknown'],1)
        result=evaluate(rows,grades,'lex',3)
        self.assertEqual((result['hit'],result['violations'],result['precision']), (1,1,[None,0]))
