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
import segment_preflight


class ScheduleFixture(unittest.TestCase):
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


class ScheduleTest(ScheduleFixture):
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


class SegmentPreflightTest(ScheduleFixture):
    """Use real scheduler receipts and seed validation. Tooling and DB writers are synthetic."""

    def setUp(self):
        super().setUp()
        self.now.return_value = int(dt.datetime(2026, 12, 25, 6, 5, tzinfo=dt.UTC).timestamp())
        self.configure(full_max_bytes=16_777_216, ledger_max_bytes=32_768, ledger_minutes=120,
                       ledger_reserve_bytes=2_097_152, allocated_bytes=528_482_304)
        self.assertEqual(self.tick()['status'], 'ok')
        self.state = self.root / 'schedule-state.json'
        self.set_state(reserved=142_606_336)
        self.before = self.config.read_bytes()
        self.state_before = self.state.read_bytes()
        self.full = Path(self.settings['full_store'])
        self.recipient = Path(self.settings['recipient_file'])
        self.recipient.write_bytes(b'age1' + b'a'*58)
        archive.keyfile.side_effect = lambda path, store: path
        archive.source_env.reset_mock()
        self.plan = self.config.parent / 'change.json'
        self.proposal = dict(month=self.settings['month'], allocated_bytes=self.settings['allocated_bytes'],
                             config_sha256=hashlib.sha256(self.before).hexdigest(),
                             recipient_sha256=hashlib.sha256(self.recipient.read_bytes()).hexdigest(),
                             full_max_bytes=8_388_608, first_copy_estimate_bytes=6_500_000,
                             rollback_estimate_bytes=3_000_000, min_free_bytes=100_000_000,
                             segments=dict(ddl_bundle=json.loads(self.state_before)['jobs']['full']['bundle'],
                                           ddl_sha256=hashlib.sha256(b'fixture').hexdigest(),
                                           max_snapshot_bytes=320_000_000))
        self.revise()
        self.disk = self.enterContext(patch('segment_preflight.shutil.disk_usage',
                                           return_value=types.SimpleNamespace(free=5_000_000_000)))
        self.enterContext(patch('archive.version'))
        self.enterContext(patch('archive.executable', return_value='age'))
        self.enterContext(patch('segment_preflight.shutil.which', return_value='age'))
        self.enterContext(patch.dict('sys.modules', {
            'cryptography.hazmat.primitives.ciphers.aead': types.SimpleNamespace(AESGCM=None),
            'sync_lab': types.SimpleNamespace(psycopg=True)}))
        self.probe = self.enterContext(patch('daily_segments.encrypt'))
        self.segment = self.enterContext(patch('daily_segments.publish', side_effect=self.segmented))

    def set_state(self, **changes):
        schedule.save(self.state, dict(json.loads(self.state.read_bytes()), **changes))

    def revise(self, **changes):
        schedule.save(self.plan, dict(self.proposal, **changes))

    def change(self, action='check'):
        return segment_preflight.change(action, self.config, self.plan)

    def segmented(self, store, recipient, cfg, limit, previous):
        self.assertEqual(cfg, self.proposal['segments'])
        self.assertEqual(limit, 8_388_608)
        self.assertIsNone(previous)
        name = 'segments-20261226T060500Z-' + 'b'*24
        path = store / name
        path.mkdir(mode=0o700)
        blob = b'mock-snapshot'
        pin = hashlib.sha256(blob).hexdigest()
        (path / 'segments.zip').write_bytes(blob)
        (path / archive.CHECKSUM).write_bytes((pin + '  segments.zip\n').encode('ascii'))
        return path, pin, dict(plannedCopyBytes=700, copyBytes=500, allCopyBytes=500, storedBytes=len(blob))

    def test_offline_check_counts_only_unattempted_utc_slots_and_changes_nothing(self):
        files = set(self.config.parent.rglob('*'))
        result = self.change()
        self.assertFalse(result['changed'])
        self.assertEqual(result['remainingSlots'], dict(full=6, ledger=80))
        self.assertEqual(result['plannedReservationBytes'], 268_435_456)
        self.assertEqual(result['rollbackReservationBytes'], 369_098_752)
        self.assertEqual(result['marginBytes'], 16_777_216)
        midnight = int(dt.datetime(2026, 12, 26, tzinfo=dt.UTC).timestamp())
        self.assertEqual(result['nextEligibleEpoch'], dict(full=midnight, ledger=midnight-16*3600))
        self.assertNotIn('sha256', str(result))
        self.assertNotIn(str(self.config.parent), str(result))
        self.assertEqual(files, set(self.config.parent.rglob('*')))
        self.assertEqual(self.state_before, self.state.read_bytes())
        self.assertEqual(self.before, self.config.read_bytes())
        archive.source_env.assert_not_called()
        self.segment.assert_not_called()
        self.assertEqual(self.create.call_count, 2)

    def test_transition_and_rollback_are_atomic_preserve_state_and_never_repeat_a_slot(self):
        self.assertTrue(self.change('activate')['changed'])
        with self.assertRaises(archive.Refused):
            self.change('activate')
        self.assertEqual(self.state.read_bytes(), self.state_before)
        self.assertEqual(self.tick()['remainingReservedBudgetBytes'], 385_875_968)
        self.segment.assert_not_called()
        self.assertEqual(self.create.call_count, 2)
        self.now.return_value += 86400
        self.assertEqual(self.tick()['status'], 'ok')
        committed = self.state.read_bytes()
        self.assertTrue(self.change('check-rollback')['lastFullIsSegmented'])
        self.assertTrue(self.change('rollback')['changed'])
        self.assertEqual(self.state.read_bytes(), committed)
        self.assertEqual(self.config.read_bytes(), self.before)
        self.assertEqual(self.tick()['remainingReservedBudgetBytes'], 367_001_600)
        self.segment.assert_called_once()
        self.assertEqual(self.create.call_count, 3)
        self.now.return_value += 86400
        self.assertEqual(self.tick()['status'], 'ok')
        self.assertEqual(self.create.call_count, 5)
        full = json.loads(self.state.read_bytes())['jobs']['full']
        self.assertTrue(full['bundle'].startswith('backup-'))
        self.assertNotIn('segment_sha256', full)
        self.assertEqual(len(list(self.root.glob('segments-*.sha256'))), 1)

    def test_failed_first_attempt_rolls_back_without_refund_or_automatic_full_retry(self):
        self.change('activate')
        self.segment.side_effect = OSError('fixture')
        self.now.return_value += 86400
        self.assertEqual(self.tick()['status'], 'failed')
        self.change('rollback')
        self.assertEqual(self.tick()['remainingReservedBudgetBytes'], 367_001_600)
        self.assertEqual(self.create.call_count, 3)
        self.now.return_value += 86400
        self.assertEqual(self.tick()['status'], 'ok')

    def test_rejects_bad_seed_recipient_plan_source_and_insufficient_headroom(self):
        for change, message in [
                (dict(segments=dict(self.proposal['segments'], ddl_sha256='0'*64)), 'segment-seed'),
                (dict(recipient_sha256='0'*64), 'recipient-changed'),
                (dict(config_sha256='0'*64), 'baseline'),
                (dict(allocated_bytes=528_482_305), 'allocation'),
                (dict(first_copy_estimate_bytes=8_388_609), 'first-copy-size'),
                (dict(rollback_estimate_bytes=16_777_217), 'rollback-size'),
                (dict(min_free_bytes=4_000_000_000), 'disk-space'),
                (dict(min_free_bytes=True), 'limit'),
                (dict(ledger_minutes=5), 'plan')]:
            with self.subTest(message=message):
                self.revise(**change)
                with self.assertRaisesRegex(archive.Refused, message):
                    self.change('activate')
        self.assertEqual(self.state_before, self.state.read_bytes())
        self.assertEqual(self.before, self.config.read_bytes())

    def test_month_budget_includes_rollback_and_cannot_carry_across_months(self):
        self.set_state(reserved=159_383_552)
        self.assertEqual(self.change()['marginBytes'], 0)
        self.set_state(reserved=159_383_553)
        with self.assertRaisesRegex(archive.Refused, 'month-budget'):
            self.change('activate')
        self.set_state(month='2026-11')
        with self.assertRaisesRegex(archive.Refused, 'review-month'):
            self.change()
        self.set_state(month='2026-12', reserved=142_606_336)
        self.now.return_value += 6 * 86400
        self.tick()
        with self.assertRaisesRegex(archive.Refused, 'no-full-slot'):
            self.change()
        self.now.return_value += 86400
        with self.assertRaisesRegex(archive.Refused, 'review-month'):
            self.change('activate')

    def test_rollback_keeps_reviewed_new_month_and_rejects_unrelated_setting_changes(self):
        self.change('activate')
        self.now.return_value += 7 * 86400
        active = dict(json.loads(self.config.read_bytes()), month='2027-01', allocated_bytes=2_000_000_000)
        schedule.save(self.config, active)
        self.tick()
        self.revise(month='2027-01', allocated_bytes=2_000_000_000)
        schedule.save(self.config, dict(active, ledger_minutes=5))
        with self.assertRaisesRegex(archive.Refused, 'config-changed'):
            self.change('rollback')
        schedule.save(self.config, active)
        self.change('rollback')
        self.assertEqual(json.loads(self.config.read_bytes()), dict(self.settings, month='2027-01',
                                                                    allocated_bytes=2_000_000_000))
        self.assertEqual(json.loads(self.state.read_bytes())['reserved'], 18_874_368)

    def test_lock_time_drift_and_failed_swap_retain_old_config(self):
        for store in (self.full, self.root, Path(self.settings['ledger_store'])):
            with archive.publishing(store):
                for action in ('check', 'activate'):
                    with self.assertRaisesRegex(archive.Refused, 'busy'):
                        self.change(action)
        now = self.now.return_value
        self.probe.side_effect = lambda *args: setattr(self.now, 'return_value', now + 7200)
        with self.assertRaisesRegex(archive.Refused, 'time-changed'):
            self.change('activate')
        self.probe.side_effect = None
        self.now.return_value = now
        with patch('segment_preflight.os.replace', side_effect=OSError('fixture')):
            with self.assertRaises(OSError):
                self.change('activate')
        self.assertEqual(self.state_before, self.state.read_bytes())
        self.assertEqual(self.before, self.config.read_bytes())
        self.change('activate')
        self.assertEqual(len(list(self.config.parent.glob('*.before-segments-*'))), 1)

    def test_stale_missing_unknown_or_damaged_receipts_block_activation(self):
        self.now.return_value += 7201
        with self.assertRaisesRegex(archive.Refused, 'stale'):
            self.change()
        self.now.return_value -= 7201
        jobs = json.loads(self.state_before)['jobs']
        jobs['ledger']['result'] = 'unknown'
        self.set_state(jobs=jobs)
        with self.assertRaises(archive.Refused):
            self.change('activate')
        self.set_state(jobs=json.loads(self.state_before)['jobs'])
        self.change('activate')
        self.now.return_value += 86400
        self.tick()
        pin, = self.root.glob('segments-*.sha256')
        pin.write_bytes(b'0'*64+b'\n')
        with self.assertRaisesRegex(archive.Refused, 'segment-pin'):
            self.change('rollback')

    def test_old_tick_must_not_run_after_config_switch(self):
        read = schedule.load_config

        def race(path):
            data = read(path)
            self.configure(full_max_bytes=123)
            return data

        with patch('schedule.load_config', side_effect=race):
            with self.assertRaisesRegex(archive.Refused, 'config-changed'):
                self.tick()
        self.assertEqual(self.state.read_bytes(), self.state_before)
        self.assertEqual(self.create.call_count, 2)


if __name__ == '__main__':
    unittest.main()
