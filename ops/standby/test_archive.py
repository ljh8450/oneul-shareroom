"""Local stream and failure tests. No database, network or installed age required."""
import contextlib
import io
import os
import shutil
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
from types import SimpleNamespace

import archive

# Stand-ins exercise actual pipe lifetime, including an early TOC reader and late failures.
TOOLS = r"""
import sys
tool, failure, *options = sys.argv[1:]
src, dst = sys.stdin.buffer, sys.stdout.buffer
if tool == 'pg_dump':
    dst.write((b'LEDGR' if '--data-only' in options else b'PGDMP') + b'test-row' * 40000)
elif tool == 'age':
    text = src.read()
    if '-d' in options:
        assert text.startswith(b'fixture')
        dst.write(text[7:])
        tool = 'decrypt'
    else:
        dst.write(b'fixture' + text)
elif tool == 'pg_restore':
    magic = src.read(5)
    assert magic in (b'PGDMP',b'LEDGR')
    if '--list' in options:
        dst.write(b'; Selected TOC Entries:\n;\n')
        if magic == b'LEDGR':
            dst.write(b'12; 0 1001 TABLE DATA shareroom_pilot account_deletion_ledger synthetic\n')
            dst.write(b'13; 0 1002 TABLE DATA shareroom_pilot data_export_revocations synthetic\n')
        else:
            dst.write(b'42; 1259 1000 TABLE ' + (b'public' if failure=='wrong-schema' else b'shareroom_pilot') + b' records synthetic\n')
    else:
        assert src.read().endswith(b'test-row')
        tool = 'payload'
else:
    sys.exit(4)
sys.stderr.write('private-synthetic-error')
if tool == failure:
    sys.exit(5)
"""


class ArchiveTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.base = Path(tmp.name).resolve()
        self.store = self.base / 'vault'
        self.store.mkdir(mode=0o700)
        self.public = self.file('recipient', 'age1' + 'a'*58)
        self.identity = self.file('identity', '# fixture\nAGE-SECRET-KEY-1' + 'A'*58)
        self.commands = []
        self.fail = ''
        popen = subprocess.Popen

        def substitute(args, **kwargs):
            self.commands.append((args, kwargs['env']))
            return popen([sys.executable, '-I', '-B', '-c', TOOLS, args[0], self.fail, *args[1:]], **kwargs)

        self.enterContext(patch.dict(os.environ, {
            'PGSERVICE': 'fixture', 'PGSERVICEFILE': str(self.file('service', 'fixture')),
            'PGPASSFILE': str(self.file('pass', 'fixture')), 'PGPASSWORD': 'must-not-pass',
            'PGHOST': 'ignored.invalid', 'PGOPTIONS': 'must-not-pass'}))
        self.check_version = archive.version
        self.enterContext(patch('archive.windows_private'))
        self.enterContext(patch('archive.executable', side_effect=lambda name: name))
        self.enterContext(patch('archive.version'))
        self.enterContext(patch('archive.sp.Popen', substitute))

    def file(self, name, text):
        p = self.base / name
        p.write_text(text, encoding='ascii')
        if os.name == 'posix':
            p.chmod(0o600)
        return p

    def make(self):
        size = archive.create(self.store, self.public, 500000)
        folder, = self.store.glob('backup-*')
        self.assertEqual(size, (folder / archive.CIPHER).stat().st_size)
        return folder

    def test_stream_scope_and_no_db_target(self):
        folder = self.make()
        self.assertEqual(sorted(p.name for p in folder.iterdir()), ['SHA256SUMS','archive.age'])
        with patch.dict(os.environ, {'PGSERVICE': ''}):
            self.assertEqual(archive.verify(folder, self.identity), 320012)
        dump, env = self.commands[0]
        self.assertIn('--schema=shareroom_pilot', dump)
        self.assertIn('--no-unlogged-table-data', dump)
        self.assertIn('-B', dump)
        self.assertEqual({k for k in env if k.startswith('PG')}, {'PGSERVICE','PGSERVICEFILE','PGPASSFILE','PGCONNECT_TIMEOUT'})
        for args, env in self.commands[1:]:
            self.assertFalse(any(k.startswith('PG') for k in env))
            if args[0] == 'pg_restore':
                self.assertFalse(any(arg.startswith(('-d', '--dbname')) for arg in args))
        self.assertEqual(sum(a[0]=='pg_restore' for a,_ in self.commands), 2)

    def test_failed_commands_and_overflow_publish_nothing(self):
        for failure, cap in [('pg_dump', 500000), ('age', 500000), ('', 50)]:
            self.fail = failure
            with self.assertRaises(archive.Refused):
                archive.create(self.store, self.public, cap)
            self.assertEqual(list(self.store.iterdir()), [])

    def test_ledger_pair_and_full_cannot_be_interchanged(self):
        size = archive.create(self.store,self.public,500000,True)
        ledger, = self.store.glob('ledgers-*')
        self.assertEqual(archive.verify(ledger,self.identity,True),size)
        cmd = self.commands[0][0]
        for flag in ('--strict-names','--data-only','--no-unlogged-table-data','-B'):
            self.assertIn(flag,cmd)
        self.assertFalse(any(arg.startswith('--schema') for arg in cmd))
        self.assertEqual([cmd[n+1] for n,v in enumerate(cmd) if v == '-t'],
                         ['shareroom_pilot.account_deletion_ledger','shareroom_pilot.data_export_revocations'])
        full = self.make()
        for folder, mode, name in ((ledger,False,'backup-wrong'),(full,True,'ledgers-wrong')):
            with self.assertRaisesRegex(archive.Refused,'bundle'):
                archive.verify(folder,self.identity,mode)
            forged = shutil.copytree(folder,self.store/name)
            with self.assertRaisesRegex(archive.Refused,'list'):
                archive.verify(forged,self.identity,mode)

    def test_reject_partial_duplicate_or_mixed_ledger(self):
        first = b'12; 0 101 TABLE DATA shareroom_pilot account_deletion_ledger user\n'
        second = b'13; 0 102 TABLE DATA shareroom_pilot data_export_revocations user\n'
        for toc in (first,first+first,first+second+first,first+second+b'14; 0 103 TABLE DATA public accounts user\n',
                    first+second+b'14; 0 103 TABLE shareroom_pilot accounts user\n',
                    first+second.replace(b'shareroom_pilot',b'public')):
            with self.assertRaises(archive.Refused):
                archive.check_list(io.BytesIO(toc),True)

    def test_wrong_client_version_or_missing_option(self):
        for version, help_text in ((b'16.9',b'--no-unlogged-table-data'),(b'17.12',b'--other')):
            with patch('archive.sp.run', side_effect=[
                    subprocess.CompletedProcess([],0,b'pg_dump (PostgreSQL) '+version+b'\n'),
                    subprocess.CompletedProcess([],0,help_text)]):
                with self.assertRaises(archive.Refused):
                    self.check_version('pg_dump')

    def test_late_authentication_and_corrupt_payload_fail_closed(self):
        folder = self.make()
        for stage in ('decrypt', 'pg_restore', 'payload', 'wrong-schema'):
            self.fail = stage
            with self.assertRaises(archive.Refused):
                archive.verify(folder,self.identity)

    def test_checksum_checked_before_decryption(self):
        folder = self.make()
        self.commands.clear()
        with (folder / archive.CIPHER).open('ab') as out:
            out.write(b'x')
        with self.assertRaisesRegex(archive.Refused,'checksum'):
            archive.verify(folder,self.identity)
        self.assertEqual(self.commands, [])

    def test_old_bundle_untouched_and_lock_not_stolen(self):
        first = self.make()
        old = (first / archive.CHECKSUM).read_bytes()
        with archive.publishing(self.store):
            with self.assertRaisesRegex(archive.Refused,'busy'):
                archive.create(self.store,self.public,500000)
        archive.create(self.store,self.public,500000)
        self.assertEqual(len(list(self.store.glob('backup-*'))),2)
        self.assertEqual((first / archive.CHECKSUM).read_bytes(),old)

    def test_native_hybrid_shape(self):
        public = self.file('hybrid-public', 'age1pq1' + 'a'*1952)
        key = self.file('hybrid-private', '# fixture\nAGE-SECRET-KEY-PQ-1' + 'A'*58)
        self.assertEqual(archive.keyfile(public, self.store), public)
        self.assertEqual(archive.keyfile(key, self.store, True), key)
        with self.assertRaises(archive.Refused):
            archive.keyfile(self.file('cut', 'age1pq1' + 'a'*1951), self.store)

    def test_path_and_recipient_safety(self):
        for path in [Path('relative'),archive.ROOT]:
            with self.assertRaises(archive.Refused):
                archive.external(path)
        self.public.write_text('age-plugin-fixture',encoding='ascii')
        with self.assertRaises(archive.Refused):
            self.make()
        self.assertEqual(self.commands, [])

    def test_public_error_suppresses_tool_diagnostics(self):
        self.fail = 'pg_dump'
        err = io.StringIO()
        args = ['archive.py','create','--store',str(self.store),'--recipient-file',str(self.public),'--max-bytes','500000']
        with patch.object(sys, 'argv', args), patch.object(sys, 'platform','linux'), patch('archive.signal.signal'), contextlib.redirect_stderr(err):
            self.assertEqual(archive.main(),1)
        self.assertNotIn('private-synthetic-error',err.getvalue())
        self.assertNotIn(str(self.base),err.getvalue())

    def test_malformed_arguments_are_not_echoed(self):
        err = io.StringIO()
        args = ['archive.py','verify','--identity','irrelevant','--bundle','irrelevant','--private-synthetic']
        with patch.object(sys,'argv',args), contextlib.redirect_stderr(err), self.assertRaises(SystemExit):
            archive.main()
        self.assertNotIn('private-synthetic',err.getvalue())


@unittest.skipUnless(os.name == 'nt', 'Windows safeguards')
class WindowsTest(unittest.TestCase):
    def test_acl_failure_and_environment_allowlist(self):
        with patch.dict(os.environ, {'PGPASSWORD': 'never', 'PRIVATE_TOKEN': 'secret'}), \
                patch('archive.sp.run', return_value=subprocess.CompletedProcess([], 4)) as proc:
            with self.assertRaisesRegex(archive.Refused, 'windows-acl'):
                archive.windows_private(Path(r'C:\fixture\private'))
            env = proc.call_args.kwargs['env']
            self.assertEqual(set(env), {'SystemRoot','WINDIR','COMSPEC','PATH','LC_ALL','ARCHIVE_PATHS'})
            self.assertIn('-NoProfile', proc.call_args.args[0])
            self.assertIn('GetAccessRules($true,$true', proc.call_args.args[0][-1])

    def test_unsafe_paths_are_rejected_before_resolution(self):
        for path in (r'\\server\share\name', r'C:\tmp\file:stream', r'C:\tmp\..\file', r'\\?\C:\tmp'):
            with self.assertRaisesRegex(archive.Refused, 'local-path'):
                archive.windows_path(Path(path))
        meta = SimpleNamespace(st_file_attributes=0x400)
        with patch.object(Path, 'lstat', return_value=meta), self.assertRaisesRegex(archive.Refused, 'reparse'):
            archive.windows_path(Path(r'C:\tmp\fixture'))
        meta = SimpleNamespace(st_file_attributes=0, st_mode=0o100600, st_nlink=2)
        with patch.object(Path, 'lstat', return_value=meta), self.assertRaisesRegex(archive.Refused, 'hardlink'):
            archive.windows_path(Path(r'C:\fixture'))


if __name__ == '__main__':
    unittest.main()
