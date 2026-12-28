"""Boundary checks for the recovery comparison, without databases or external services."""
import unittest

from acceptance import RPO_US, RTO_US, check_completed, cohort, objective


def score(low, high, write, read):
    return objective(dict(keptStart=0, keptAck=high - low, outage=high, detected=high + 1,
                          newAck=high + 1 + write, readBack=high + 1 + read))


class RecoveryObjectiveTest(unittest.TestCase):
    def test_calls_require_every_drill_once(self):
        lease = 'com.oneul.shareroom.meeting.live.application.MeetingMediaLeaseBoundaryTest'
        completed = [(lease, name) for name in (
            'beforeTwentySeconds()', 'exactlyTwentySeconds()', 'afterTwentySeconds()',
            'threePublishersKeepIndependentScreenSlotsAcrossExpiryAndHandoff()')]
        completed.append(('com.oneul.shareroom.auth.OidcSessionIntegrationTest',
                          'runsTeamAcceptanceInChromeWithMockOidcAndPostgres()'))
        check_completed('calls', completed[::-1])
        for bad in [completed[:3] + completed[4:], completed[:-1] + completed[:1], completed + completed[:1]]:
            with self.assertRaises(SystemExit):
                check_completed('calls', bad)

    def test_cohort_must_match_once(self):
        header = ('COHORT seed=20261221 mode=restore-daily days=90 fingerprint=04d05f529c6d550ab5b291e839a48319 '
                  'smallRollback=eccce32e62d07a5a0840e0c74fd7a853')
        self.assertEqual(cohort(['unrelated', header], 1), header)
        for bad in [[], [header, header], [header.replace('20261221', '20261222')],
                    [header.replace('days=90', 'days=365')], [header.replace('04d05f', '04d050')]]:
            with self.assertRaises(SystemExit):
                cohort(bad, 1)
        with self.assertRaises(SystemExit):
            cohort([header], 10)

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
