"""PG17, one application schema per chain. Caller pins endpoints, key and prior head."""
import hashlib
import json
import os
import time
import zlib
from contextlib import contextmanager
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
import archive

EXPECTED = archive.expected_records(False)
TABLES = sorted(x.decode() for x in EXPECTED[b'TABLE DATA'])
STUDY_TABLES = sorted(x.decode() for x in archive.expected_records(False, schema=50)[b'TABLE DATA'])
BOOK_TABLES = sorted(x.decode() for x in archive.expected_records(False, schema=51)[b'TABLE DATA'])
SEQUENCES = sorted(x.decode() for x in EXPECTED[b'SEQUENCE SET'])
HEAD = '_head'
MAX_TOTAL = 32 * 1024 * 1024
MAX_PART = 16 * 1024 * 1024
MAX_CLEAR = 64 * 1024 * 1024
NS = 'shareroom_pilot.'
PREFIX = b'oneul/sr_cipher/1/'
require = archive.require
SETTINGS = """SET LOCAL search_path=pg_catalog;
SET LOCAL statement_timeout='12s'; SET LOCAL lock_timeout='2s';
SET LOCAL idle_in_transaction_session_timeout='120s';
SET LOCAL timezone='UTC'; SET LOCAL bytea_output='hex';
SET LOCAL extra_float_digits=3; SET LOCAL datestyle='ISO, YMD';
SET LOCAL intervalstyle='postgres'; SET LOCAL row_security=off"""
# Only checked-in names are interpolated. Each digest includes multiplicity and NULLs.
def table_names(schema):
    require(type(schema) is int and schema in (48, 49, 50, 51), 'schema')
    if schema == 51:
        return BOOK_TABLES
    return STUDY_TABLES if schema == 50 else TABLES


def _digests(schema):
    return ' UNION ALL '.join(
        f"""SELECT '{name}', sha256(coalesce(string_agg(h,''::bytea ORDER BY h), ''::bytea))
        FROM (SELECT sha256(record_send(r)) h FROM {NS}{name} r) src""" for name in table_names(schema))


def _packed(schema):
    return f"""SELECT string_agg(h, ''::bytea ORDER BY name COLLATE "C")
    FROM ({_digests(schema)}) AS entries(name,h)
    HAVING array_agg(name ORDER BY name COLLATE "C")=%s::text[]
       AND bool_and(octet_length(h)=32)"""


# Only the PC capture path packs the result. Retain the independent row-by-row
# comparison for replay, the daily archive and other consumers.
PACKED = _packed(48)
SEQ_VALUES = ' UNION ALL '.join(
    f"SELECT '{name}', last_value, is_called FROM {NS}{name}" for name in SEQUENCES)
SHAPE = """SELECT sha256(convert_to(string_agg(
    jsonb_build_array(c.relname,a.attname,a.atttypid,a.atttypmod,a.attnotnull,
                        a.attidentity,a.attgenerated)::text, ',' ORDER BY c.relname COLLATE "C",a.attnum),
                        'UTF8')),count(distinct c.oid)
 FROM pg_class c JOIN pg_attribute a ON c.oid=a.attrelid
 WHERE c.relnamespace='shareroom_pilot'::regnamespace AND c.relkind IN ('r','p')
   AND c.relpersistence='p' AND a.attnum>0 AND NOT a.attisdropped"""
STORE = 'sr_cipher.parts'
INVENTORY_STAMP = f"""
    SELECT count(*), sha256(coalesce(string_agg(
        int4send(octet_length(convert_to(name, 'UTF8'))) || convert_to(name, 'UTF8')
        || sha256(payload) || int4send(octet_length(payload)),
        ''::bytea ORDER BY name COLLATE "C"), ''::bytea))
    FROM {STORE}"""
GUARD = """SELECT current_user='sr_cipher_sync' AND session_user=current_user
 AND NOT (rolsuper OR rolbypassrls OR rolcreaterole OR rolcreatedb OR rolreplication OR rolinherit)
 AND rolconnlimit=1 AND NOT has_schema_privilege('shareroom_pilot','USAGE,CREATE')
 AND NOT has_schema_privilege('sr_cipher','CREATE')
 AND NOT has_table_privilege('sr_cipher.parts','DELETE,TRUNCATE,TRIGGER')
 AND NOT has_column_privilege('sr_cipher.parts','name','UPDATE')
 AND NOT EXISTS (SELECT FROM pg_auth_members WHERE member=r.oid)
 AND to_regrole('shareroom_runtime') IS NULL
 AND EXISTS (SELECT FROM pg_class WHERE oid='sr_cipher.parts'::regclass
    AND relowner='sr_cipher_owner'::regrole AND relkind='r' AND relpersistence='p'
    AND NOT (relrowsecurity OR relhastriggers OR relhasrules))
 FROM pg_roles r WHERE rolname=current_user"""


def digest(data):
    return hashlib.sha256(data).hexdigest()


def seal(key, name, data):
    require(len(data) <= MAX_CLEAR, 'clear-limit')
    nonce = os.urandom(12)
    blob = nonce + AESGCM(key).encrypt(nonce, zlib.compress(data, 3), PREFIX + name.encode())
    require(len(blob) <= MAX_PART, 'part-limit')
    return blob


def unseal(key, name, blob):
    require(28 <= len(blob) <= MAX_PART, 'part-limit')
    packed = AESGCM(key).decrypt(blob[:12], blob[12:], PREFIX + name.encode())
    dec = zlib.decompressobj()
    data = dec.decompress(packed, MAX_CLEAR + 1)
    require(len(data) <= MAX_CLEAR and dec.eof and not dec.unused_data, 'unpack')
    return data


def check_connection(db):
    require(db.autocommit and db.info.transaction_status == 0
            and db.info.server_version // 10000 == 17 and db.info.encoding == 'utf-8', 'session')


@contextmanager
def transaction(db, *, read=False):
    check_connection(db)
    with db.transaction():
        if read:
            db.execute('SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY')
        db.execute(SETTINGS, prepare=False)
        yield


def catalog(db, schema=48):
    names = table_names(schema)
    shape, n = db.execute(SHAPE, binary=True).fetchone()
    require(n == len(names) and db.execute("""
        SELECT count(*) FILTER (WHERE version=%s AND success)=1 AND bool_and(success)
               AND max(version::int)=%s
               AND (SELECT count(*) FROM pg_attribute
                    WHERE attrelid='shareroom_pilot.file_assets'::regclass AND NOT attisdropped
                      AND attname IN ('preparation_id','goal_id') AND atttypid='uuid'::regtype)=%s
        FROM shareroom_pilot.flyway_schema_history""",
        (str(schema), schema, 2 if schema >= 49 else 0)).fetchone()[0], 'schema')
    require(db.execute("""SELECT count(*)=13 FROM pg_class
        WHERE relnamespace='shareroom_pilot'::regnamespace
         AND relkind='S' AND relpersistence='p'""").fetchone()[0], 'sequence-layout')
    return shape.hex()


def fingerprint(db, schema=48):
    values = {name: h.hex() for name, h in db.execute(_digests(schema), binary=True)}
    require(sorted(values) == table_names(schema), 'tables')
    return values


def packed_fingerprint(db, schema=48):
    names = table_names(schema)
    row = db.execute(_packed(schema) if schema >= 50 else PACKED, (names,), binary=True).fetchone()
    require(row and isinstance(row[0], bytes) and len(row[0]) == 32 * len(names), 'tables')
    return {name: row[0][i*32:(i+1)*32].hex() for i, name in enumerate(names)}


def sequences(db):
    return {name: [v, called] for name, v, called in db.execute(SEQ_VALUES, binary=True)}


def store_guard(db):
    require(db.execute(GUARD).fetchone() == (True,), 'destination')


def inventory(db):
    rows = db.execute(f'SELECT name,sha256(payload),octet_length(payload) FROM {STORE}', binary=True)
    return {name: [h.hex(), n] for name, h, n in rows}


def inventory_stamp(db):
    return db.execute(INVENTORY_STAMP, binary=True).fetchone()


def expected_stamp(parts):
    """Reconstruct PG int4send framing from the authenticated manifest and pinned head."""
    result = hashlib.sha256()
    for name, (h, size) in sorted(parts.items()):
        encoded = name.encode('ascii')
        raw = bytes.fromhex(h)
        require(len(raw) == 32 and raw.hex() == h and type(size) is int and 0 < size <= MAX_PART,
                'inventory')
        result.update(len(encoded).to_bytes(4, 'big'))
        result.update(encoded)
        result.update(raw)
        result.update(size.to_bytes(4, 'big'))
    return len(parts), result.digest()


def head(db, key, pinned, *, schema=None):
    names = table_names(schema) if schema is not None else TABLES
    observed = inventory_stamp(db)
    if observed == expected_stamp({}):
        require(pinned is None, 'missing')
        return None
    require(observed and observed[0] == len(names) + 1, 'inventory')
    # Reject an unpinned or damaged head before transferring its ciphertext.
    row = db.execute(f"""SELECT payload FROM {STORE} WHERE name=%s
                          AND octet_length(payload) BETWEEN 28 AND %s
                          AND encode(sha256(payload),'hex')=%s""",
                     (HEAD, MAX_PART, pinned), binary=True).fetchone()
    require(pinned and row and digest(row[0]) == pinned, 'unexpected-head')
    blob = row[0]
    v = json.loads(unseal(key, HEAD, blob))
    version = v.get('schema', 48)
    require(table_names(version) == names and (schema is None or version == schema), 'schema-clock')
    require(v['v'] == 1 and sorted(v['parts']) == names
            and sorted(v['data']) == names and sorted(v['seq']) == SEQUENCES
            and sorted(v['sizes']) == names and sum(v['sizes'].values()) <= MAX_CLEAR, 'inventory')
    require(observed == expected_stamp(dict(v['parts'], _head=[pinned, len(blob)])), 'inventory')
    return v


def copy_floor(src, names):
    """Lower bound for PG17 COPY text, in the caller's UTF-8 read snapshot."""
    if not names:
        return 0
    from psycopg import sql
    # COPY table TO STDOUT skips generated columns. Only fetch a projection
    # for relations that have them. Keep column names quoted as identifiers.
    projected = dict(src.execute("""
        SELECT c.relname, array_agg(a.attname::text ORDER BY a.attnum)
                             FILTER (WHERE a.attgenerated = '')
        FROM pg_class c JOIN pg_attribute a ON a.attrelid = c.oid
        WHERE c.relnamespace = 'shareroom_pilot'::regnamespace
          AND c.relname::text = ANY(%s::text[]) AND a.attnum > 0 AND NOT a.attisdropped
        GROUP BY c.relname HAVING bool_or(a.attgenerated <> '')
    """, (names,)))
    # record_out uses the same type output functions as COPY. Removing every
    # quote and backslash drops any record quoting/escaping and sometimes real
    # data. Commas cost one byte like tabs, the two parentheses cost one byte
    # more than the final newline. COPY additionally escapes controls and NULL.
    scans = []
    for table in names:
        columns = (sql.SQL(',').join(sql.Identifier('r', col) for col in projected[table])
                   if table in projected else sql.SQL('r.*'))
        scans.append(sql.SQL("""
            SELECT sum(octet_length(convert_to(
                translate(ROW({})::text, chr(34) || chr(92), ''), 'UTF8')) - 1) AS n
            FROM {} r
        """).format(columns, sql.Identifier('shareroom_pilot', table)))
    query = sql.SQL('SELECT coalesce(sum(n), 0)::bigint FROM ({}) s').format(
        sql.SQL(' UNION ALL ').join(scans))
    return src.execute(query, binary=True).fetchone()[0]


def capture(src, dest, key, pinned, limit, *, max_seconds=95, schema=48):
    """Compare a single snapshot and publish one transaction. Pin only after COMMIT."""
    begin = time.monotonic()
    require(src is not dest and 0 < limit <= MAX_CLEAR and 0 < max_seconds <= 110, 'configuration')
    with transaction(dest):
        store_guard(dest)
        require(dest.execute('SELECT pg_try_advisory_xact_lock(226,252)').fetchone()[0], 'busy')
        previous = head(dest, key, pinned, schema=schema)
        parts = previous['parts'].copy() if previous else {}
        sizes = previous['sizes'].copy() if previous else {}
        total = 0
        changed = {}
        with transaction(src, read=True):
            stamp, permitted = src.execute("""SELECT extract(epoch FROM transaction_timestamp())::float8,
                current_user='sr_archive' AND session_user=current_user AND
                NOT has_schema_privilege('shareroom_pilot','CREATE') AND
                current_setting('transaction_read_only')='on'""").fetchone()
            require(permitted and abs(time.time()-stamp) < 15, 'source')
            shape = catalog(src, schema)
            state = packed_fingerprint(src, schema)
            if previous:
                require(previous.get('schema', 48) == schema
                        and stamp > previous['at'] and shape == previous['shape']
                        and state['flyway_schema_history'] == previous['data']['flyway_schema_history'],
                        'schema-clock')
            pending = [name for name in table_names(schema) if not previous or previous['data'][name] != state[name]]
            minimum = copy_floor(src, pending)
            require(minimum <= limit, 'transfer-limit')
            require(minimum + sum(n for name, n in sizes.items() if name not in pending)
                    <= MAX_CLEAR, 'aggregate-limit')
            require(time.monotonic()-begin < max_seconds, 'deadline')
            for name in pending:
                data = bytearray()
                with src.cursor().copy(f'COPY {NS}{name} TO STDOUT') as copy:
                    for row in copy:
                        total += len(row)
                        require(total <= limit, 'transfer-limit')
                        data.extend(row)
                changed[name] = seal(key, name, bytes(data))
                sizes[name] = len(data)
                require(time.monotonic()-begin < max_seconds, 'deadline')
            seq = sequences(src)
        for name, payload in changed.items():
            parts[name] = [digest(payload), len(payload)]
        require(sum(sizes.values()) <= MAX_CLEAR, 'aggregate-limit')
        manifest = dict(v=1, at=stamp, shape=shape, data=state, seq=seq, parts=parts, sizes=sizes)
        if schema != 48:
            manifest['schema'] = schema
        blob = seal(key, HEAD, json.dumps(manifest, separators=(',', ':')).encode())
        require(sum(n for _, n in parts.values()) + len(blob) <= MAX_TOTAL, 'storage-limit')
        with dest.cursor() as cur:
            cur.executemany(f"""INSERT INTO {STORE}(name,payload) VALUES (%s,%s)
                ON CONFLICT(name) DO UPDATE SET payload=excluded.payload""",
                [*changed.items(), (HEAD, blob)])
        expected = dict(parts, _head=[digest(blob), len(blob)])
        require(inventory_stamp(dest) == expected_stamp(expected), 'write-check')
        require(time.monotonic()-begin < max_seconds and abs(time.time()-stamp) < 120, 'deadline')
    return dict(head=digest(blob), snapshot=stamp, changed=len(changed), clearBytes=total,
                storedBytes=sum(n for _, n in expected.values()),
                gapSeconds=None if not previous else round(stamp-previous['at'], 3),
                seconds=round(time.monotonic()-begin, 3))


def retrieve(db, key, pinned, *, schema=None):
    """Use a repeatable read even if the next scheduled writer has started."""
    with transaction(db, read=True):
        store_guard(db)
        meta = head(db, key, pinned, schema=schema)
        require(meta and sum(n for _, n in meta['parts'].values()) <= MAX_TOTAL, 'receipt')
        tables = {}
        for name, payload in db.execute(f'SELECT name,payload FROM {STORE} WHERE name<>%s',
                                        (HEAD,), binary=True):
            require(digest(payload) == meta['parts'][name][0], 'receipt')
            tables[name] = unseal(key, name, payload)
            require(len(tables[name]) == meta['sizes'][name], 'size')
        require(sorted(tables) == table_names(meta.get('schema', 48))
                and sum(map(len, tables.values())) <= MAX_CLEAR, 'size')
    return meta, tables


def replay(local, meta, tables):
    """Caller supplies a fresh offline PG17 with trusted pre-data DDL, before post-data."""
    require(local.info.host in ('127.0.0.1', '/var/run/postgresql')
            and local.info.dbname == 'sr_replay' and local.info.user == 'postgres', 'local-only')
    schema = meta.get('schema', 48)
    names = table_names(schema)
    require(sorted(tables) == names, 'tables')
    with transaction(local):
        require(catalog_empty(local, schema), 'empty')
        for name in names:
            with local.cursor().copy(f'COPY {NS}{name} FROM STDIN') as cp:
                cp.write(tables[name])
        require(catalog(local, schema) == meta['shape']
                and fingerprint(local, schema) == meta['data'], 'replay')
        for name in SEQUENCES:
            v, called = meta['seq'][name]
            local.execute("SELECT setval(%s::regclass,%s,%s)", (NS+name, v, called))
        require(sequences(local) == meta['seq'], 'sequence')


def catalog_empty(db, schema=48):
    return not db.execute('SELECT ' + ' OR '.join(
        f'EXISTS(TABLE {NS}{name})' for name in table_names(schema))).fetchone()[0]
