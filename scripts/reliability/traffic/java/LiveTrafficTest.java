package com.oneul.shareroom.auth;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

/** No target URL or credentials. Use the same test sources on both pinned builds. */
@TestPropertySource(properties = {
        "spring.datasource.hikari.data-source-properties[socketFactory]=com.oneul.shareroom.auth.CountingSockets"
})
class LiveTrafficTest extends ServiceReliabilityTest {
    private final boolean live = switch (System.getenv().getOrDefault("SR_VARIANT", "")) {
        case "before" -> false;
        case "after" -> true;
        default -> throw new IllegalArgumentException("Choose before or after");
    };
    private FixtureApi api;
    private final List<FixtureApi.Session> users = new ArrayList<>();
    private final String[] tokens = new String[100];
    private final Feed[] feeds = new Feed[100];
    private final long[] latest = new long[100];
    private final String[] unseen = new String[100];
    private final long[] sent = new long[50];
    private final List<Long> apiTimes = new CopyOnWriteArrayList<>();
    private final List<Long> saveTimes = new CopyOnWriteArrayList<>();
    private final List<Long> delivery = new CopyOnWriteArrayList<>();
    private final LongAdder body = new LongAdder(), headers = new LongAdder(), frames = new LongAdder();
    private static final String BADGE="/api/inbox/unread-count";
    private final boolean profileEntry = "true".equals(System.getenv("SR_ENTRY_TIMINGS"));
    private final Map<String,List<Long>> entryTimes = new ConcurrentHashMap<>();
    private volatile boolean entering;

    private String room(int i) { return "/api/friends/"+key("live-pair",i/2)+"/chat"; }

    // Both loopback labs start with the same 50 friend pairs and message history.
    static void seedChats(ServiceReliabilityTest fixture) {
        var db = fixture.db;
        fixture.tx.execute(status -> fixture.seed(Instant.parse("2026-12-25T00:00:00Z"),0,7));
        db.update("""
                INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name,created_at)
                SELECT synthetic.key('user',n),issuer,'load-'||n,'synthetic '||n,anchor-interval '7 days'
                FROM synthetic.run,generate_series(101,200) n
                """);
        db.update("""
                INSERT INTO personal_tasks(id,owner_id,title,created_at)
                SELECT synthetic.key('dau-task',n*100+k),synthetic.key('user',n),'오늘 일정 '||k,anchor-k*interval '1 hour'
                FROM synthetic.run,generate_series(101,200) n,generate_series(1,12) k
                """);
        db.update("""
                INSERT INTO friendships(id,sender,recipient,created_at,accepted_at)
                SELECT synthetic.key('live-pair',n),synthetic.key('user',101+2*n),synthetic.key('user',102+2*n),
                       now()-interval '2 days',now()-interval '1 day' FROM generate_series(0,49) n
                """);
        db.update("""
                INSERT INTO friend_chat_messages(id,friendship_id,author_id,body,created_at)
                SELECT synthetic.key('live-sample',n*100+k),synthetic.key('live-pair',n),
                       synthetic.key('user',101+2*n+(k%2)), '오늘 회의 자료 '||k||'번을 확인해 주세요.',
                       timestamp '2026-12-25 00:00:00'+k*interval '1 second'
                FROM generate_series(0,49) n, generate_series(1,35) k ORDER BY n,k
                """);
        db.execute("ANALYZE");
    }

    @Override @Test
    void verifySyntheticWorkload() throws Exception {
        assertThat(DB.getHost()).isIn("localhost","127.0.0.1");
        assertThat(db.queryForObject("SELECT current_database()",String.class)).isEqualTo("oneul_synthetic");
        assertThat(provider.origin()).startsWith("http://127.0.0.1:");
        if (profileEntry) {
            assertThat(live).as("Both builds require the #283 live protocol").isTrue();
            assertThat(System.getenv("SHAREROOM_RELIABILITY")).isEqualTo("streams");
            db.execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements");
        }
        seedChats(this);
        try (var fixture = new FixtureApi(port,json,provider)) {
            api=fixture;
            for(int i=0;i<100;i++) {
                var session=api.login(101+i);
                assertThat(session.owner).isEqualTo(key("user",101+i));
                users.add(session);
            }
            System.out.println("CLIENTS 100");
            for(int i=0;i<10;i++) {
                read(i,room(i)); read(i,"/api/friends"); read(i,BADGE); read(i,"/api/today/live-stages");
            }
            for (int count:List.of(10,30,50,100)) {
                try {
                    entry(count,i->{
                        read(i,"/api/me");
                        read(i,"/api/today?pagedUnplanned=true");
                        read(i,"/api/planner/tasks");
                        latest[i]=read(i,room(i)).get("items").get(0).get("sequence").asLong();
                        if(live) {
                            feeds[i]=new Feed(i);
                            feeds[i].open();
                            assertThat(read(i,room(i)+"?after="+latest[i]).get("items").size()).isZero();
                            authorize(i);
                        }
                    });
                    for(int run=1;run<=3;run++) {
                        int round=run;
                        measure(count,"friends",run,i->read(i,"/api/friends"));
                        measure(count,"stages",run,i->read(i,"/api/today/live-stages"));
                        measure(count,"badge",run,i->read(i,BADGE));
                        measure(count,"history",run,i-> {
                            var page=read(i,room(i));
                            assertThat(page.get("items").size()).isEqualTo(30);
                            latest[i]=page.get("items").get(0).get("sequence").asLong();
                        });
                        measure(count,"empty",run,i->assertThat(read(i,room(i)+"?after="+latest[i]).get("items").size()).isZero());
                        var barrier = new CyclicBarrier(count);
                        measure(count,"busy",run,i->burst(count,round,i,barrier));
                    }
                    if (count == 100) {
                        if (live) {
                            // Uniformly stratified offsets within the automatic timer's 1s window.
                            for (int run=1; run<=3; run++) {
                                measure(count,"timedFriends",run,i -> { Thread.sleep(10L*i); read(i,"/api/friends"); });
                                measure(count,"timedBadge",run,i -> { Thread.sleep(10L*i); read(i,BADGE); });
                                measure(count,"timedStages",run,i -> { Thread.sleep(10L*i); read(i,"/api/today/live-stages"); });
                            }
                        }
                        // All 100 remain connected. Pairs start 50ms apart, then alternate every 2.5s.
                        var pairs = new CyclicBarrier[50];
                        Arrays.setAll(pairs, k -> new CyclicBarrier(2));
                        measure(count,"spread",1,i -> {
                            Thread.sleep(i/2*50L);
                            burst(count,4,i,pairs[i/2]);
                        });
                        measure(count,"renew",1,i -> read(i,"/api/csrf"));
                        if (live) {
                            for(int i=0;i<count;i++)feeds[i].close();
                            measure(count,"rejoin",1,i -> {
                                feeds[i] = new Feed(i);
                                feeds[i].open();
                                assertThat(read(i,room(i)+"?after="+latest[i]).get("items").size()).isZero();
                            });
                        }
                    }
                } finally {
                    for(int i=0;i<count;i++)if(feeds[i]!=null)feeds[i].close();
                }
            }
        }
        if (live) storage();
    }

    // A day's extra message and retry records. No user accounts or real backup jobs are involved.
    private void storage() {
        String tables = """
                SELECT sum(pg_total_relation_size(relid)) FROM pg_stat_user_tables
                WHERE relname IN ('friend_chat_messages','write_requests','interaction_inbox')
                """;
        long before = db.queryForObject(tables,Long.class);
        for (int chunk=0;chunk<36;chunk++) {
            assertThat(db.update("""
                WITH posted AS (
                    INSERT INTO friend_chat_messages(id,friendship_id,author_id,body,created_at)
                    SELECT gen_random_uuid(),synthetic.key('live-pair',(n%100)/2),synthetic.key('user',101+n%100),
                        repeat('글',12)||'body',now() FROM generate_series(0,399) n
                    RETURNING author_id,id
                )
                INSERT INTO write_requests(actor_id,operation,request_key,request_hash,result_resource_ids)
                SELECT author_id,'postFriendChat',gen_random_uuid(),sha256(uuid_send(id)),jsonb_build_array(id) FROM posted
                """)).isEqualTo(400);
        }
        long after = db.queryForObject(tables,Long.class);
        System.out.println("GROWTH "+(after-before));
        // Only immutable fields present in COPY. Delimiters, actor operation, timestamps and
        // binary prefix are excluded, so this is a lower bound for a 4,097-row full fallback.
        long minimum = db.queryForObject("""
                SELECT sum(octet_length(actor_id::text) + octet_length(request_key::text)
                    + octet_length(encode(request_hash,'hex')) + octet_length(result_resource_ids->>0))
                FROM (SELECT * FROM write_requests WHERE operation='postFriendChat' LIMIT 4097) q
                """,Long.class);
        assertThat(minimum).isEqualTo(4097L*172);
        System.out.println("FALLBACK "+minimum);
    }

    private void burst(int count,int round,int i,CyclicBarrier barrier) throws Exception {
        barrier.await(20,TimeUnit.SECONDS);
        long start = System.nanoTime();
        for (int k=0;k<8;k++) {
            if(round==4)TimeUnit.NANOSECONDS.sleep(Math.max(0,start+k*2_500_000_000L-System.nanoTime()));
            boolean mine=(i%2==k%2);
            var text="메시지 "+count+"-"+round+"-"+k+" 확인했습니다.";
            if(mine) {
                sent[i/2]=System.nanoTime();
                write(i,room(i),key("dau-"+count+"-"+round,k*100+i),"{\"body\":\""+text+"\"}");
            }
            barrier.await(20,TimeUnit.SECONDS);
            JsonNode row;
            if(live) {
                var arrived=feeds[i].next();
                row=arrived.row;
                if(!mine)delivery.add(arrived.at-sent[i/2]);
            } else {
                var items=read(i,room(i)+"?after="+latest[i]).get("items");
                assertThat(items.size()).isOne();
                row=items.get(0);
                // Best case with immediate polling, excludes real 2.4–24s wait.
                if(!mine)delivery.add(System.nanoTime()-sent[i/2]);
            }
            assertThat(row.get("body").asString()).isEqualTo(text);
            assertThat(row.get("mine").asBoolean()).isEqualTo(mine);
            assertThat(row.get("sequence").asLong()).isGreaterThan(latest[i]);
            latest[i]=row.get("sequence").asLong();
            if(!mine)unseen[i]=row.get("id").asString();
            if(!mine && (!live || k/2%2==1)) {
                write(i,"/api/interactions/read-chat/"+unseen[i],null,null);
                if (!live) read(i,BADGE);
            }
            barrier.await(20,TimeUnit.SECONDS);
        }
    }

    private void authorize(int i) throws Exception {
        var csrf=read(i,"/api/csrf");
        tokens[i]=csrf.get("token").asString();
        if(!live || !csrf.has("viewer"))
            assertThat(read(i,"/api/me").get("id").asString()).isEqualTo(users.get(i).owner.toString());
        else assertThat(csrf.get("viewer").asString()).isEqualTo(users.get(i).owner.toString());
    }
    private void write(int i,String path,UUID id,String text) throws Exception {
        if(!live)authorize(i);
        var builder=users.get(i).authenticated(path).header("X-CSRF-TOKEN",tokens[i]);
        if(live)builder.header("X-Expected-Account",users.get(i).owner.toString());
        if(live && id==null)builder.header("X-Inbox-Count","1");
        if(id!=null)builder.header("Idempotency-Key",id.toString()).header("Content-Type","application/json");
        var req=builder.POST(text==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(text)).build();
        long start=System.nanoTime();
        var result=exchange(req,204);
        if(id!=null)saveTimes.add(System.nanoTime()-start);
        assertThat(result).isEmpty();
    }
    private JsonNode read(int i,String path) throws Exception {
        return json.readTree(exchange(users.get(i).authenticated(path).header("Accept-Encoding","gzip").build(),200));
    }
    private byte[] exchange(HttpRequest req,int status) throws Exception {
        long start=System.nanoTime();
        var res=api.client.send(req,HttpResponse.BodyHandlers.ofByteArray());
        long elapsed=System.nanoTime()-start;
        apiTimes.add(elapsed);
        if (entering) record(switch (req.uri().getPath()) {
            case "/api/me" -> "me";
            case "/api/today" -> "today";
            case "/api/planner/tasks" -> "tasks";
            case "/api/csrf" -> "csrf";
            default -> req.uri().getRawQuery()==null ? "history" : "delta";
        },elapsed);
        assertThat(res.statusCode()).as(req.method()+" "+status).isEqualTo(status);
        if (req.headers().firstValue("X-Inbox-Count").isPresent()) {
            assertThat(res.headers().firstValue("X-Inbox-Count").orElseThrow()).isEqualTo("0");
            assertThat(res.headers().firstValue("X-Inbox-Viewer")).isEqualTo(req.headers().firstValue("X-Expected-Account"));
        }
        res.headers().map().forEach((name,values)->values.forEach(value->headers.add(name.length()+value.length()+4L)));
        body.add(res.body().length);
        if(res.headers().firstValue("content-encoding").orElse("").equals("gzip"))
            try(var stream=new GZIPInputStream(new ByteArrayInputStream(res.body()))){ return stream.readAllBytes(); }
        return res.body();
    }

    record Received(long at,JsonNode row) {}
    final class Feed implements WebSocket.Listener {
        final int i;
        final StringBuilder buffer=new StringBuilder();
        final BlockingQueue<Received> inbox=new ArrayBlockingQueue<>(20);
        final CompletableFuture<Void> ready=new CompletableFuture<>();
        WebSocket ws;
        Feed(int i){this.i=i;}
        void open() throws Exception {
            long started=System.nanoTime();
            var cookie=users.get(i).authenticated(room(i)).build().headers().firstValue("Cookie").orElseThrow();
            ws=api.client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(10))
                    .header("Origin","http://localhost:5174").header("Cookie",cookie)
                    .buildAsync(URI.create("ws://127.0.0.1:"+port+room(i)+"/live"),this).get(15,TimeUnit.SECONDS);
            ready.get(10,TimeUnit.SECONDS);
            if(entering) record("socket",System.nanoTime()-started);
        }
        @Override public CompletionStage<?> onText(WebSocket socket,CharSequence part,boolean last){
            buffer.append(part);
            if(last) {
                String s=buffer.toString();
                buffer.setLength(0);
                frames.add(s.getBytes(StandardCharsets.UTF_8).length);
                if(!s.equals(".")) {
                    var node=json.readTree(s);
                    String type=node.path("type").asString();
                    if(type.equals("ready")){
                        if(!users.get(i).owner.toString().equals(node.path("viewer").asString()))
                            ready.completeExceptionally(new AssertionError("Wrong viewer"));
                        else ready.complete(null);
                    }
                    if(type.equals("message"))inbox.add(new Received(System.nanoTime(),node.get("message")));
                }
            }
            socket.request(1);
            return null;
        }
        Received next() throws Exception {
            return Objects.requireNonNull(inbox.poll(10,TimeUnit.SECONDS),"Delivery missing");
        }
        void close(){ if(ws!=null)ws.abort(); }
    }
    interface Action {void execute(int i) throws Exception;}
    private void record(String key,long elapsed) {
        entryTimes.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>()).add(elapsed);
    }

    // Measurements outside the DAU byte window. No IDs, SQL text or per-user logs.
    private void entry(int count, Action action) throws Exception {
        if (!profileEntry) {
            measure(count,"entry",0,action);
            return;
        }
        var pool = db.getDataSource().unwrap(com.zaxxer.hikari.HikariDataSource.class);
        assertThat(pool.getMaximumPoolSize()).isEqualTo(4);
        var state = pool.getHikariPoolMXBean();
        var waiters = new AtomicInteger();
        var active = new AtomicInteger();
        entryTimes.clear();
        db.execute("SELECT pg_stat_statements_reset()");
        entering = true;
        try(var sampler = Executors.newSingleThreadScheduledExecutor()) {
            sampler.scheduleAtFixedRate(() -> {
                waiters.accumulateAndGet(state.getThreadsAwaitingConnection(), Math::max);
                active.accumulateAndGet(state.getActiveConnections(), Math::max);
            },0,10,TimeUnit.MILLISECONDS);
            measure(count,"entry",0,i -> {
                long start=System.nanoTime();
                action.execute(i);
                record("whole", System.nanoTime()-start);
            });
        } finally { entering=false; }
        assertThat(entryTimes).hasSize(8);
        Map<String,Object> out = new TreeMap<>();
        out.put("count", count);
        out.put("active", active.get()); out.put("waiters", waiters.get());
        entryTimes.forEach((name,times) -> {
            assertThat(times).hasSize(count);
            out.put(name+"95us",centile(times,95));
        });
        out.put("db",db.queryForMap("""
                SELECT sum(calls)::bigint calls, sum(rows)::bigint rows,
                    sum(shared_blks_hit)::bigint hits, sum(shared_blks_read)::bigint reads,
                    round(sum(total_exec_time)*1000)::bigint execus,
                    coalesce(sum(calls) FILTER (WHERE query ILIKE 'SELECT%spring_session%'),0)::bigint sessionreads,
                    coalesce(sum(calls) FILTER (WHERE query ILIKE 'UPDATE%spring_session%'),0)::bigint sessionwrites,
                    coalesce(sum(shared_blks_hit) FILTER (WHERE query ILIKE '%friend_chat_messages%'),0)::bigint chathits,
                    coalesce(sum(shared_blks_hit) FILTER (WHERE query ILIKE '%personal_tasks%'),0)::bigint taskhits,
                    coalesce(sum(shared_blks_hit) FILTER (WHERE query ILIKE '%spring_session%'),0)::bigint sessionhits,
                    coalesce(sum(calls) FILTER (WHERE query ILIKE 'SET %' OR query ILIKE 'SHOW %'),0)::bigint settings,
                    coalesce(sum(calls) FILTER (WHERE query ILIKE '%spring_session%'),0)::bigint sessions
                FROM pg_stat_statements WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database())
                  AND query NOT ILIKE '%pg_stat_statements%'
                """));
        System.out.println("ADMISSION "+json.writeValueAsString(out));
    }
    private static long centile(List<Long> samples,int pct){
        if(samples.isEmpty())return 0;
        return samples.stream().sorted().toList().get((samples.size()*pct+99)/100-1)/1000;
    }
    private void measure(int count,String phase,int run,Action action)throws Exception{
        CountingSockets.sent.reset(); CountingSockets.received.reset();
        apiTimes.clear(); delivery.clear();saveTimes.clear();body.reset();headers.reset();frames.reset();
        try(var exec=Executors.newVirtualThreadPerTaskExecutor()){
            var start=new CyclicBarrier(count);
            var jobs=new ArrayList<Future<?>>();
            for(int i=0;i<count;i++){
                int slot=i;
                jobs.add(exec.submit(()->{start.await(10,TimeUnit.SECONDS);action.execute(slot);return null;}));
            }
            for(var job:jobs)job.get(100,TimeUnit.SECONDS);
        }
        var result=new LinkedHashMap<String,Object>();
        result.put("count",count);result.put("phase",phase);result.put("run",run);
        result.put("http",apiTimes.size());result.put("messages",delivery.size());
        result.put("toDb",CountingSockets.sent.sum());result.put("fromDb",CountingSockets.received.sum());
        result.put("body",body.sum());result.put("responseFields",headers.sum());result.put("ws",frames.sum());
        result.put("api95us",centile(apiTimes,95));result.put("save95us",centile(saveTimes,95));
        result.put("delivery95us",centile(delivery,95));result.put("delivery99us",centile(delivery,99));
        System.out.println("DAU "+json.writeValueAsString(result));
    }
}
