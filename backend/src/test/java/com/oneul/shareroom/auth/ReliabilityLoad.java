package com.oneul.shareroom.auth;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.LockSupport;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.oneul.shareroom.auth.ServiceReliabilityTest.DB;
import static com.oneul.shareroom.auth.ServiceReliabilityTest.SEED;
import static org.assertj.core.api.Assertions.assertThat;

/** Controlled loopback workload. One invocation = one new database and one independent run. */
final class ReliabilityLoad {
    private static final int SECOND = 1_000_000_000;
    private final String mode;
    private final BurstObservation observation;
    private final int rate;
    private final int clients;
    private final int measurement;
    private final SessionDeck deck;
    private final boolean hot;
    private final JdbcTemplate db;
    private final FixtureApi api;
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final AtomicInteger counter = new AtomicInteger();
    private final Map<Integer,List<Integer>> decks = new ConcurrentHashMap<>();

    ReliabilityLoad(String mode, JdbcTemplate db, FixtureApi api, BurstObservation observation) {
        this.db = db;
        this.api = api;
        this.mode = mode;
        this.observation = observation;
        var env = System.getenv();
        String focus = env.getOrDefault("SR_FOCUS","spread");
        assertThat(focus).isIn("spread","hot");
        hot = focus.equals("hot");
        clients = Integer.parseInt(env.getOrDefault("SR_SESSIONS","0"));
        assertThat(clients).isIn(0,5,20,50);
        deck = new SessionDeck(clients,hot);
        measurement = Integer.parseInt(env.getOrDefault("SR_SECONDS","600"));
        assertThat(measurement).isBetween(600,7200);
        if (env.containsKey("SR_SECONDS")) assertThat(mode).isEqualTo("steady");
        if (clients>0) {
            if (env.containsKey("SR_RATE")) throw new IllegalArgumentException("Set only SR_SESSIONS or SR_RATE");
            assertThat(mode).isIn("steady","soak");
        }
        rate = Integer.parseInt(env.getOrDefault("SR_RATE","30"));
        assertThat(rate).isIn(30,120,300);
        if (mode.equals("focused")) {
            assertThat(rate).isEqualTo(30);
            assertThat(hot).isFalse();
        }
        if (mode.equals("burst")) assertThat(rate).isLessThan(300);
    }

    void run() throws Exception {
        String revision=System.getenv().getOrDefault("SR_REVISION",System.getenv().getOrDefault("GITHUB_SHA","unknown"));
        if (!revision.matches("[a-f0-9]{40}|[a-f0-9]{64}|unknown"))
            throw new IllegalArgumentException("Expected a source revision hash");
        String variant = observation == BurstObservation.NONE ? "" : " observation=" + observation.name().toLowerCase(Locale.ROOT);
        System.out.printf("LOAD start=%s mode=%s focus=%s clients=%d startsPerMin=%d revision=%s%s%n",
                Instant.now(),mode,hot?"hot":"spread",clients,clients==0?rate:0,revision,variant);
        var journeys = new ServiceJourneys(db,api,hot,mode.equals("recovery"),deck.actors());
        try (var observer=DriverManager.getConnection(DB.getJdbcUrl(),DB.getUsername(),DB.getPassword())) {
            switch (mode) {
                case "sanity", "recovery" -> phase(journeys,observer,mode,0,0);
                case "streams" -> {
                    try (var streams=new ReliabilityStreams(api,db)) {
                        streams.compare(label -> phase(journeys,observer,label,0,0));
                    }
                }
                case "burst" -> {
                    phase(journeys,observer,"before",observation.flankSeconds(),rate);
                    if (observation.watchesSave()) journeys.watchNext(observation);
                    phase(journeys,observer,"burst",observation.eventSeconds(),observation.eventRate(rate));
                    journeys.verifyProbeConsumed();
                    phase(journeys,observer,"after",observation.flankSeconds(),rate);
                }
                case "steady","soak","focused" -> {
                    phase(journeys,observer,"warmup",120,rate);
                    int seconds=mode.equals("soak") ? 7200 : mode.equals("focused") ? 800 : measurement;
                    phase(journeys,observer,mode,seconds,rate);
                    for(int i=0;i<12;i++) {
                        sample(observer,"cooldown",i*10);
                        Thread.sleep(10_000);
                    }
                }
                default -> throw new IllegalArgumentException(mode);
            }
        } finally {
            System.out.println("BACKLOG " + api.json.writeValueAsString(db.queryForMap("""
                    SELECT (SELECT count(*) FROM ai_jobs WHERE status IN ('PENDING','RUNNING')) AS ai,
                           (SELECT count(*) FROM interaction_push WHERE pending) AS push_paused
                    """)));
        }
        journeys.verifyCommits();
    }

    private void phase(ServiceJourneys journeys, Connection observer, String label, int seconds, int perMinute)
            throws Exception {
        var stats = new Stats();
        api.observe = stats;
        var started = new AtomicInteger();
        var completed = new AtomicInteger();
        var laneTotals = new int[clients];
        var focused = new AtomicInteger();
        var inFlight = new ConcurrentHashMap<Integer,String>();
        var actions = new ConcurrentHashMap<String,AtomicInteger>();
        var missed = new AtomicInteger();
        var delayed = new AtomicInteger();
        int total = seconds==0 ? 100 : clients>0 ? 0 : seconds*perMinute/60;
        long nanos = System.nanoTime();
        long until = nanos+seconds*(long)SECOND;
        System.out.printf("PHASE start=%s label=%s duration=%d scheduled=%d%n",Instant.now(),label,seconds,total);
        java.util.function.Consumer<SessionDeck.Action> next = action -> {
            int serial = counter.getAndIncrement();
            var type=ServiceJourneys.name(action.card());
            actions.computeIfAbsent(type,k -> new AtomicInteger()).incrementAndGet();
            if ((type.equals("teamRead") || type.equals("chat") || type.equals("meetingWrite"))
                    && hot && SessionDeck.focuses(action.pack(),action.card())) focused.incrementAndGet();
            started.incrementAndGet();
            inFlight.put(serial,type);
            try {
                journeys.run(serial,action);
                completed.incrementAndGet();
                inFlight.remove(serial);
            } catch (Throwable e) {
                failure.compareAndSet(null,e);
            }
        };
        try (var workers = Executors.newVirtualThreadPerTaskExecutor();
             var monitor = Executors.newSingleThreadScheduledExecutor()) {
            long[] previous = {0,0};
            int[] breaches = {0};
            monitor.scheduleWithFixedDelay(() -> {
                try {
                    int now=(int)((System.nanoTime()-nanos)/SECOND);
                    long backlog=sample(observer,label,now);
                    if (now>=60 && now/60>previous[0]) {
                        long saves=stats.saves.getAndSet(0);
                        long slow=stats.slow.getAndSet(0);
                        if (saves==0 || (backlog>previous[1] && slow*20>saves)) breaches[0]++;
                        else breaches[0]=0;
                        previous[0]=now/60;
                        previous[1]=backlog;
                        if (breaches[0]>=2) throw new AssertionError("Two unhealthy save windows");
                    }
                } catch (Throwable e) {
                    failure.compareAndSet(null,e);
                }
            },0,observation == BurstObservation.NONE ? 10 : 1,TimeUnit.SECONDS);
            if (clients>0) {
                for (int i=0;i<clients;i++) {
                    int lane=i;
                    var pacing=new Random(SEED+i);
                    workers.submit(() -> {
                        while (System.nanoTime()<until && failure.get()==null) {
                            next.accept(deck.get(lane,laneTotals[lane]));
                            laneTotals[lane]++;
                            LockSupport.parkNanos(Math.min(until-System.nanoTime(),
                                    TimeUnit.MILLISECONDS.toNanos(2000+pacing.nextInt(6001))));
                        }
                    });
                }
            } else {
                // Open-loop admission never waits for a preceding request to finish.
                var permits=new Semaphore(seconds==0 ? 5 : 50);
                long nextAllowed=nanos;
                for (int i=0;i<total && failure.get()==null;i++) {
                    if (seconds>0) {
                        long target=nanos+(i*60L*SECOND)/perMinute;
                        // Never catch up by sending a cluster of focused probes.
                        if (mode.equals("focused")) target=Math.max(target,nextAllowed);
                        while (System.nanoTime()<target) LockSupport.parkNanos(target-System.nanoTime());
                        nextAllowed=System.nanoTime()+2L*SECOND;
                        if (System.nanoTime()-target>100_000_000L) delayed.incrementAndGet();
                        if (!permits.tryAcquire()) {
                            missed.incrementAndGet();
                            continue;
                        }
                    } else permits.acquire();
                    if (failure.get()!=null) {
                        permits.release();
                        break;
                    }
                    int seat=i;
                    workers.submit(() -> {
                        try {
                            if (mode.equals("focused")) {
                                next.accept(SessionDeck.sparse(seat));
                                return;
                            }
                            int card = decks.computeIfAbsent(seat/100,pack -> {
                                var list = new ArrayList<Integer>();
                                for(int index=0;index<100;index++) list.add(index);
                                Collections.shuffle(list,new Random(SEED+pack));
                                return list;
                            }).get(seat%100);
                            next.accept(new SessionDeck.Action(0,seat/100,card));
                        } finally { permits.release(); }
                    });
                }
                if (seconds>0 && failure.get()==null) LockSupport.parkNanos(until-System.nanoTime());
            }
            workers.shutdown();
            while (!workers.awaitTermination(1,TimeUnit.SECONDS)) {
                if (failure.get()!=null) workers.shutdownNow();
            }
            monitor.shutdown();
        }
        api.observe = (route,status,nanosTaken,size) -> {};
        var result = new LinkedHashMap<String,Object>();
        result.put("phase",label);
        result.put("durationSeconds",(System.nanoTime()-nanos)/1e9);
        result.put("planned",clients>0 ? null : total);
        result.put("started",started.get());
        result.put("startedPerSession",laneTotals);
        result.put("hot",focused.get());
        result.put("completed",completed.get());
        result.put("unfinished",inFlight);
        result.put("unstarted",clients>0 ? null : total-started.get());
        result.put("dropped",missed.get());
        result.put("lateOver100ms",delayed.get());
        result.put("journeys",new TreeMap<>(actions));
        result.put("http",stats.report(observation != BurstObservation.NONE || mode.equals("steady") || mode.equals("soak")));
        result.put("scheduledSeconds",seconds);
        result.put("stop",failure.get()==null?"none":failure.get().getClass().getSimpleName());
        System.out.println("RESULT "+api.json.writeValueAsString(result));
        if (failure.get()!=null) throw new AssertionError("Halted on first unexpected outcome",failure.get());
        assertThat(missed.get()).isZero();
        if (clients==0) assertThat(started.get()).isEqualTo(total);
        assertThat(completed.get()).isEqualTo(started.get());
        if (label.equals("focused")) stats.verifySparseRoutes();
    }

    private long sample(Connection observer,String label,int elapsed) throws Exception {
        var pool=db.getDataSource().unwrap(HikariDataSource.class).getHikariPoolMXBean();
        var values=new LinkedHashMap<String,Object>();
        values.put("phase",label);
        values.put("seconds",elapsed);
        values.put("heapBytes",ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
        values.put("gcMillis",ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(bean -> Math.max(0,bean.getCollectionTime())).sum());
        values.put("threads",ManagementFactory.getThreadMXBean().getThreadCount());
        try (var files=Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            values.put("tempEntries",files.count());
        }
        values.put("poolActive",pool.getActiveConnections());
        values.put("poolWaiting",pool.getThreadsAwaitingConnection());
        try (var statement=observer.createStatement()) {
            statement.setQueryTimeout(5);
            try (var r=statement.executeQuery("""
                    SELECT (SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock'),
                           (SELECT count(*) FROM ai_jobs WHERE status IN ('PENDING','RUNNING')),
                           (SELECT coalesce(max(extract(epoch FROM now()-created_at)),0) FROM ai_jobs WHERE status='PENDING'),
                           (SELECT count(*) FROM interaction_push WHERE pending),
                           (SELECT xact_commit FROM pg_stat_database WHERE datname=current_database())
                    """)) {
                r.next();
                values.put("lockWaiters",r.getInt(1));
                values.put("aiQueued",r.getLong(2));
                values.put("aiOldestSeconds",r.getDouble(3));
                values.put("pushPaused",r.getInt(4));
                values.put("commits",r.getLong(5));
                System.out.println("SAMPLE "+api.json.writeValueAsString(values));
                return r.getLong(2);
            }
        }
    }

    static final class Stats implements FixtureApi.Observer {
        private final Map<String,List<Long>> durations=new TreeMap<>();
        private final Map<String,Long> bytes=new TreeMap<>();
        private final Map<String,Integer> responses=new TreeMap<>();
        final AtomicLong saves=new AtomicLong(),slow=new AtomicLong();
        @Override
        public synchronized void record(String route,int status,long nanos,int size) {
            responses.merge(route+"/"+status,1,Integer::sum);
            bytes.merge(route,(long)size,Long::sum);
            if(status>=200 && status<300) {
                durations.computeIfAbsent(route,k->new ArrayList<>()).add(nanos);
                if (isSave(route)) {
                    saves.incrementAndGet();
                    if (nanos>SECOND) slow.incrementAndGet();
                }
            }
        }

        synchronized void verifySparseRoutes() {
            assertThat(durations.get("task.read")).hasSize(300);
            for (String route:List.of("meeting","task.create","task.edit","prep.leader.other",
                    "prep.capture.other","prep.edit.other")) {
                assertThat(durations.get(route)).as(route).hasSize(100);
            }
        }

        private static boolean isSave(String route) {
            return route.startsWith("prep.") || route.equals("task.create") || route.equals("task.edit");
        }

        synchronized Map<String,Object> report(boolean includeSaves) {
            var timings=new TreeMap<String,Object>();
            var groups=new TreeMap<String,List<Long>>(durations);
            durations.forEach((name,values) -> {
                String aggregate=name.replaceFirst("\\.(hot|other|large|medium|ordinary)$","");
                if (!name.equals(aggregate)) groups.computeIfAbsent(aggregate,k -> new ArrayList<>()).addAll(values);
                // Pool raw 2xx samples once, excluding control probes and derived route groups.
                if (includeSaves && isSave(name)) groups.computeIfAbsent("save",k -> new ArrayList<>()).addAll(values);
            });
            groups.forEach((name,values) -> {
                values.sort(Long::compare);
                timings.put(name,Map.of("n",values.size(),"p50",p(values,.50),"p95",p(values,.95),"p99",p(values,.99)));
            });
            return Map.of("bytes",new TreeMap<>(bytes),"responses",new TreeMap<>(responses),"milliseconds",timings);
        }

        private double p(List<Long> values,double q) {
            return values.get((int)Math.ceil(values.size()*q)-1)/1e6;
        }
    }
}
