-- PG17. Run the whole batch separately on each database. No relation, role or slot names in output.
BEGIN READ ONLY;
SET LOCAL search_path = pg_catalog;
SET LOCAL lock_timeout = '2s';
SET LOCAL statement_timeout = '15s';
SET LOCAL TIME ZONE 'UTC';
SET LOCAL DateStyle = 'ISO, YMD';
SET LOCAL IntervalStyle = 'postgres';
SET LOCAL standard_conforming_strings = on;

WITH app AS (
    SELECT oid FROM pg_namespace WHERE nspname = 'shareroom_pilot'
), actor AS (
    SELECT rolsuper, rolcanlogin, rolreplication, rolbypassrls,
           has_database_privilege(current_database(), 'CREATE') AS db_create,
           pg_has_role('pg_create_subscription', 'MEMBER') AS subscriber_member,
           pg_has_role('pg_create_subscription', 'USAGE') AS subscriber
    FROM pg_roles WHERE rolname = current_user
), objects AS (
    SELECT c.* FROM pg_class c JOIN app a ON a.oid = c.relnamespace
), tables AS MATERIALIZED (
    SELECT c.oid, c.relname, c.relowner, c.relreplident, c.relrowsecurity, c.relforcerowsecurity,
           EXISTS (SELECT FROM pg_index i WHERE i.indrelid=c.oid AND i.indisprimary AND i.indisvalid
                   AND i.indimmediate) AS pk,
           EXISTS (SELECT FROM pg_index i WHERE i.indrelid=c.oid AND i.indisreplident AND i.indisvalid) AS ri,
           pg_table_size(c.oid) AS heap_bytes, pg_total_relation_size(c.oid) AS physical_bytes
    FROM objects c
    WHERE c.relkind='r' AND c.relpersistence='p' AND c.relname <> 'flyway_schema_history'
), history AS MATERIALIZED (
    -- Fixed SELECT only. The relation may not exist on a newly provisioned B.
    SELECT CASE WHEN EXISTS (
        SELECT FROM objects WHERE relname='flyway_schema_history' AND relkind='r'
          AND has_schema_privilege(relnamespace,'USAGE') AND has_table_privilege(oid,'SELECT')
          AND NOT row_security_active(oid)
    ) THEN query_to_xml($history$
        SELECT max(CASE WHEN success AND version ~ '^[0-9]{1,8}$' THEN version::int END) AS latest,
               count(*) FILTER (WHERE NOT success) AS failures,
               count(*) FILTER (WHERE success AND version='48' AND type='SQL') AS applied,
               count(*) FILTER (WHERE success AND version='49' AND type='SQL') AS applied49,
               count(*) FILTER (WHERE success AND version='50' AND type='SQL') AS applied50
        FROM shareroom_pilot.flyway_schema_history
    $history$,false,false,'') END AS doc
), fields AS (
    SELECT t.relname, a.attname, a.attnum, a.attidentity, a.attgenerated, a.attnotnull,
           format_type(a.atttypid,a.atttypmod) AS data_type, pg_get_expr(d.adbin,d.adrelid) AS default_expr,
           coll.collname
    FROM tables t JOIN pg_attribute a ON a.attrelid=t.oid AND a.attnum>0 AND NOT a.attisdropped
    LEFT JOIN pg_attrdef d ON d.adrelid=a.attrelid AND d.adnum=a.attnum
    LEFT JOIN pg_collation coll ON coll.oid=a.attcollation
), triggers AS (
    SELECT t.relname, tr.oid, tr.tgenabled
    FROM tables t JOIN pg_trigger tr ON tr.tgrelid=t.oid WHERE NOT tr.tgisinternal
), definitions AS (
    SELECT jsonb_build_array('table',relname,relreplident,relrowsecurity,relforcerowsecurity)::text AS item FROM tables
    UNION ALL SELECT jsonb_build_array('column',to_jsonb(f))::text FROM fields f
    UNION ALL SELECT jsonb_build_array('constraint',t.relname,c.conname,c.convalidated,pg_get_constraintdef(c.oid))::text
        FROM tables t JOIN pg_constraint c ON c.conrelid=t.oid
    UNION ALL SELECT jsonb_build_array('index',t.relname,i.indisvalid,pg_get_indexdef(i.indexrelid))::text
        FROM tables t JOIN pg_index i ON i.indrelid=t.oid
    UNION ALL SELECT jsonb_build_array('trigger',relname,tgenabled,pg_get_triggerdef(oid))::text FROM triggers
    UNION ALL SELECT jsonb_build_array('view',relname,pg_get_viewdef(oid))::text FROM objects WHERE relkind='v'
    UNION ALL SELECT jsonb_build_array('function',replace(pg_get_functiondef(p.oid),E'\r\n',E'\n'))::text
        FROM pg_proc p JOIN app a ON p.pronamespace=a.oid WHERE p.prokind IN ('f','p')
    UNION ALL SELECT jsonb_build_array('sequence',o.relname,s.seqstart,s.seqincrement,s.seqmax,s.seqmin,s.seqcache,s.seqcycle)::text
        FROM objects o JOIN pg_sequence s ON s.seqrelid=o.oid WHERE o.relpersistence='p'
), sizes AS (
    SELECT pg_database_size(current_database()) AS db_bytes, 500000000::bigint AS budget,
           coalesce(sum(heap_bytes),0) AS storage, coalesce(sum(physical_bytes),0) AS footprint FROM tables
), published AS (
    SELECT p.pubname, count(*) AS covered, count(*) FILTER (WHERE p.rowfilter IS NOT NULL) AS filtered
    FROM pg_publication_tables p JOIN tables t ON t.relname=p.tablename
    WHERE p.schemaname='shareroom_pilot' GROUP BY p.pubname
), slots AS (
    SELECT count(*) AS used,
           count(*) FILTER (WHERE database=current_database() AND slot_type='logical') AS local_logical,
           count(*) FILTER (WHERE database=current_database() AND NOT active) AS local_inactive,
           count(*) FILTER (WHERE database=current_database() AND wal_status='lost') AS local_lost,
           CASE WHEN NOT pg_is_in_recovery() AND has_function_privilege('pg_current_wal_lsn()','EXECUTE')
                THEN pg_wal_lsn_diff(pg_current_wal_lsn(),(SELECT restart_lsn FROM pg_replication_slots
                      WHERE database=current_database() AND restart_lsn IS NOT NULL ORDER BY restart_lsn LIMIT 1))
           END AS retained_distance
    FROM pg_replication_slots
)
SELECT jsonb_build_object(
    'postgres17',current_setting('server_version_num')::int / 10000 = 17,
    'app_schema',EXISTS (SELECT FROM app),
    'flyway_readable',doc IS NOT NULL,
    'flyway_latest',((xpath('/table/row/latest/text()',doc))[1]::text)::int,
    'flyway_failures',((xpath('/table/row/failures/text()',doc))[1]::text)::int,
    'v48_applied',((xpath('/table/row/applied/text()',doc))[1]::text)::int = 1,
    'v49_applied',((xpath('/table/row/applied49/text()',doc))[1]::text)::int = 1,
    'v50_applied',((xpath('/table/row/applied50/text()',doc))[1]::text)::int = 1,
    'schema_sha256',CASE WHEN EXISTS (SELECT FROM tables) THEN
        (SELECT encode(sha256(convert_to(string_agg(item,E'\n' ORDER BY item COLLATE "C"),'UTF8')),'hex') FROM definitions) END,
    'relations',(SELECT jsonb_build_object(
        'persistent',count(*),'without_pk',count(*) FILTER (WHERE NOT pk),
        'full_identity',count(*) FILTER (WHERE relreplident='f'),
        'without_update_identity',count(*) FILTER (WHERE NOT (relreplident='f' OR
            (relreplident='d' AND pk) OR (relreplident='i' AND ri))),
        'rls',count(*) FILTER (WHERE relrowsecurity),'forced_rls',count(*) FILTER (WHERE relforcerowsecurity),
        'rls_active',count(*) FILTER (WHERE row_security_active(oid)),
        'select_denied',count(*) FILTER (WHERE NOT has_table_privilege(oid,'SELECT')),
        'not_owned',count(*) FILTER (WHERE NOT pg_has_role(relowner,'USAGE')),
        'cannot_set_owner',count(*) FILTER (WHERE NOT pg_has_role(relowner,'SET')),
        'partition_roots',(SELECT count(*) FROM objects WHERE relkind='p'),
        'unlogged_excluded',(SELECT count(*) FROM objects WHERE relkind='r' AND relpersistence='u'),
        'ordinary_triggers',(SELECT count(*) FROM triggers WHERE tgenabled='O'),
        'replica_or_always_triggers',(SELECT count(*) FROM triggers WHERE tgenabled IN ('R','A')),
        'disabled_triggers',(SELECT count(*) FROM triggers WHERE tgenabled='D'),
        'generated_columns',(SELECT count(*) FROM fields WHERE attgenerated<>''),
        'identity_columns',(SELECT count(*) FROM fields WHERE attidentity<>''),
        'persistent_sequences',(SELECT count(*) FROM objects WHERE relkind='S' AND relpersistence='p')
    ) FROM tables),
    'bytes',jsonb_build_object('database',db_bytes,'budget',budget,'remaining',budget-db_bytes,
        'dump_storage_proxy',storage,'app_including_indexes',footprint),
    'access',jsonb_build_object(
        'login',rolcanlogin,'superuser',rolsuper,'replication',rolreplication,'bypass_rls',rolbypassrls,
        'schema_usage',(SELECT has_schema_privilege(oid,'USAGE') FROM app),
        'database_create',db_create,'subscriber_membership',subscriber_member,'pg_create_subscription',subscriber,
        'subscriber_create_prerequisites',db_create AND subscriber,
        'standby_server',pg_is_in_recovery(),'default_read_only',current_setting('default_transaction_read_only')::boolean),
    'replication',jsonb_build_object(
        'logical_wal',current_setting('wal_level')='logical',
        'publications',(SELECT count(*) FROM pg_publication),
        'app_publications',(SELECT count(*) FROM published),
        'largest_app_coverage',(SELECT coalesce(max(covered),0) FROM published),
        'row_filtered_memberships',(SELECT coalesce(sum(filtered),0) FROM published),
        'max_slots',current_setting('max_replication_slots')::int,'used_slots',used,
        'logical_slots_here',local_logical,'inactive_slots_here',local_inactive,'lost_slots_here',local_lost,
        'oldest_slot_wal_distance_bytes',retained_distance,
        'slot_wal_cap_mb',(SELECT setting::bigint FROM pg_settings WHERE name='max_slot_wal_keep_size'),
        'max_senders',current_setting('max_wal_senders')::int,'senders',(SELECT count(*) FROM pg_stat_replication),
        'logical_worker_limit',current_setting('max_logical_replication_workers')::int,
        'sync_per_subscription',current_setting('max_sync_workers_per_subscription')::int,
        'worker_limit',current_setting('max_worker_processes')::int,
        'subscriptions_here',(SELECT count(DISTINCT subid) FROM pg_stat_subscription),
        'connected_backends',(SELECT sum(numbackends) FROM pg_stat_database),
        'max_connections',current_setting('max_connections')::int,
        'reserved_connections',current_setting('reserved_connections')::int+current_setting('superuser_reserved_connections')::int),
    'extensions',jsonb_build_object(
        'cron',EXISTS (SELECT FROM pg_extension WHERE extname='pg_cron'),
        'net',EXISTS (SELECT FROM pg_extension WHERE extname='pg_net'),
        'pglogical',EXISTS (SELECT FROM pg_extension WHERE extname='pglogical'))
) AS preflight
FROM history CROSS JOIN sizes CROSS JOIN actor CROSS JOIN slots;
COMMIT;
