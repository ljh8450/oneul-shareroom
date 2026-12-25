import json
from pathlib import Path
import runpy
import unittest

root = Path(__file__).resolve().parent
assess = runpy.run_path(str(root/'focus_budget.py'))['assess']


class FocusBudgetTest(unittest.TestCase):
    def setUp(self):
        self.data = json.loads((root/'focus-sample.json').read_text(encoding='utf-8'))

    def test_boundary(self):
        result = assess(self.data)
        self.assertEqual(result['before'], [5341747304,5251019620])
        self.assertEqual(result['minBrPctAll200'], 51)
        self.assertEqual(len(result['cases']),12)
        self.assertEqual(result['cases'][8]['monthly'],[4447565591,4303309345])
        self.assertTrue(result['cases'][8]['withinDayMean'])
        self.assertFalse(result['stress']['pc90']['withinMonth'])
        self.assertTrue(result['stress']['gzipCache20']['withinMonth'])
        self.assertFalse(result['stress']['noIdleCredit']['withinMonth'])
        self.assertTrue(all(not c['withinMonth'] for c in result['cases']
                            if c['changed']==100 and c['br']<=50))

    def test_missing_batch(self):
        self.data['fallback']['same'].pop()
        with self.assertRaises(ValueError):
            assess(self.data)

    def test_duplicate(self):
        row = next(r for r in self.data['live']['after'] if r['phase']=='busy')
        self.data['live']['after'].append(row)
        with self.assertRaises(ValueError):
            assess(self.data)

    def test_cannot_save_by_losing_messages(self):
        next(r for r in self.data['live']['after'] if r['phase']=='busy')['messages'] -= 1
        with self.assertRaises(ValueError):
            assess(self.data)

    def test_panel_mismatch(self):
        self.data['panelCheck'][0]['errors'] = 1
        with self.assertRaises(ValueError):
            assess(self.data)


if __name__=='__main__':
    unittest.main()
