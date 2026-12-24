"""Verify a cloud receipt with independent secrets, then feed restore_cipher.restore.
Never execute SQL/DDL from the remote parts. Require trusted, separately held schema material.
"""
import hashlib
import hmac
import json
import zlib

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

import cipher_sync
from archive import require


# V48 cloud format 2 carries SELECT r.* in physical column order. PostgreSQL
# COPY FROM without a column list accepts identity columns but recomputes
# stored generated columns. These positions exclude dropped attributes.
GENERATED = {'chat_attachments': (8, 8), 'reminder_jobs': (15, 9)}


def copy_input(name, data):
    """Drop only the pinned generated field after verifying the signed raw block."""
    if not data or name not in GENERATED:
        return data
    width, position = GENERATED[name]
    require(data.endswith(b'\n'), 'copy-record')
    output = bytearray()
    # Literal record/column separators in text fields have already been escaped.
    for line in data[:-1].split(b'\n'):
        fields = line.split(b'\t', width)
        require(len(fields) == width, 'copy-width')
        del fields[position - 1]
        output.extend(b'\t'.join(fields))
        output.append(10)
    return bytes(output)


def unpack(key, name, data):
    require(28 <= len(data) <= 16777216, 'size')
    zipped = key.decrypt(data[:12], data[12:], b'oneul/cloud/v1/' + name.encode())
    stream = zlib.decompressobj()
    msg = stream.decompress(zipped, cipher_sync.MAX_CLEAR + 1)
    require(len(msg) <= cipher_sync.MAX_CLEAR and stream.eof and not stream.unused_data, 'compression')
    return msg


def read_cloud(db, keys, expected_ms=None):
    """One read-only snapshot. Caller pins the project and checks freshness/rollback independently."""
    with cipher_sync.transaction(db, read=True):
        ms, root, pin = db.execute("""SELECT (extract(epoch FROM snapshot)*1000)::bigint,root,pin
            FROM sr_cloud.state WHERE id=1 AND runs>0""").fetchone()
        require(expected_ms is None or ms >= expected_ms, 'stale')
        jobs = [f'ai_jobs_{n:02d}' for n in range(64)]
        names = [t for t in cipher_sync.TABLES if t != 'ai_jobs'] + jobs + ['_head']
        sizes = dict(db.execute("SELECT name,octet_length(payload) FROM sr_cloud.parts"))
        require(sorted(names) == sorted(sizes) and sum(sizes.values()) <= 33554432, 'inventory')
        parts = dict(db.execute("SELECT name,payload FROM sr_cloud.parts", binary=True))
    hashes = {n: hashlib.sha256(parts[n]).hexdigest() for n in sorted(names)}
    aggregate = hashlib.sha256(','.join(f'{n}:{h}' for n,h in hashes.items()).encode()).hexdigest()
    message = f'oneul-cloud-state|{root}|{aggregate}|{ms}'.encode()
    bound = hmac.new(keys['pin'].encode(), bytes.fromhex(keys['encryption']), 'sha256').hexdigest()
    expected = hmac.new(bound.encode(), message, 'sha256').hexdigest()
    require(hmac.compare_digest(expected, pin), 'integrity')
    key = AESGCM(bytes.fromhex(keys['encryption']))
    meta = json.loads(unpack(key, '_head', parts.pop('_head')))
    del hashes['_head']
    require(meta['v']==2 and meta['root']==root and meta['parts']==hashes
            and sorted(meta['sizes'])==sorted(hashes) and sorted(meta['jobs'])==jobs
            and sorted(meta['data'])==cipher_sync.TABLES
            and sorted(meta['seq'])==cipher_sync.SEQUENCES, 'metadata')
    tables = {}
    total = 0
    for name,blob in parts.items():
        data = unpack(key, name, blob)
        total += len(data)
        require(len(data)==meta['sizes'][name] and total<=cipher_sync.MAX_CLEAR, 'size')
        tables[name]=copy_input(name, data)
    tables['ai_jobs'] = b''.join(tables.pop(name) for name in jobs)
    require(sorted(tables)==cipher_sync.TABLES, 'tables')
    for val in meta['seq'].values():
        require(isinstance(val[0],str) and isinstance(val[1],bool), 'sequence')
        val[0]=int(val[0])
    meta['at']=ms/1000
    return meta,tables
