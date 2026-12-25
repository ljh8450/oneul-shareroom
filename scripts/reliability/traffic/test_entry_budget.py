import json
from pathlib import Path
import runpy
import unittest

ROOT = Path(__file__).resolve().parent
evaluate = runpy.run_path(str(ROOT / 'entry_budget.py'))['evaluate']


class EntryBudgetTest(unittest.TestCase):
    def setUp(self):
        self.data = json.loads((ROOT / 'entry-sample.json').read_text(encoding='utf-8'))

    def test_model(self):
        report = evaluate(self.data)
        self.assertEqual(report['budget']['original'], [4447565591, 4303309345])
        self.assertTrue(report['budget']['standard']['monthOK'])
        self.assertTrue(report['budget']['standard']['dailyMeanOK'])
        self.assertFalse(report['budget']['gzip']['monthOK'])
        self.assertFalse(report['budget']['pc90']['monthOK'])
        self.assertFalse(report['budget']['noIdle']['monthOK'])
        self.assertTrue(all(value >= 0 for value in report['budget']['added']))

    def test_separate_journey_and_slowest_route(self):
        row = self.data['candidate'][0]['panels'][4]
        self.assertEqual([row['people'], row['spread'], row['round']], [100, 0, 1])
        row['paths95us'] = {'/api/me': 1, '/api/today/panels?date=DATE': 300000}
        row['journey95us'] = 300001
        target = evaluate(self.data)['candidate']['desktop']['100/0']
        self.assertEqual(target['api'][0], 300000)
        self.assertEqual(target['journey'][0], 300001)
        self.assertEqual(target['apiPass'], sum(x <= 300000 for x in target['api']))
        self.assertEqual(target['journeyPass'], sum(x <= 300000 for x in target['journey']))

    def test_missing_me(self):
        del self.data['candidate'][0]['panels'][4]['paths95us']['/api/me']
        with self.assertRaises(ValueError):
            evaluate(self.data)

    def test_changed_volume(self):
        self.data['candidate'][0]['changed'][0]['requests'] -= 1
        with self.assertRaises(ValueError):
            evaluate(self.data)

    def test_bad_reference(self):
        self.data['control'][1]['check'][0]['errors'] = 1
        with self.assertRaises(ValueError):
            evaluate(self.data)

    def test_duplicated_round(self):
        panels = self.data['control'][0]['panels']
        panels[4] = panels[10]
        with self.assertRaises(ValueError):
            evaluate(self.data)


if __name__ == '__main__':
    unittest.main()
