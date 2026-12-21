package com.oneul.shareroom.auth;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import static com.oneul.shareroom.auth.ServiceReliabilityTest.key;
import static org.assertj.core.api.Assertions.assertThat;

/** Measure the current 30-day cleanup rules without inventing a write-key retention policy. */
final class RetentionComparison {
    static void run(JdbcTemplate db, TransactionTemplate tx, FixtureApi api, int days) throws Exception {
        var user = api.login(501);
        var request = key("retry",1);
        String body = "{\"title\":\"late retry\",\"memo\":null,\"plannedDate\":null,\"dueAt\":null}";
        String path="/api/planner/tasks";
        var first = user.exchange("new","POST",path,request,body,201);
        db.update("UPDATE write_requests SET created_at=now()-?*interval '1 day' WHERE request_key=?",days,request);
        assertThat(user.exchange("replay","POST",path,request,body,200)).isEqualTo(first);
        // Additional history is scoped to this experiment, outside the base profile.
        tx.executeWithoutResult(status -> {
            db.update("""
                    INSERT INTO write_requests(actor_id, operation, request_key, request_hash, result_resource_ids,created_at)
                    SELECT owner_id,'fixture',id,sha256(uuid_send(id)),jsonb_build_array(id), created_at
                    FROM personal_tasks WHERE title='plan 1'
                    """);
            db.update("""
                    INSERT INTO ai_jobs(id,owner_id,kind,input,status,created_at)
                    SELECT synthetic.key('old',n),synthetic.key('user',n),'PERSONAL_PLAN',NULL,'CANCELED',
                           anchor-(n%days)*interval '1 day'
                    FROM synthetic.person,synthetic.run
                    """);
            db.update("""
                    UPDATE interaction_inbox i SET happened_at=anchor-days*interval '1 day'
                    FROM synthetic.run,synthetic.person WHERE i.account_id=synthetic.key('user',n) AND n%2=0
                    """);
            for (String table : List.of("write_requests","ai_jobs","file_assets","interaction_inbox")) {
                db.execute("ANALYZE "+table);
                String ts=table.equals("interaction_inbox")?"happened_at":"created_at";
                String expired=ts+"<=now()-interval '30 days'";
                System.out.println("RETENTION "+table+" "+api.json.writeValueAsString(db.queryForMap(
                        "SELECT count(*) AS rows, count(*) FILTER(WHERE "+expired+") AS old, pg_table_size('"
                        +table+"') AS bytes,pg_indexes_size('"+table+"') AS indexes FROM "+table)));
                if (table.equals("ai_jobs")||table.equals("interaction_inbox")) {
                    var plan=db.queryForList("EXPLAIN (ANALYZE,BUFFERS,TIMING OFF) DELETE FROM "+table+" WHERE "+expired,
                            String.class);
                    System.out.println("PLAN cleanup="+table+"\n"+String.join("\n",plan)+"\nENDPLAN");
                    assertThat(db.queryForObject("SELECT count(*) FROM "+table+" WHERE "+expired,Integer.class)).isZero();
                }
            }
            status.setRollbackOnly();
        });
        assertThat(user.exchange("afterRollback","POST",path,request,body,200)).isEqualTo(first);
        assertThat(db.queryForObject("SELECT count(*) FROM personal_tasks WHERE title='late retry'",Integer.class)).isOne();
        System.out.printf("LATE_RETRY ageDays=%d retainedKey=true duplicates=0 cleanupRolledBack=true%n",days);
    }
}
