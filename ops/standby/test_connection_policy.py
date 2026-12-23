"""Synthetic service files only. No database or network access."""
import io
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

import connection_policy
import subscribe


REF_A = 'a' * 20
REF_B = 'b' * 20
A = f'db.{REF_A}.supabase.co'
B = f'db.{REF_B}.supabase.co'
POOL = 'aws-0-ap-northeast-2.pooler.supabase.com'


class ConnectionPolicyTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.base = Path(tmp.name).resolve()
        self.service = self.base / 'service.conf'
        self.fields = dict(host=A, port='5432', dbname='postgres', user='sr_archive',
                           sslmode='verify-full', sslrootcert='system')

    def profile(self, **changes):
        fields = dict(self.fields, **changes)
        return '[lab]\n' + ''.join(f'{k}={v}\n' for k, v in fields.items() if v is not None)

    def validate(self, content, *, source=None, name='lab'):
        self.service.write_bytes(content.encode('utf8'))
        if os.name == 'posix':
            self.service.chmod(0o600)
        connection_policy.validate(self.service, name, subscriber_source=source)

    def reject(self, content, **kwargs):
        with self.assertRaisesRegex(ValueError, '^connection-policy$'):
            self.validate(content, **kwargs)

    def test_direct_and_session_connections(self):
        self.validate(self.profile())
        self.validate(self.profile(host=POOL, user='sr_archive.' + REF_A,
                                   require_auth='scram-sha-256', gssencmode='disable',
                                   connect_timeout='5').replace('\n', '\r\n'))
        for role in ('shareroom_migration', 'postgres'):
            self.validate(self.profile(host=B, user=role), source=A)
            self.validate(self.profile(host=POOL, user=role + '.' + REF_B), source=A)

    def test_wrong_side_or_role(self):
        self.reject(self.profile(host=B, user='postgres'))
        self.reject(self.profile(host=B), source=A)
        self.reject(self.profile(user='shareroom_migration'), source=A)
        self.reject(self.profile(host=POOL, user='postgres.' + REF_A), source=A)
        self.reject(self.profile(host=B, user='postgres'), source=POOL)
        self.reject(self.profile(host=B, user='sr_stream'), source=A)
        self.reject(self.profile(host=POOL))
        self.reject(self.profile(host=POOL, user='sr_archive.' + REF_A + '.extra'))
        self.reject(self.profile(user='sr_archive.' + REF_A))

    def test_unsafe_connection_parameters(self):
        for key in self.fields:
            self.reject(self.profile(**{key: None}))
        for host in ('localhost', '127.0.0.1', A + ',' + B, A + '.invalid', POOL + '.invalid',
                     'db.short.supabase.co'):
            self.reject(self.profile(host=host))
        for value in ('disable', 'allow', 'prefer', 'require', 'verify-ca'):
            self.reject(self.profile(sslmode=value))
        for change in (dict(port='6543'), dict(dbname='other'), dict(connect_timeout='0'),
                       dict(connect_timeout='11'), dict(gssencmode='prefer'),
                       dict(require_auth='password'), dict(sslmode='verify-full ')):
            self.reject(self.profile(**change))

    def test_only_one_unambiguous_ascii_profile(self):
        content = self.profile()
        self.reject(content, name='other')
        self.reject(content, name='lab\n[other]')
        for key in ('password', 'passfile', 'hostaddr', 'service', 'options', 'sslkey', 'unknown'):
            self.reject(content + key + '=private-field\n')
        for extra in ('[lab]\n', '[other]\n', 'host=' + A, 'PORT=5432', 'port=5432',
                      ' sslmode=verify-full', '한글', '\x00', '\t', '\n' * 8193):
            self.reject(content + extra)
        self.reject(content.replace('\n', '\r'))
        self.reject('\ufeff' + content)

    def test_ca_local_file_validation(self):
        ca = self.base / 'sample ca.crt'
        self.reject(self.profile(sslrootcert='relative.crt'))
        self.reject(self.profile(sslrootcert='//invalid/share/ca.crt'))
        self.reject(self.profile(sslrootcert=str(self.base)))
        self.reject(self.profile(sslrootcert=str(ca)))
        ca.touch()
        self.reject(self.profile(sslrootcert=str(ca)))
        ca.write_bytes(b'synthetic-only')
        self.validate(self.profile(sslrootcert=str(ca)))
        self.reject(self.profile(sslrootcert=str(self.base / '..' / self.base.name / ca.name)))
        (self.base / '.git').mkdir()
        self.reject(self.profile(sslrootcert=str(ca)))

    def test_launch_rejects_before_psql_and_hides_inputs(self):
        self.validate(self.profile())
        dummy = self.base / 'fixture'
        dummy.touch(mode=0o600)
        self.enterContext(patch.dict(os.environ, {'PGSERVICEFILE': str(self.service), 'PGPASSFILE': str(dummy)}))
        self.enterContext(patch('archive.windows_private'))
        self.enterContext(patch.object(sys, 'argv', ['subscribe.py']))
        self.enterContext(patch('sys.stdin.isatty', return_value=True))
        err = self.enterContext(patch('sys.stderr', new_callable=io.StringIO))
        self.enterContext(patch.object(err, 'isatty', return_value=True))
        self.enterContext(patch('builtins.input', side_effect=[A, 'lab', 'subscribe']))
        self.enterContext(patch('getpass.getpass', return_value='x' * 40))
        run = self.enterContext(patch('subscribe.subprocess.run'))
        self.assertEqual(subscribe.main(), 1)
        run.assert_not_called()
        for value in (A, 'x' * 40, str(self.service)):
            self.assertNotIn(value, err.getvalue())
        self.validate(self.profile(host=B, user='shareroom_migration'), source=A)
        env = subscribe.make_env(A, 'x' * 40, 'lab')
        self.assertEqual(env['PGSSLMODE'], 'verify-full')
        self.assertEqual(env['PGGSSENCMODE'], 'disable')
        run.assert_not_called()

    def test_launch_rejects_shared_passfile_before_parsing(self):
        self.service.touch(mode=0o600)
        self.enterContext(patch.dict(os.environ, {'PGSERVICEFILE': str(self.service),
                                                  'PGPASSFILE': str(self.service)}))
        self.enterContext(patch('archive.windows_private'))
        parse = self.enterContext(patch('connection_policy.validate'))
        with self.assertRaisesRegex(subscribe.archive.Refused, '^connection-files$'):
            subscribe.make_env(A, 'x' * 40, 'lab')
        parse.assert_not_called()


if __name__ == '__main__':
    unittest.main()
