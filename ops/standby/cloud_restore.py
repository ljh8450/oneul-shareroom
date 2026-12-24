"""Verify a cloud receipt with independent secrets, then feed restore_cipher.restore.
Never execute SQL/DDL from the remote parts. Require trusted, separately held schema material.
"""
import hashlib
import hmac
import json
import re
import zlib

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

import cipher_sync
from archive import require


# Both cloud formats carry SELECT r.* in physical column order. PostgreSQL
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


def unpack(key, name, data, limit=cipher_sync.MAX_CLEAR):
    require(28 <= len(data) <= cipher_sync.MAX_PART and 0 <= limit <= cipher_sync.MAX_CLEAR, 'size')
    zipped = key.decrypt(data[:12], data[12:], b'oneul/cloud/v1/' + name.encode())
    stream = zlib.decompressobj()
    msg = stream.decompress(zipped, limit + 1)
    require(len(msg) <= limit and stream.eof and not stream.unused_data, 'compression')
    return msg


def _positive(value):
    return type(value) is int and value > 0


def _digest(value):
    return isinstance(value, str) and re.fullmatch('[0-9a-f]{64}', value) is not None


def _row_tables(meta):
    version = meta['v']
    require(type(version) is int and version in (2, 3), 'version')
    if version == 2:
        require('rows' not in meta, 'version')
        return {}
    rows = meta.get('rows')
    require(isinstance(rows, dict) and rows and set(rows) <= set(cipher_sync.TABLES) - {'ai_jobs'},
            'row-tables')
    return rows


def _row_table(key, name, payload, buckets, size, fingerprint):
    """Reassemble authenticated V3 COPY rows without trusting offsets or SQL from B."""
    require(isinstance(buckets, list) and len(buckets) == 32, 'buckets')
    require(28 <= len(payload) <= cipher_sync.MAX_PART, 'table-size')
    output = bytearray()
    hashes = []
    offset = 0
    for i, bucket in enumerate(buckets):
        if bucket is None:
            continue
        require(isinstance(bucket, list) and len(bucket) == 4, 'bucket')
        digest, plain, index_len, length = bucket
        require(_digest(digest) and all(_positive(n) for n in (plain, index_len, length))
                and plain <= size - len(output) and 28 <= index_len <= length - 28
                and length <= len(payload) - offset, 'bucket-size')
        end = offset + length
        # At most 1024 entries of a 64-hex hash and two bounded lengths.
        raw = unpack(key, f'{name}:index:{i}', payload[offset:offset+index_len], 128 * 1024)
        entries = json.loads(raw.decode('utf-8'))
        require(isinstance(entries, list) and 0 < len(entries) <= 1024
                and len(hashes) + len(entries) <= 4096, 'row-count')
        offset += index_len
        prior = ''
        bucket_hash = hashlib.sha256()
        remaining = plain
        for entry in entries:
            require(isinstance(entry, list) and len(entry) == 3, 'row-index')
            row_hash, clear, encrypted = entry
            require(_digest(row_hash) and int(row_hash[:2], 16) % 32 == i
                    and row_hash >= prior, 'row-order')
            require(_positive(clear) and clear <= remaining and _positive(encrypted)
                    and 28 <= encrypted <= end - offset, 'row-size')
            row = unpack(key, f'{name}:row:{row_hash}', payload[offset:offset+encrypted], clear)
            require(len(row) == clear and row.endswith(b'\n') and row.count(b'\n') == 1
                    and b'\r' not in row, 'row-record')
            output.extend(row)
            remaining -= clear
            offset += encrypted
            prior = row_hash
            hashes.append(bytes.fromhex(row_hash))
            bucket_hash.update(hashes[-1])
        require(not remaining and offset == end and digest == bucket_hash.hexdigest(), 'bucket-digest')
    if not hashes:
        require(unpack(key, name, payload, 0) == b'', 'empty')
    else:
        require(offset == len(payload), 'table-trailing')
    # PostgreSQL hashes the sorted binary record_send digests, including
    # duplicates. Replay additionally recomputes them from the restored DB.
    require(len(output) == size and hashlib.sha256(b''.join(sorted(hashes))).hexdigest() == fingerprint,
            'table-digest')
    return bytes(output)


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
    require(meta['root']==root and meta['parts']==hashes
            and sorted(meta['sizes'])==sorted(hashes) and sorted(meta['jobs'])==jobs
            and sorted(meta['data'])==cipher_sync.TABLES
            and sorted(meta['seq'])==cipher_sync.SEQUENCES, 'metadata')
    row_tables = _row_tables(meta)
    tables = {}
    total = 0
    for name,blob in parts.items():
        size = meta['sizes'][name]
        require(type(size) is int and 0 <= size <= cipher_sync.MAX_CLEAR - total, 'size')
        if name in row_tables:
            data = _row_table(key, name, blob, row_tables[name], size, meta['data'][name])
        else:
            data = unpack(key, name, blob, size)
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
