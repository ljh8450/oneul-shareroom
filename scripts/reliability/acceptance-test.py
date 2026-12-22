"""Boundary checks for the recovery comparison, without databases or external services."""
import unittest

from acceptance import RPO_US, RTO_US, objective


def score(low, high, write, read):
    return objective(dict(keptStart=0, keptAck=high - low, outage=high, detected=high + 1,
                          newAck=high + 1 + write, readBack=high + 1 + read))


class RecoveryObjectiveTest(unittest.TestCase):
    def test_at_both_limits(self):
        result = score(RPO_US - 1, RPO_US, RTO_US, RTO_US)
        self.assertEqual((result['window'], result['writeWithin'], result['readWithin']), ('within', True, True))
        self.assertEqual(result['production'], 'unassessed')

    def test_ambiguous_commit(self):
        self.assertEqual(score(RPO_US, RPO_US + 1, 1, 2)['window'], 'uncertain')

    def test_outside_both_limits(self):
        result = score(RPO_US + 1, RPO_US + 2, RTO_US + 1, RTO_US + 2)
        self.assertEqual((result['window'], result['writeWithin']), ('outside', False))

    def test_read_after_deadline(self):
        result = score(1, 2, RTO_US - 1, RTO_US + 1)
        self.assertTrue(result['writeWithin'])
        self.assertFalse(result['readWithin'])

    def test_invalid_boundary(self):
        with self.assertRaises(SystemExit):
            score(2, 1, 3, 4)


if __name__ == '__main__':
    unittest.main()
