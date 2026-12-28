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
SERIES = {'write_requests', 'friend_chat_messages', 'team_chat_messages', 'meeting_chat_messages'}
MAX_SLOTS = 192
MAX_CIPHER_V4 = 160 * 1024 * 1024
MAX_CLEAR_V4 = 288 * 1024 * 1024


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
    require(type(version) is int and version in (2, 3, 4, 5), 'version')
    require(('segments' in meta) == (version >= 4) and ('files' in meta) == (version == 5), 'version')
    if version >= 4 and 'rows' not in meta:
        return {}
    if version == 2:
        require('rows' not in meta, 'version')
        return {}
    rows = meta.get('rows')
    require(isinstance(rows, dict) and rows
            and set(rows) <= set(cipher_sync.table_names(meta.get('schema', 48))) - {'ai_jobs'},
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


def _file_table(key, name, payload, descriptor, size, fingerprint, schema):
    """Restore the signed schema's COPY text, including generated data until copy_input."""
    require(isinstance(descriptor, list) and len(descriptor) == 2, 'file-index')
    length, total = descriptor
    require(_positive(total) and total == len(payload) and _positive(length)
            and length <= 128 * 1024 and length < total, 'file-length')
    directory = json.loads(unpack(key, name + ':files', payload[:length], 1024 * 1024))
    require(isinstance(directory, list) and len(directory) == 2, 'file-directory')
    rows, bodies = directory
    require(isinstance(rows, list) and isinstance(bodies, list)
            and 0 < len(bodies) <= len(rows) <= 1024, 'file-count')
    offset, data, reserved = length, {}, 0
    for item in bodies:
        require(isinstance(item, list) and len(item) == 3, 'file-body')
        body, n, k = item
        require(isinstance(body, str) and re.fullmatch('[0-9a-f]{128}', body)
                and body not in data and _positive(n) and n <= 10485760
                and _positive(k) and 28 <= k <= total-offset, 'file-size')
        reserved += n * 2 + 3
        require(reserved <= size <= cipher_sync.MAX_CLEAR, 'file-bound')
        raw = unpack(key, name + ':body:' + body, payload[offset:offset+k], n)
        require(len(raw) == n and hashlib.sha256(raw).hexdigest() == body[64:], 'file-digest')
        data[body] = raw
        offset += k
    require(offset == total, 'file-end')
    before_width, after_width = {'file_assets': (10, 5 if schema in (49, 50, 51, 52) else 3), 'chat_attachments': (6, 1)}[name]
    output, used, prior = bytearray(), set(), ''
    hashes = hashlib.sha256()
    for row in rows:
        require(isinstance(row, list) and len(row) == 4, 'file-record')
        digest, body, before, after = row
        require(_digest(digest) and digest > prior and isinstance(body, str) and body in data
                and isinstance(before, str) and isinstance(after, str), 'file-row')
        require(before.endswith('\t') and before.count('\t') == before_width and '\n' not in before
                and after.startswith('\t') and after.count('\t') == after_width
                and after.endswith('\n') and after.count('\n') == 1
                and '\r' not in before + after, 'file-columns')
        raw = data[body]
        require(after[1:-1].split('\t')[0] == str(len(raw)), 'file-bytes')
        prefix, suffix = before.encode(), after.encode()
        require(len(output) + len(prefix) + 3 + len(raw) * 2 + len(suffix) <= size, 'file-limit')
        output.extend(prefix)
        output.extend(rb'\\x')
        output.extend(raw.hex().encode())
        output.extend(suffix)
        used.add(body)
        hashes.update(bytes.fromhex(digest))
        prior = digest
    require(used == set(data) and len(output) == size and hashes.hexdigest() == fingerprint,
            'file-table')
    return bytes(output)


def _day(key, name, day, blob, length, size):
    require(_positive(length) and length <= 131072 and length < len(blob)
            and 0 < size <= 32 * 1024 * 1024, 'day-size')
    entries = json.loads(unpack(key, f'{name}:dir:{day}', blob[:length], 192 * 1024))
    blocks = 14 * 96 if name.startswith('v4_study_intervals_') else 1440
    require(isinstance(entries, list) and 0 < len(entries) <= blocks, 'minutes')
    result = bytearray()
    offset, last = length, -1
    for item in entries:
        require(isinstance(item, list) and len(item) == 4, 'minute-entry')
        minute, digest, plain, encrypted = item
        require(type(minute) is int and last < minute < blocks and _digest(digest)
                and _positive(plain) and plain <= size - len(result)
                and _positive(encrypted) and 28 <= encrypted <= len(blob) - offset, 'minute-size')
        piece = unpack(key, f'{name}:minute:{day}:{minute}:{digest}',
                       blob[offset:offset+encrypted], plain)
        require(len(piece) == plain and piece.endswith(b'\n') and b'\r' not in piece, 'minute-record')
        result.extend(piece)
        offset += encrypted
        last = minute
    require(len(result) == size and offset == len(blob), 'day-end')
    return result


def _assemble_segments(key, meta, parts, extras):
    directory = meta['segments']
    allowed = SERIES | {'study_intervals'} if meta.get('schema') in (51, 52) else SERIES
    require(isinstance(directory, dict) and directory and set(directory) <= allowed
            and not set(directory).intersection(meta.get('rows', {})), 'series')
    remaining = set(extras)
    tables = {}
    for table, days in directory.items():
        require(isinstance(days, dict) and len(days) <= MAX_SLOTS and meta['sizes'][table] == 0
                and unpack(key, table, parts.pop(table), 0) == b'', 'series-placeholder')
        slots = {name for name in remaining if name.startswith('v4_' + table + '_')}
        require(slots == {f'v4_{table}_{i}' for i in range(len(slots))}, 'slot-gap')
        remaining -= slots
        data = bytearray()
        for day, entry in days.items():
            require(re.fullmatch('-?(?:0|[1-9][0-9]{0,8})', day) and str(int(day)) == day
                    and isinstance(entry, list) and len(entry) == 3, 'day')
            i, digest, length = entry
            name = f'v4_{table}_{i}'
            require(type(i) is int and name in slots and _digest(digest), 'slot')
            slots.remove(name)
            data.extend(_day(key, name, day, parts.pop(name), length, meta['sizes'][name]))
        for name in slots:
            require(meta['sizes'][name] == 0 and unpack(key, name, parts.pop(name), 0) == b'', 'retired-slot')
        tables[table] = bytes(data)
    require(not remaining, 'unrecognized-slots')
    return tables


def read_cloud(db, keys, expected_ms=None):
    """One read-only snapshot. Caller pins the project and checks freshness/rollback independently."""
    expected_schema = keys.get('schema', 48)
    expected_tables = cipher_sync.table_names(expected_schema)
    with cipher_sync.transaction(db, read=True):
        ms, root, pin = db.execute("""SELECT (extract(epoch FROM snapshot)*1000)::bigint,root,pin
            FROM sr_cloud.state WHERE id=1 AND runs>0""").fetchone()
        require(expected_ms is None or ms >= expected_ms, 'stale')
        jobs = [f'ai_jobs_{n:02d}' for n in range(64)]
        names = [t for t in expected_tables if t != 'ai_jobs'] + jobs + ['_head']
        sizes = dict(db.execute("SELECT name,octet_length(payload) FROM sr_cloud.parts"))
        extras = set(sizes) - set(names)
        require(set(names) <= set(sizes) and sizes['_head'] <= 65536 and len(extras) <= MAX_SLOTS
                and all(re.fullmatch(r'v4_[a-z_]+_[0-9]{1,3}', name) for name in extras)
                and all(28 <= n <= cipher_sync.MAX_PART for n in sizes.values())
                and sum(sizes.values()) <= (MAX_CIPHER_V4 if extras else cipher_sync.MAX_TOTAL), 'inventory')
        names.extend(extras)
        # Stay in this repeatable-read snapshot. Avoid one 160 MiB query on a
        # remote connection with a short per-statement timeout.
        parts = {}
        pending, nbytes = [], 0
        def fetch():
            parts.update(db.execute("SELECT name,payload FROM sr_cloud.parts WHERE name=ANY(%s::text[])",
                                    (pending,), binary=True))
        for name in sorted(sizes):
            if pending and nbytes + sizes[name] > 8 * 1024 * 1024:
                fetch()
                pending, nbytes = [], 0
            pending.append(name)
            nbytes += sizes[name]
        fetch()
        require({n: len(b) for n, b in parts.items()} == sizes, 'inventory')
    hashes = {n: hashlib.sha256(parts[n]).hexdigest() for n in sorted(names)}
    aggregate = hashlib.sha256(','.join(f'{n}:{h}' for n,h in hashes.items()).encode()).hexdigest()
    message = f'oneul-cloud-state|{root}|{aggregate}|{ms}'.encode()
    bound = hmac.new(keys['pin'].encode(), bytes.fromhex(keys['encryption']), 'sha256').hexdigest()
    expected = hmac.new(bound.encode(), message, 'sha256').hexdigest()
    require(hmac.compare_digest(expected, pin), 'integrity')
    key = AESGCM(bytes.fromhex(keys['encryption']))
    meta = json.loads(unpack(key, '_head', parts.pop('_head'), 4 * 1024 * 1024))
    del hashes['_head']
    require(meta['root']==root and meta['parts']==hashes
            and sorted(meta['sizes'])==sorted(hashes) and sorted(meta['jobs'])==jobs
            and sorted(meta['data'])==expected_tables
            and sorted(meta['seq'])==cipher_sync.SEQUENCES, 'metadata')
    # Pre-V49 receipts have no schema field. Never guess the width from file data.
    schema = meta.get('schema', 48)
    require(type(schema) is int and expected_schema == schema, 'schema')
    if schema in (50,51,52):
        require(_digest(keys.get('shape')) and _digest(keys.get('history'))
                and meta['shape'] == keys['shape'] and meta['data']['flyway_schema_history'] == keys['history'],
                'schema')
    row_tables = _row_tables(meta)
    v4 = meta['v'] >= 4
    files = meta.get('files', {})
    require(isinstance(files, dict) and (files or meta['v'] != 5)
            and set(files) <= {'file_assets', 'chat_attachments'}
            and not set(files).intersection(row_tables), 'file-tables')
    require(v4 or not extras, 'version')
    ceiling = MAX_CLEAR_V4 if v4 else cipher_sync.MAX_CLEAR
    require(all(type(n) is int and 0 <= n <= cipher_sync.MAX_CLEAR for n in meta['sizes'].values())
            and sum(meta['sizes'].values()) <= ceiling, 'size')
    tables = _assemble_segments(key, meta, parts, extras) if v4 else {}
    total = sum(map(len, tables.values()))
    for name,blob in parts.items():
        size = meta['sizes'][name]
        require(type(size) is int and 0 <= size <= ceiling - total, 'size')
        if name in files:
            data = _file_table(key, name, blob, files[name], size, meta['data'][name], schema)
        elif name in row_tables:
            data = _row_table(key, name, blob, row_tables[name], size, meta['data'][name])
        else:
            data = unpack(key, name, blob, size)
        total += len(data)
        require(len(data)==meta['sizes'][name] and total<=ceiling, 'size')
        tables[name]=copy_input(name, data)
    tables['ai_jobs'] = b''.join(tables.pop(name) for name in jobs)
    require(sorted(tables)==expected_tables, 'tables')
    for val in meta['seq'].values():
        require(isinstance(val[0],str) and isinstance(val[1],bool), 'sequence')
        val[0]=int(val[0])
    meta['at']=ms/1000
    return meta,tables
