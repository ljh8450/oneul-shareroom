package com.oneul.shareroom.auth;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.oneul.shareroom.auth.ServiceReliabilityTest.key;
import static org.assertj.core.api.Assertions.assertThat;

/** Real SSE over loopback and call signalling only. No microphone, media packets or TURN servers. */
final class ReliabilityStreams implements AutoCloseable {
    private static final String TEAM = "/api/teams/"+key("team",150);
    private static final String ROOM = TEAM+"/meetings/"+key("meeting",1510);
    private static final String MEDIA = ROOM+"/media-session";
    private final FixtureApi api;
    private final JdbcTemplate db;
    private final List<BufferedReader> streams = new ArrayList<>();
    private final Map<FixtureApi.Session,String> peers = new LinkedHashMap<>();
    private final ExecutorService readers = Executors.newVirtualThreadPerTaskExecutor();
    private final FixtureApi.Session leader;
    private final FixtureApi.Session revocable;

    @FunctionalInterface
    interface Batch { void run(String phase) throws Exception; }

    ReliabilityStreams(FixtureApi api, JdbcTemplate db) throws Exception {
        this.api=api;
        this.db=db;
        leader=api.login(51);
        revocable=api.login(100);
    }

    void compare(Batch workload) throws Exception {
        db.execute("CREATE EXTENSION pg_stat_statements");
        for (int width : List.of(0,5,20)) {
            addReaders(width);
            measure(workload);
        }
        for (int participants : List.of(2,5)) {
            while (peers.size()<participants) {
                var actor=api.login(56+peers.size());
                var state=actor.exchange("join","POST",MEDIA,key("join",peers.size()),null,200);
                peers.put(actor,state.get("selfId").asString());
            }
            measure(workload);
        }
        for (var entry:peers.entrySet())
            entry.getKey().exchange("leave","DELETE",MEDIA+"/"+entry.getValue(),null,null,204);
        assertThat(db.queryForObject("SELECT count(*) FROM active_meeting_media_peers",Integer.class)).isZero();
        leader.exchange("revoke","DELETE",TEAM+"/members/"+key("member",15050),null,null,204);
        leader.exchange("afterRevoke","POST",ROOM+"/chat",key("revoke",1),"{\"body\":\"after revoke\"}",201);
        readers.submit(() -> event(streams.getFirst(),"access-ended")).get(10,TimeUnit.SECONDS);
        revocable.exchange("access","GET",ROOM,null,null,404);
        System.out.println("STREAM_REVOKE received=access-ended access=404 activePeers=0");
    }

    private void addReaders(int target) throws Exception {
        List<Future<BufferedReader>> pending=new ArrayList<>();
        for (int i=streams.size();i<target;i++) {
            int n=i;
            pending.add(readers.submit(() -> {
                var actor=n==0?revocable:api.login(100-n);
                var result=api.client.send(actor.authenticated(ROOM+"/events")
                        .header("Accept","text/event-stream").build(),HttpResponse.BodyHandlers.ofInputStream());
                assertThat(result.statusCode()).isEqualTo(200);
                var reader=new BufferedReader(new InputStreamReader(result.body(),StandardCharsets.UTF_8));
                event(reader,"ready");
                return reader;
            }));
        }
        for (var item:pending) streams.add(item.get(20,TimeUnit.SECONDS));
    }

    private void measure(Batch workload) throws Exception {
        String name="streams-"+streams.size()+"-peers-"+peers.size();
        db.execute("SELECT pg_stat_statements_reset()");
        var lags=new ArrayList<Future<Long>>();
        try (var scheduler=Executors.newSingleThreadScheduledExecutor()) {
            var sync=scheduler.scheduleWithFixedDelay(() -> {
                try {
                    for (var entry : peers.entrySet()) {
                        var state=entry.getKey().exchange("sync","POST",MEDIA+"/"+entry.getValue()+"/sync",null,null,200);
                        assertThat(state.get("peers").size()).isEqualTo(peers.size());
                    }
                } catch (Exception e) { throw new CompletionException(e); }
            },0,3,TimeUnit.SECONDS);
            if (!streams.isEmpty()) {
                long start=System.nanoTime();
                leader.exchange("event","POST",ROOM+"/chat",key("sse",streams.size()*10+peers.size()),
                        "{\"body\":\"sample\"}",201);
                for (var reader : streams) lags.add(readers.submit(() -> {
                    if (reader==streams.getLast()) Thread.sleep(1200);
                    return event(reader,"change")-start;
                }));
            }
            workload.run(name);
            scheduler.shutdown();
            assertThat(scheduler.awaitTermination(15,TimeUnit.SECONDS)).isTrue();
            if (!sync.isCancelled()) sync.get();
        }
        var lagMs=new ArrayList<Double>();
        for (var lag:lags) lagMs.add(lag.get(10,TimeUnit.SECONDS)/1e6);
        var counts=db.queryForMap("""
                SELECT coalesce(sum(calls),0) AS statements,
                  coalesce(sum(calls) FILTER (WHERE query LIKE '%LEFT JOIN LATERAL%meeting_events%'),0) AS polls,
                  coalesce(sum(calls) FILTER (WHERE query ILIKE '%FROM teams%FOR UPDATE%'),0) AS lock_calls,
                  coalesce(sum(total_exec_time) FILTER (WHERE query ILIKE '%FROM teams%FOR UPDATE%'),0) AS lock_statement_ms
                FROM pg_stat_statements WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database())
                """);
        System.out.println("STREAM "+name+" "+api.json.writeValueAsString(counts)+" sentToReadMs="+lagMs);
    }

    private static long event(BufferedReader reader,String expected) throws Exception {
        String line;
        while ((line=reader.readLine())!=null) {
            if (!line.startsWith("event:")) continue;
            assertThat(line.substring(6).trim()).isEqualTo(expected);
            return System.nanoTime();
        }
        throw new AssertionError("SSE ended before "+expected);
    }

    @Override public void close() throws Exception {
        readers.shutdownNow();
        for (var reader:streams) reader.close();
        readers.close();
    }
}
