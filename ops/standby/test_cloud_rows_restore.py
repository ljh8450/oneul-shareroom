"""Synthetic V2 and V3 receipts, deliberately malformed even when re-signed."""
from contextlib import nullcontext
import hashlib
import hmac
import json
import secrets
from types import SimpleNamespace
import zlib

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from archive import Refused
import cipher_sync
import cloud_restore


def _check(condition):
    if not condition:
        raise AssertionError('cloud-rows-restore')


def _hash(data):
    return hashlib.sha256(data).hexdigest()


def _digest(ids):
    return _hash(b''.join(sorted(bytes.fromhex(h) for h in ids)))


class _Receipt:
    """A loopback-free reader stub that never opens a connection."""
    autocommit = True
    info = SimpleNamespace(transaction_status=0, server_version=170000, encoding='utf-8')

    def __init__(self, parts, root, pin):
        self.parts = parts
        self.state = (1000, root, pin)

    def transaction(self):
        return nullcontext()

    def execute(self, query, params=None, **kwargs):
        if query.startswith('SET'):
            return None
        if 'FROM sr_cloud.state' in query:
            return SimpleNamespace(fetchone=lambda: self.state)
        if 'octet_length' in query:
            return [(k, len(v)) for k, v in self.parts.items()]
        _check('SELECT name,payload' in query and kwargs.get('binary'))
        return [(k,self.parts[k]) for k in params[0]]


def exercise():
    keys = dict(pin=secrets.token_hex(32), encryption=secrets.token_hex(32))
    key = AESGCM(bytes.fromhex(keys['encryption']))
    name = 'chat_attachments'
    row = b'1\t2\t3\t4\t5\t6\tdata\\n\\t\t7\n'

    def seal(aad, data):
        iv = secrets.token_bytes(12)
        return iv + key.encrypt(iv, zlib.compress(data), b'oneul/cloud/v1/' + aad.encode())

    def bucket(i, ids, raw=row, *, edit=None, row_name=name, index_name=name):
        blobs = [seal(f'{row_name}:row:{h}', raw) for h in ids]
        index = [[h, len(raw), len(blob)] for h, blob in zip(ids, blobs)]
        if edit:
            edit(index)
        manifest = seal(f'{index_name}:index:{i}', json.dumps(index).encode())
        blob = manifest + b''.join(blobs)
        return [_digest(ids), len(raw)*len(ids), len(manifest), len(blob)], blob

    def fp(i):
        return f'{i:02x}' + '0'*62

    def assemble(groups):
        table = [None]*32
        payload = bytearray()
        ids = []
        for i, count in groups:
            group = [fp(i)]*count
            table[i], data = bucket(i, group)
            payload.extend(data)
            ids.extend(group)
        return bytes(payload), table, len(row)*len(ids), _digest(ids)

    jobs = [f'ai_jobs_{i:02d}' for i in range(64)]
    ordinary = [t for t in cipher_sync.TABLES if t != 'ai_jobs'] + jobs
    empty = {t: seal(t, b'') for t in ordinary}

    def roundtrip(version, rows, payload, size, fingerprint):
        parts = {**empty, name: payload}
        root = _hash(b'lab')
        meta = dict(v=version, root=root, parts={t:_hash(v) for t,v in parts.items()},
                    sizes={t:size if t==name else 0 for t in parts},
                    data={t:fingerprint if t==name else _hash(b'') for t in cipher_sync.TABLES},
                    jobs=dict.fromkeys(jobs), seq={s:['1', False] for s in cipher_sync.SEQUENCES})
        if rows is not None:
            meta['rows'] = rows
        parts['_head'] = seal('_head', json.dumps(meta).encode())
        joined = ','.join(f'{k}:{_hash(parts[k])}' for k in sorted(parts)).encode()
        message = f'oneul-cloud-state|{root}|{_hash(joined)}|1000'.encode()
        bound = hmac.new(keys['pin'].encode(), bytes.fromhex(keys['encryption']), 'sha256').hexdigest()
        pin = hmac.new(bound.encode(), message, 'sha256').hexdigest()
        return cloud_restore.read_cloud(_Receipt(parts, root, pin), keys, 1000)[1][name]

    denied = 0

    def refuse(fn, *args):
        nonlocal denied
        try:
            fn(*args)
        except (Refused, InvalidTag):
            denied += 1
            return
        raise AssertionError('invalid-receipt-accepted')

    restored = b'1\t2\t3\t4\t5\t6\tdata\\n\\t\n'
    _check(roundtrip(2, None, seal(name, row), len(row), _digest([fp(0)])) == restored)
    payload, table, size, digest = assemble([(0, 2), (31, 1)])
    _check(roundtrip(3, {name:table}, payload, size, digest) == restored*3)
    blank = [None]*32
    _check(roundtrip(3, {name:blank}, empty[name], 0, _hash(b'')) == b'')
    for version, rows in [(2, {name:table}), (3, None), (3, {}), (3, {'ai_jobs':table}),
                          (3, {'ai_jobs_00':table}), (3, {'unknown':table}), (4, {name:table})]:
        refuse(roundtrip, version, rows, payload, size, digest)
    refuse(roundtrip, 3, {name:blank}, seal(name, b'x'), 0, _hash(b''))
    refuse(roundtrip, 3, {name:table}, payload+b'x', size, digest)
    refuse(roundtrip, 3, {name:table}, payload[:-1], size, digest)
    refuse(roundtrip, 3, {name:table}, payload, size+1, digest)
    refuse(roundtrip, 3, {name:table}, payload, size, _hash(b''))
    refuse(roundtrip, 3, {name:table[1:]}, payload, size, digest)

    def decode(blob, plan, clear, fingerprint):
        return cloud_restore._row_table(key, name, blob, plan, clear, fingerprint)

    for column, bad in [(0, 'f'*64), (0, 'A'*64), (1, True), (1, 0), (2, 27), (3, len(payload)+1)]:
        changed = list(table[0])
        changed[column] = bad
        refuse(decode, payload, [changed]+table[1:], size, digest)
    for ids, raw, opts in [
        ([fp(1)], row, {}), ([fp(32), fp(0)], row, {}), ([fp(0)], b'x', {}),
        ([fp(0)], b'x\ny\n', {}), ([fp(0)], row, {'row_name':'other'}),
        ([fp(0)], row, {'index_name':'other'}),
        ([fp(0)], row, {'edit':lambda ix: ix[0].__setitem__(1, len(row)-1)}),
        ([fp(0)], row, {'edit':lambda ix: ix[0].__setitem__(2, 28)}),
        ([fp(0)], row, {'edit':lambda ix: ix.clear()}),
    ]:
        desc, blob = bucket(0, ids, raw, **opts)
        refuse(decode, blob, [desc]+blank[1:], desc[1], desc[0])
    full = [(i, 1024) for i in range(4)]
    _check(decode(*assemble(full)) == row*4096)
    refuse(decode, *assemble(full + [(4, 1)]))
    refuse(decode, *assemble([(0, 1025)]))
    legacy_denied = denied
    slot = 'v4_write_requests_0'
    msg = seal(slot+':minute:10:1439:'+fp(0), row)
    entry = [1439,fp(0),len(row),len(msg)]

    def minute(entries, tail=msg, day='10'):
        directory = seal(slot+':dir:10', json.dumps(entries).encode())
        return cloud_restore._day(key,slot,day,directory+tail,len(directory),len(row))

    _check(minute([entry]) == row)
    for i,x in [(0,-1),(0,1440),(0,False),(1,fp(1)),(1,'A'*64),(2,False),
                (2,len(row)-1),(3,27),(3,len(msg)+1)]:
        altered=entry.copy()
        altered[i]=x
        refuse(minute,[altered])
    refuse(minute,[])
    refuse(minute,[entry,entry])
    refuse(minute,[entry],msg+b'x')
    refuse(minute,[entry],msg,'11')
    return dict(v2=True, v3=True, v4MinuteRejections=denied-legacy_denied,
                duplicateRows=2, empty=True, generated=True,
                tableLimit=4096, bucketLimit=1024, rejected=denied)


if __name__ == '__main__':
    print(json.dumps(exercise()))
