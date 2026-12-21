package com.oneul.shareroom.auth;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.oneul.shareroom.auth.ServiceReliabilityTest.key;
import static org.assertj.core.api.Assertions.assertThat;

/** Same owner, 1,000 unread messages, only the number of conversations changes. */
final class ReliabilityInbox {
    static void compare(JdbcTemplate db, FixtureApi api) throws Exception {
        var viewer = api.login(501); // no team and no other friendship
        for (int rooms : List.of(1,10,100)) {
            db.update("""
                    INSERT INTO friendships(id,sender,recipient,created_at,accepted_at)
                    SELECT synthetic.key('shape',?+n),synthetic.key('user',600+n),?,now()-interval '1 day',now()
                    FROM generate_series(1,?) n
                    """,rooms*100,viewer.owner,rooms);
            db.update("""
                    INSERT INTO friend_chat_messages(id,friendship_id,author_id,body,created_at)
                    SELECT synthetic.key('shapeMsg',?+n),synthetic.key('shape',?+1+n%?),
                           synthetic.key('user',601+n%?),'fixture',now()
                    FROM generate_series(0,999) n ORDER BY n
                    """,rooms*1000,rooms*100,rooms,rooms);
            assertThat(db.update("""
                    UPDATE interaction_inbox SET happened_at=date_trunc('day',now())
                    WHERE account_id=? AND kind='FRIEND' AND read_at IS NULL
                    """,viewer.owner)).isEqualTo(rooms);
            db.execute("ANALYZE interaction_inbox");
            long[] times = new long[100];
            int bytes=0, changes=0;
            List<UUID> order=List.of();
            for (int i=-5;i<times.length;i++) {
                long start = System.nanoTime();
                byte[] raw = viewer.send("inbox","GET","/api/interactions",null,null,null,200);
                if (i>=0) times[i]=System.nanoTime()-start;
                var items = api.json.readTree(raw).get("items");
                var ids = new ArrayList<UUID>();
                var events = new HashSet<UUID>();
                for (var item : items) {
                    assertThat(item.get("unread").asBoolean()).isTrue();
                    ids.add(UUID.fromString(item.get("scopeId").asString()));
                    events.add(UUID.fromString(item.get("eventId").asString()));
                }
                assertThat(ids).hasSize(rooms).doesNotHaveDuplicates();
                assertThat(events).hasSize(rooms);
                for (int n=0;n<rooms;n++)
                    assertThat(events).contains(key("shapeMsg",rooms*1000+1000-rooms+n));
                if (!order.isEmpty() && !ids.equals(order)) changes++;
                order=ids;
                bytes=raw.length;
            }
            Arrays.sort(times);
            var plan=db.queryForList("""
                    EXPLAIN (ANALYZE, BUFFERS, TIMING OFF)
                    SELECT id,event_id,kind,scope_id,team_id,label,happened_at,read_at
                    FROM current_interactions WHERE account_id=? ORDER BY happened_at DESC
                    """,String.class,viewer.owner);
            System.out.printf(Locale.ROOT,"INBOX rooms=%d unread=%d samples=%d bytes=%d p95ms=%.3f orderChanges=%d%n",
                    rooms,rooms,times.length,bytes,times[94]/1e6,changes);
            System.out.println("PLAN shape="+rooms+"\n"+String.join("\n",plan)+"\nENDPLAN");
            // A read receipt updates only read_at. Equal-time conversations must not jump on refresh.
            var items = viewer.get("inbox","/api/interactions").get("items");
            int marked=0;
            for (var item:items) {
                if (marked++%2==0)
                    viewer.exchange("read","POST","/api/interactions/read-chat/"+item.get("eventId").asString(),null,null,204);
            }
            var refreshed=new ArrayList<UUID>();
            int unread=0;
            for (var item:viewer.get("inbox","/api/interactions").get("items")) {
                refreshed.add(UUID.fromString(item.get("scopeId").asString()));
                if(item.get("unread").asBoolean()) unread++;
            }
            assertThat(unread).isEqualTo(rooms/2);
            System.out.printf("INBOX_READ rooms=%d unread=%d stable=%s%n",rooms,unread,refreshed.equals(order));
            var revoked = order.getFirst();
            viewer.exchange("disconnect","DELETE","/api/friends/"+revoked+"?accepted=true",null,null,204);
            var after = viewer.get("inbox","/api/interactions").get("items");
            assertThat(after.size()).isEqualTo(rooms-1);
            for (var item:after) assertThat(item.get("scopeId").asString()).isNotEqualTo(revoked.toString());
            assertThat(db.update("""
                    UPDATE friendships SET ended_at=now() WHERE recipient=? AND ended_at IS NULL
                    """,viewer.owner)).isEqualTo(rooms-1);
            assertThat(viewer.get("inbox","/api/interactions").get("items").size()).isZero();
        }
    }
}
