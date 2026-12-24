"""Exercise durable scheduling with synthetic time, storage and no network."""
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import tempfile
import types
import unittest
from unittest.mock import patch

import archive
import schedule


class ScheduleTest(unittest.TestCase):
    def setUp(self):
        base = Path(self.enterContext(tempfile.TemporaryDirectory())).resolve()
        self.config = base / 'local.json'
        self.settings = dict(month='2026-12', allocated_bytes=1000, full_max_bytes=100,
                             ledger_max_bytes=10, recipient_file=str(base / 'public'))
        for name in ('state_dir', 'ledger_store', 'full_store'):
            folder = base / name
            folder.mkdir(mode=0o700)
            self.settings[name] = str(folder)
        self.root = Path(self.settings['state_dir'])
        self.configure()
        self.now = self.enterContext(patch('schedule.time.time'))
        self.now.return_value = int(dt.datetime(2026, 12, 23, tzinfo=dt.UTC).timestamp())
        for name in ('windows_private', 'source_env', 'keyfile'):
            self.enterContext(patch('archive.' + name))
        self.create = self.enterContext(patch('archive.publish', side_effect=self.publish))
        self.assertEqual(self.tick('init')['status'], 'attention')

    def configure(self, **changes):
        self.settings.update(changes)
        self.config.write_text(json.dumps(self.settings), encoding='utf8')
        if os.name == 'posix':
            self.config.chmod(0o600)

    def tick(self, action='run'):
        return schedule.tick(self.config, action)

    def publish(self, store, recipient, limit, ledger):
        stamp = dt.datetime.fromtimestamp(self.now.return_value, dt.UTC).strftime('%Y%m%dT%H%M%SZ')
        path = store / (archive.prefix(ledger) + stamp + '-' + 'a' * 24)
        path.mkdir(mode=0o700)
        (path / archive.CIPHER).write_bytes(b'fixture')
        checksum = hashlib.sha256(b'fixture').hexdigest() + '  archive.age\n'
        (path / archive.CHECKSUM).write_bytes(checksum.encode('ascii'))
        return 7, path

    def test_same_size_corruption_in_both_stores(self):
        self.assertEqual(self.tick()['status'], 'ok')
        for name, filename in [('ledger', archive.CIPHER), ('full', archive.CHECKSUM)]:
            item, = Path(self.settings[name + '_store']).glob('*/' + filename)
            original = item.read_bytes()
            item.write_bytes(b'!' + original[1:])
            report = self.tick('status')
            self.assertEqual(report['status'], 'attention')
            self.assertEqual(report['after'][name]['freshness'], 'invalid')
            item.write_bytes(original)
        self.assertEqual(self.create.call_count, 2)

    def test_bad_publication_is_not_accepted_as_success(self):
        def damaged(*args):
            size, path = self.publish(*args)
            (path / archive.CIPHER).write_bytes(b'changed')
            return size, path
        self.create.side_effect = damaged
        report = self.tick()
        self.assertEqual(report['status'], 'failed')
        self.assertEqual(report['after']['full']['lastAttempt'], 'failed')
        self.assertIsNone(report['after']['ledger']['ageSeconds'])
        self.assertEqual(self.tick()['remainingReservedBudgetBytes'], 780)
        self.assertEqual(self.create.call_count, 2)

    def test_reservation_floor_and_exact_exhaustion(self):
        self.configure(allocated_bytes=300, ledger_reserve_bytes=100)
        self.assertEqual(self.tick()['remainingReservedBudgetBytes'], 0)
        self.now.return_value += 300
        self.assertEqual(self.tick()['after']['ledger']['lastAttempt'], 'budget')
        self.assertEqual(self.create.call_count, 2)

    def test_floor_cannot_reduce_existing_charge(self):
        for value in (False, 0, -1, '256', None):
            self.configure(ledger_reserve_bytes=value)
            with self.assertRaises(archive.Refused):
                self.tick()
        self.create.assert_not_called()
        self.configure(ledger_reserve_bytes=1)
        self.assertEqual(self.tick()['remainingReservedBudgetBytes'], 780)

    def test_month_rollover_stops_between_ledger_and_full(self):
        self.now.return_value = int(dt.datetime(2026, 12, 31, 23, 59, 58, tzinfo=dt.UTC).timestamp())
        def at_midnight(*args):
            self.now.return_value += 2
            return self.publish(*args)
        self.create.side_effect = at_midnight
        with self.assertRaisesRegex(archive.Refused, 'review-month'):
            self.tick()
        self.assertEqual(self.create.call_count, 1)
        self.assertEqual(json.loads((self.root/'schedule-state.json').read_text())['reserved'], 20)

    def test_missing_bundle_even_with_recent_success(self):
        self.tick()
        manifest, = Path(self.settings['full_store']).glob('*/SHA256SUMS')
        manifest.unlink()
        report = self.tick('status')
        self.assertEqual(report['status'], 'attention')
        self.assertEqual(report['after']['full']['freshness'], 'missing')

    def test_status_ledger_and_daily_slots(self):
        self.assertEqual(self.tick('status')['after']['full']['freshness'], 'missing')
        self.create.assert_not_called()
        result = self.tick()
        self.assertEqual(result['remainingReservedBudgetBytes'], 780)
        self.assertEqual(result['status'], 'ok')
        for delay in (0, 60, 239, 1, 86100):
            self.now.return_value += delay
            self.tick()
        self.assertEqual([item.args[-1] for item in self.create.call_args_list], [True, False, True, True, False])
        self.now.return_value += 86401
        self.assertEqual(self.tick('status')['after']['full']['freshness'], 'stale')

    def test_failed_attempts_do_not_refund_or_retry(self):
        self.create.side_effect = OSError('private')
        self.assertEqual(self.tick()['status'], 'failed')
        self.now.return_value += 60
        result = self.tick()
        self.assertNotIn('private', str(result))
        self.assertEqual(self.create.call_count, 2)
        self.assertEqual(result['remainingReservedBudgetBytes'], 780)

    def test_crash_preserves_intent(self):
        self.create.side_effect = KeyboardInterrupt
        with self.assertRaises(KeyboardInterrupt):
            self.tick()
        self.create.side_effect = self.publish
        result = self.tick()
        self.assertEqual(result['after']['ledger']['lastAttempt'], 'unknown')
        self.assertFalse(self.create.call_args.args[-1])
        self.assertEqual(result['remainingReservedBudgetBytes'], 780)

    def test_reject_reset_overlap_and_clock_reversal(self):
        with self.assertRaisesRegex(archive.Refused, 'already-initialized'):
            self.tick('init')
        with archive.publishing(self.root), self.assertRaisesRegex(archive.Refused, 'busy'):
            self.tick()
        self.now.return_value -= 1
        with self.assertRaisesRegex(archive.Refused, 'clock-reversed'):
            self.tick()
        self.create.assert_not_called()

    def test_no_budget_or_unreviewed_month(self):
        self.configure(allocated_bytes=19)
        self.assertEqual(self.tick()['after']['ledger']['lastAttempt'], 'budget')
        self.configure(allocated_bytes=1000)
        self.tick()
        self.now.return_value += 10 * 86400
        with self.assertRaisesRegex(archive.Refused, 'review-month'):
            self.tick()
        self.create.assert_not_called()
        self.configure(month='2027-01')
        self.assertEqual(self.tick()['remainingReservedBudgetBytes'], 780)

    def test_limits_and_nondefault_interval(self):
        for invalid in (0, -10, True, '100', None):
            self.configure(ledger_max_bytes=invalid)
            with self.assertRaises(archive.Refused):
                self.tick()
        self.create.assert_not_called()
        self.configure(ledger_max_bytes=10, ledger_minutes=15)
        self.tick()
        self.now.return_value += 600
        self.tick()
        self.assertEqual(self.create.call_count, 2)

    def test_segmented_is_opt_in_and_keeps_the_ledger_and_original_budget(self):
        from unittest.mock import Mock
        def publish(store, recipient, cfg, limit, previous):
            self.assertEqual(limit, 2_000_000)
            now = int(self.now.return_value)
            stamp = dt.datetime.fromtimestamp(now, dt.UTC).strftime('%Y%m%dT%H%M%SZ')
            path = store / ('segments-' + stamp + '-' + 'a' * 24)
            path.mkdir(mode=0o700)
            fixture = str(now).encode()
            pin = hashlib.sha256(fixture).hexdigest()
            (path/'segments.zip').write_bytes(fixture)
            (path/archive.CHECKSUM).write_text(pin+'  segments.zip\n', encoding='ascii', newline='')
            return path, pin, dict(plannedCopyBytes=1_600_000, copyBytes=1_500_000, allCopyBytes=3_000_000,
                                   storedBytes=len(fixture))
        pk = Mock(side_effect=publish)
        self.enterContext(patch.dict('sys.modules', {'daily_segments': types.SimpleNamespace(
            MAX_TOTAL=10_000_000, publish=pk)}))
        self.configure(allocated_bytes=20_000_000, full_max_bytes=2_000_000,
                       segments={'max_snapshot_bytes': 7_000_000})
        status = self.tick()
        self.assertEqual(status['remainingReservedBudgetBytes'], 15_999_980)
        self.assertTrue(status['after']['full']['capacityWarning'])
        self.assertEqual(status['status'], 'attention')
        self.assertIsNone(pk.call_args.args[-1])
        self.now.return_value += 86_400
        self.tick()
        self.assertEqual(len(pk.call_args.args[-1][1]),64)
        prior_bundle, prior_pin = pk.call_args.args[-1]
        self.assertEqual((self.root / (prior_bundle + '.sha256')).read_text().strip(), prior_pin)
        self.assertEqual(len(list(self.root.glob('segments-*.sha256'))), 2)
        with self.assertRaises(FileExistsError):
            schedule.keep_daily_pin(self.root, prior_bundle, '0' * 64)
        self.assertEqual(pk.call_count, 2)
        self.assertEqual([c.args[-1] for c in self.create.call_args_list], [True,True])
        state = json.loads((self.root/'schedule-state.json').read_text())
        path = Path(self.settings['full_store']) / state['jobs']['full']['bundle']
        (path/'segments.zip').write_bytes(b'wrong')
        altered = hashlib.sha256(b'wrong').hexdigest()
        (path/archive.CHECKSUM).write_bytes((altered+'  segments.zip\n').encode('ascii'))
        self.assertEqual(self.tick('status')['after']['full']['freshness'], 'invalid')
        self.now.return_value += 86_400
        status = self.tick()
        self.assertEqual(status['status'],'failed')
        self.assertEqual(status['after']['ledger']['lastAttempt'], 'ok')
        self.assertEqual(pk.call_count, 2)
        self.assertEqual(self.create.call_count, 3)
        self.settings.pop('segments')
        self.configure()
        self.now.return_value += 86_400
        self.assertEqual(self.tick()['status'], 'ok')
        self.assertEqual(self.create.call_count, 5)


if __name__ == '__main__':
    unittest.main()
