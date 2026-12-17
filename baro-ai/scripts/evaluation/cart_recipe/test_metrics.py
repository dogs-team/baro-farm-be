"""Offline tests for the table. The archived requests are not required."""
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from .evidence import digest
from .metrics import BASE, LIVE, EVIDENCE, REPORT, compare, export, render


def rows(prefix, size, cost):
    return [
        dict(caseId=f'{prefix}{i}', repeat=rep, cart={'p': 1}, request={'query': str(i)},
             http=200, elapsedMs=2500, response=dict(reason='OK', missingRecommendations=[]),
             trace=dict(models=[dict(attempted=True, costUSD=cost)]))
        for i in range(size) for rep in (1, 2)
    ]


class ReportTest(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        (self.root / BASE).mkdir()
        (self.root / LIVE).mkdir()
        self.base = rows('D', 60, .002)
        self.base[0]['response']['reason'] = 'GENERATION_FAILED'
        self.dev = rows('D', 60, .001)
        self.dev[1]['trace']['models'][0].pop('costUSD')
        self.final = rows('F', 30, .001)
        self.write_runs()

    def write_runs(self):
        for run, name, data in [(BASE, 'rows', self.base), (LIVE, 'dev', self.dev), (LIVE, 'final', self.final)]:
            folder = self.root / run
            (folder / (name + '.json')).write_text(json.dumps(data))
            if run == BASE:
                (folder / 'complete.json').write_text(json.dumps(dict(rows=digest(data))))
            else:
                (folder / (name + '-complete.json')).write_text(json.dumps(digest(data)))
        (self.root / LIVE / 'complete.json').write_text(json.dumps(dict(calls=180, knownUSD=.179)))

    def test_separate_denominators_and_unknown_usage(self):
        table = render(export(self.root))
        self.assertIn('119/120', table)
        self.assertIn('1/120', table)
        self.assertIn('118쌍', table)
        self.assertIn('50.4%', table)
        self.assertIn('50.0%', table)
        compare(table, render(export(self.root)))

    def test_partial_cost_counts_calls_but_excludes_the_request_from_pairs(self):
        data = export(self.root)
        data['dev'][2]['usage'].append(None)
        data['calls'] += 1

        table = render(data)
        self.assertIn('| 2/121 | $0.1190000 |', table)
        self.assertIn('**117쌍**에서는 $0.2340000에서 $0.1170000', table)

    def test_no_model_calls_cannot_be_compared_as_free_successes(self):
        data = export(self.root)
        for row in data['baseline']:
            row['usage'] = []
        with self.assertRaisesRegex(ValueError, 'no comparable successful requests'):
            render(data)

    def test_integrated_totals_must_match_development_and_final_runs(self):
        for field, incorrect in [('calls', 120), ('knownUSD', .119)]:
            with self.subTest(field=field):
                data = export(self.root)
                data[field] = incorrect
                with self.assertRaisesRegex(ValueError, 'integrated call count or cost mismatch'):
                    render(data)

    def test_reject_modified_number_scope_or_window(self):
        table = render(export(self.root))
        for old, new in [('119/120', '120/120'), ('118쌍', '120쌍'), ('HTTP', '검색'), ('50.4%', '50.0%')]:
            with self.subTest(field=old), self.assertRaises(ValueError):
                compare(table.replace(old, new), table)

    def test_check_input_even_if_count_unchanged_and_relocked(self):
        self.dev[-1]['cart']['p'] = 2
        self.write_runs()
        with self.assertRaisesRegex(ValueError, 'changed input'):
            render(export(self.root))

    def test_duplicate_cannot_replace_missing_repeat(self):
        self.dev[-1]['repeat'] = 1
        self.write_runs()
        with self.assertRaisesRegex(ValueError, 'duplicate'):
            render(export(self.root))

    def test_missing_or_changed_capture(self):
        path = self.root / LIVE / 'dev.json'
        path.write_text('[]')
        with self.assertRaisesRegex(ValueError, 'recorded run'):
            render(export(self.root))
        path.unlink()
        with self.assertRaises(FileNotFoundError):
            render(export(self.root))


class PublishedMetricsTest(unittest.TestCase):
    def test_published_table_without_build_directory(self):
        compare(REPORT.read_text(), render(json.loads(EVIDENCE.read_text())))

    def test_change_hidden_by_rounding_still_changes_evidence_digest(self):
        data = json.loads(EVIDENCE.read_text())
        data['dev'][0]['elapsedMs'] += .00001
        with self.assertRaises(ValueError):
            compare(REPORT.read_text(), render(data))
