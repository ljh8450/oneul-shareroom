-- Run as the migration reader, with the same schema selected as the application.
-- The main migration directory deliberately has no V19. Different pilot histories
-- need an explicit comparison. Repeatable migrations have a null version.
WITH history AS (
    SELECT CASE WHEN version ~ '^[0-9]{1,9}$' THEN version::integer END AS v,
           version, success
    FROM flyway_schema_history
)
SELECT current_schema() AS schema_name, max(v) AS version,
       coalesce(bool_and(success) AND min(v)=1 AND count(version)=max(v)-1
                AND count(DISTINCT v)=count(version) AND count(*) FILTER (WHERE v=19)=0,false) AS main_history,
       count(*) FILTER (WHERE NOT success) AS failed
FROM history;
