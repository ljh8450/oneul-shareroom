-- A read-only release contract for the application's actual runtime role.
-- A missing object or privilege must yield false. A query error also blocks promotion.
WITH required(since, relation_name, permissions) AS (
    VALUES
    (46,'spring_session','SELECT INSERT UPDATE DELETE'),
    (46,'spring_session_attributes','SELECT INSERT UPDATE DELETE'),
    (46,'accounts','SELECT UPDATE'),
    (46,'account_deletion_ledger','SELECT'),
    (46,'ai_team_roster_epochs','SELECT INSERT UPDATE'),
    (46,'ai_jobs','SELECT UPDATE'),
    (46,'teams','SELECT UPDATE'),
    (46,'memberships','SELECT'),
    (46,'friendships','SELECT INSERT UPDATE'),
    (46,'friend_chat_messages','SELECT'),
    (46,'invitations','SELECT'),
    (46,'team_cheers','SELECT INSERT'),
    (46,'write_requests','SELECT INSERT'),
    (46,'push_subscriptions','SELECT UPDATE'),
    (46,'interaction_inbox','SELECT INSERT UPDATE DELETE'),
    (46,'current_interactions','SELECT'),
    (46,'interaction_push','SELECT INSERT UPDATE DELETE'),
    (46,'api_traffic_totals','SELECT INSERT UPDATE'),
    (46,'service_active_totals','SELECT INSERT UPDATE'),
    (46,'service_retention_totals','SELECT INSERT UPDATE'),
    (47,'team_cheer_reactions','SELECT INSERT DELETE'),
    (50,'study_timers','SELECT INSERT UPDATE DELETE'),
    (50,'study_intervals','SELECT INSERT UPDATE DELETE'),
    (50,'study_shares','SELECT INSERT UPDATE DELETE'),
    (51,'community_posts','SELECT INSERT UPDATE DELETE'),
    (51,'community_applications','SELECT INSERT UPDATE DELETE'),
    (51,'community_flags','SELECT INSERT UPDATE DELETE'),
    (51,'community_blocks','SELECT INSERT UPDATE DELETE'),
    (52,'study_goals','SELECT INSERT UPDATE DELETE')
), triggers(since, relation_name, trigger_name, function_name) AS (
    VALUES
    (46,'push_subscriptions','active_push_owner','enforce_active_data_owner'),
    (46,'memberships','active_membership_owner','enforce_active_data_owner'),
    (46,'memberships','ai_member_change','invalidate_recordings'),
    (46,'interaction_inbox','interaction_delivery','queue_interaction_push'),
    (46,'team_cheers','notify_cheer','notify_interaction'),
    (46,'friend_chat_messages','notify_friend_chat','notify_interaction'),
    (46,'team_chat_messages','notify_team_chat','notify_interaction'),
    (46,'meeting_chat_messages','notify_meeting_chat','notify_interaction'),
    (48,'friendships','notify_friendship','notify_friendship_change'),
    (50,'friendships','friendship_study_revoke','revoke_study_shares'),
    (50,'accounts','account_study_records','clear_study_records'),
    -- Account erasure also depends on deleting friendships to cascade both grant directions.
    (50,'accounts','account_private_chats','clear_private_chats'),
    (51,'accounts','erase_account_community','erase_community'),
    (51,'memberships','end_leader_recruitment','close_leader_recruitment'),
    (52,'accounts','erase_account_study_goal','erase_study_goal')
), checks AS (
    SELECT since, relation_name || '.' || permission AS name,
           coalesce(has_table_privilege(c.oid,permission),false)
               AND c.oid=to_regclass(relation_name) AS ok
    FROM required
    CROSS JOIN LATERAL unnest(string_to_array(permissions,' ')) AS p(permission)
    LEFT JOIN pg_class c ON c.relnamespace=current_schema()::regnamespace AND c.relname=relation_name
    UNION ALL
    SELECT since, trigger_name, EXISTS (
        SELECT FROM pg_trigger t JOIN pg_proc f ON f.oid=t.tgfoid
        WHERE t.tgrelid=to_regclass(relation_name) AND t.tgname=trigger_name
          AND t.tgenabled IN ('O','A') AND NOT t.tgisinternal
          AND f.pronamespace=current_schema()::regnamespace AND f.proname=function_name
          AND has_function_privilege(f.oid,'EXECUTE')
    ) FROM triggers
    UNION ALL
    SELECT 51, rel || '.task_id', EXISTS (
        SELECT FROM pg_attribute
        WHERE attrelid=to_regclass(rel) AND attname='task_id' AND NOT attisdropped
          AND atttypid='uuid'::regtype AND NOT attnotnull
    ) FROM unnest(ARRAY['study_intervals','study_timers']) rel
    UNION ALL
    SELECT 51, 'presenter_index', EXISTS (
        SELECT FROM pg_index WHERE indexrelid=to_regclass('meeting_media_presenter_idx')
          AND indrelid=to_regclass('meeting_media_peers') AND indisvalid AND indisunique
    ) AND to_regclass('meeting_media_screen_idx') IS NULL
    UNION ALL
    SELECT 48,'friendship_view', coalesce(
        pg_get_viewdef(to_regclass('current_interactions')) LIKE '%FRIEND_REQUEST%'
        AND pg_get_viewdef(to_regclass('current_interactions')) LIKE '%FRIEND_ACCEPTED%',false)
    UNION ALL
    SELECT 48,'friendship_constraint', EXISTS (
        SELECT FROM pg_constraint c WHERE c.conrelid=to_regclass('interaction_inbox')
          AND c.conname='interaction_inbox_kind_check' AND c.convalidated
          AND pg_get_constraintdef(c.oid) LIKE '%FRIEND_REQUEST%'
          AND pg_get_constraintdef(c.oid) LIKE '%FRIEND_ACCEPTED%'
    )
)
SELECT current_schema() AS schema_name,
       bool_and(ok IS TRUE) FILTER (WHERE since<=46) AS base_46,
       bool_and(ok IS TRUE) FILTER (WHERE since<=47) AS reactions_47,
       bool_and(ok IS TRUE) FILTER (WHERE since<=48) AS notifications_48,
       bool_and(ok IS TRUE) FILTER (WHERE since<=50) AS study_50,
       bool_and(ok IS TRUE) FILTER (WHERE since<=51) AS books_51,
       bool_and(ok IS TRUE) AS goals_52,
       coalesce(string_agg(name,', ' ORDER BY name) FILTER (WHERE ok IS NOT TRUE),'') AS missing
FROM checks;
