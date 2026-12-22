package com.oneul.shareroom.auth;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class UsageObservationTest {
    @Container
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17.12").withReuse(false);

    @Test
    void reportsOnlyCompleteSeoulDaysAndKeepsMissingValuesDistinct() throws Exception {
        Flyway.configure().dataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())
                .schemas("shareroom_pilot").load().migrate();
        try (Connection connection = DriverManager.getConnection(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())) {
            var db = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            db.execute("SET search_path TO shareroom_pilot");
            db.execute("SET TIME ZONE 'America/Los_Angeles'");
            db.execute("""
                    INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name)
                    SELECT gen_random_uuid(),'synthetic',i::text,'fixture' FROM generate_series(1,2) i;
                    INSERT INTO file_assets(id,root_id,version,owner_id,kind,name,content_type,content,size,created_at)
                    SELECT id,id,1,id,'ATTACHMENT','fixture','text/plain',decode('010203','hex'),3,now()
                    FROM accounts WHERE oidc_subject='1';
                    """);
            connection.setAutoCommit(false);
            // All synthetic boundaries use one PostgreSQL transaction clock.
            db.execute("""
                    WITH fixture(who,op,offset_seconds) AS (VALUES
                       ('1','startAiJob',-604801), ('1','startAiJob',-604800), ('1','retryAiJob',-604799),
                       ('1','startAiJob',0), ('1','postTeamChat',-2), ('1','postMeetingChat',-1),
                       ('2','postFriendChat',-2), ('1','uploadFile',-2))
                    INSERT INTO write_requests(actor_id,operation,request_key,request_hash,result_resource_ids,created_at)
                    SELECT id,op,gen_random_uuid(),decode(repeat('00',32),'hex'),jsonb_build_array(id),
                           date_trunc('day',now(),'Asia/Seoul') + offset_seconds * interval '1 second'
                    FROM accounts JOIN fixture ON oidc_subject=who;
                    INSERT INTO file_assets(id,root_id,source_file_id,version,owner_id,kind,name,content_type,content,size,created_at)
                    SELECT gen_random_uuid(),id,id,2,owner_id,kind,name,content_type,decode('0405','hex'),2,now()
                    FROM file_assets WHERE version=1;
                    INSERT INTO write_requests(actor_id,operation,request_key,request_hash,result_resource_ids,created_at)
                    SELECT owner_id,'replaceFileVersion',gen_random_uuid(),decode(repeat('00',32),'hex'),
                           jsonb_build_array(id),date_trunc('day',now(),'Asia/Seoul')-interval '1 second'
                    FROM file_assets WHERE version=2;
                    INSERT INTO friendships(id,sender,recipient,created_at,accepted_at)
                    SELECT gen_random_uuid(),a.id,b.id,now()-interval '2 days',now()-interval '2 days'
                    FROM accounts a CROSS JOIN accounts b WHERE a.oidc_subject='2' AND b.oidc_subject='1';
                    INSERT INTO friend_chat_messages(id,friendship_id,author_id,body,created_at)
                    SELECT sender,id,sender,'fixture',now()-interval '1 day' FROM friendships;
                    INSERT INTO chat_attachments(file_id,friend_message_id,file_name,content_type,payload)
                    SELECT gen_random_uuid(),id,'fixture','text/plain',decode('01020304','hex') FROM friend_chat_messages;
                    UPDATE interaction_inbox SET happened_at=now()-interval '24 hours';
                    INSERT INTO ai_api_days VALUES ((now() AT TIME ZONE 'Asia/Seoul')::date - 1,3);
                    INSERT INTO ai_api_features SELECT usage_day,'test','GENERATION',2 FROM ai_api_days;
                    INSERT INTO ai_call_attempts(id,usage_day,attempted_at,feature,operation,model,succeeded,input_tokens,output_tokens)
                    SELECT gen_random_uuid(),usage_day,now()-interval '24 hours','test','GENERATION','fixture',true,10,0
                    FROM ai_api_days;
                    INSERT INTO ai_call_attempts(id,usage_day,attempted_at,feature,operation,model)
                    SELECT gen_random_uuid(),usage_day,now()-interval '24 hours','test','GENERATION','fixture'
                    FROM ai_api_days;
                    INSERT INTO ai_api_features SELECT usage_day,'test','TRANSCRIPTION',1 FROM ai_api_days;
                    INSERT INTO ai_call_attempts(id,usage_day,attempted_at,feature,operation,model,succeeded,audio_seconds)
                    SELECT gen_random_uuid(),usage_day,now()-interval '24 hours','test','TRANSCRIPTION','fixture',true,1.25
                    FROM ai_api_days;
                    INSERT INTO interaction_inbox(account_id,kind,scope_id,event_id,happened_at)
                    SELECT id,'TEAM',gen_random_uuid(),gen_random_uuid(),now()-interval '24 hours'
                    FROM accounts WHERE oidc_subject='2';
                    """);
            LocalDate today = db.queryForObject("SELECT (now() AT TIME ZONE 'Asia/Seoul')::date",LocalDate.class);
            connection.commit();
            connection.setReadOnly(true);
            var rows = read(db,"distribution",today);
            assertThat(rows).hasSize(28);
            assertThat(rows.getFirst()).containsOnlyKeys("day","metric","samples","volume","p50","p95","peak");
            assertThat(rows.stream().filter(r -> count(r,"samples")==0)).hasSize(24).allSatisfy(row -> {
                assertThat(count(row,"volume")).isZero();
                assertThat(row.get("p95")).isNull();
            });
            check(rows,"ai_account_day",today.minusDays(7),1,2,2,2);
            check(rows,"chat_account_minute",today.minusDays(1),2,3,1,2);
            check(rows,"file_account_minute_bytes",today.minusDays(1),2,9,4,5);
            check(rows,"inbox_latest_recipient_minute",today.minusDays(1),2,2,1,1);
            var ai = read(db,"usage",today);
            assertThat(ai).hasSize(7);
            assertThat(ai.getFirst().get("tokens_out")).isNull();
            for (String field : List.of("attempts","ledger_calls","feature_calls"))
                assertThat(count(ai.getLast(),field)).isEqualTo(3);
            assertThat(count(ai.getLast(),"generations")).isEqualTo(2);
            assertThat(ai.getLast().get("seconds")).isEqualTo(1.25);
            for (String field : List.of("incomplete","unknown_outcome","transcriptions"))
                assertThat(count(ai.getLast(),field)).isOne();
            assertThat(count(ai.getLast(),"tokens_out")).isZero();
            assertThat(count(ai.getLast(),"tokens_in")).isEqualTo(10);
            var snapshot = read(db,"snapshot",today);
            assertThat(snapshot).hasSize(1);
            assertThat(snapshot.getFirst()).containsOnlyKeys("sampled_at","queued","running","active_connections",
                    "pending_device_rows","registered_devices");
            assertThat(count(snapshot.getFirst(),"active_connections")).isZero();
            connection.rollback();
            System.out.println("USAGE_WINDOW days=7 bins=28 empty=24 unknown=1 readOnly=true");
        }
    }

    private static List<Map<String,Object>> read(JdbcTemplate db,String name,LocalDate day) throws Exception {
        String query = Files.readString(Path.of("../ops/usage",name+".sql"));
        assertThat(query.chars().filter(c -> c==';').count()).isOne();
        assertThat(db.queryForObject("SHOW transaction_read_only",String.class)).isEqualTo("on");
        var rows = db.queryForList(query);
        if (name.equals("snapshot")) return rows;
        var pinned = db.queryForList(query.replace("statement_timestamp()", "timestamptz '" + day + " 00:00:00+09'"));
        if (day.equals(db.queryForObject("SELECT (statement_timestamp() AT TIME ZONE 'Asia/Seoul')::date",LocalDate.class)))
            assertThat(rows).isEqualTo(pinned);
        return pinned;
    }

    private static long count(Map<String,Object> row,String field) {
        return ((Number)row.get(field)).longValue();
    }

    private static void check(List<Map<String,Object>> rows,String name,LocalDate day,long n,long total,long median,long peak) {
        var row = rows.stream().filter(r -> name.equals(r.get("metric")) && day.toString().equals(r.get("day").toString()))
                .findFirst().orElseThrow();
        assertThat(count(row,"samples")).isEqualTo(n);
        assertThat(count(row,"volume")).isEqualTo(total);
        assertThat(count(row,"p50")).isEqualTo(median);
        assertThat(count(row,"p95")).isEqualTo(peak);
        assertThat(count(row,"peak")).isEqualTo(peak);
    }
}
