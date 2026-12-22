package com.oneul.shareroom.auth;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.auth.ServiceReliabilityTest.key;
import static org.assertj.core.api.Assertions.assertThat;

/** Each index in a 100-card pack specifies one journey, not one HTTP request. */
final class ServiceJourneys {
    private static final String TASKS = "/api/planner/tasks";
    private static final int[] TEAMS = {1,13,25,37,49,61,73,81,93,105,117,129,141,143,145,147,149};
    private final Map<Integer, FixtureApi.Session> sessions = new HashMap<>();
    private final Map<Integer, Team> rooms = new HashMap<>();
    private final List<Integer> planners = new ArrayList<>();
    private final List<Integer> owners = List.of(2,5,9,12,15,18,22,26,40,56,78,99);
    private final JdbcTemplate db;
    private final boolean hot;
    private final AtomicReference<BurstObservation> nextProbe = new AtomicReference<>(BurstObservation.NONE);
    private final AtomicInteger created = new AtomicInteger(), chats = new AtomicInteger(),
            uploads = new AtomicInteger(), captures = new AtomicInteger(), generated = new AtomicInteger(),
            transfers = new AtomicInteger(), teamActions = new AtomicInteger(), focused = new AtomicInteger();
    private final int baseTasks, baseChats, baseFiles;
    private record Team(String path, String meeting, List<Integer> actors) {}

    ServiceJourneys(JdbcTemplate db, FixtureApi api, boolean hot, boolean recovery, List<Integer> fixed) throws Exception {
        this.db = db;
        this.hot = hot;
        if (recovery) watchNext(BurstObservation.DELAY);
        baseTasks = size("personal_tasks");
        baseChats = size("team_chat_messages");
        baseFiles = size("file_assets");
        // Include both tails of the task distribution. Sessions are established before timing.
        planners.addAll(List.of(999,891,947,972));
        for (int n=0;n<36;n++) planners.add(555+n*8);
        var actors = new TreeSet<>(planners);
        actors.addAll(owners);
        var teams = new TreeSet<Integer>();
        for (int team:TEAMS) teams.add(team);
        teams.add(150);
        for (int actor:fixed) if (actor<=200) teams.add(SessionDeck.team(actor,false));
        for (int team:teams) {
            var users = db.queryForList("SELECT n FROM synthetic.member WHERE t=? AND pos<=30 ORDER BY pos", Integer.class, team);
            String path = "/api/teams/" + key("team",team);
            rooms.put(team,new Team(path,path + "/meetings/" + key("meeting",team*10+10),users));
            actors.addAll(users);
        }
        long start=System.nanoTime();
        for (int n : fixed.isEmpty() ? actors : fixed) {
            var session = api.login(n);
            assertThat(session.owner).isEqualTo(key("user",n));
            sessions.put(n,session);
            if (sessions.size()==1) {
                session.get("cold","/api/today?pagedUnplanned=true");
                System.out.printf(Locale.ROOT,"FIRST_LOGIN_ME_TODAY milliseconds=%.3f%n",(System.nanoTime()-start)/1e6);
            }
        }
        System.out.printf("SESSIONS signedIn=%d pinned=%s%n",sessions.size(),!fixed.isEmpty());
    }

    private int size(String table) {
        return db.queryForObject("SELECT count(*) FROM " + table,Integer.class);
    }

    void watchNext(BurstObservation observation) {
        assertThat(observation.watchesSave()).isTrue();
        assertThat(nextProbe.compareAndSet(BurstObservation.NONE, observation)).isTrue();
    }

    void verifyProbeConsumed() {
        assertThat(nextProbe.get()).as("First text AI job in the event phase").isEqualTo(BurstObservation.NONE);
    }

    void verifyCommits() {
        assertThat(size("personal_tasks") - baseTasks).isEqualTo(created.get()+captures.get());
        assertThat(size("team_chat_messages") - baseChats).isEqualTo(chats.get());
        assertThat(size("file_assets") - baseFiles).isEqualTo(uploads.get());
        assertThat(size("ai_jobs")).isEqualTo(generated.get());
        assertThat(size("ai_call_attempts")).isEqualTo(transfers.get());
        assertThat(db.queryForObject("SELECT count(*) FROM ai_call_attempts WHERE succeeded IS NOT TRUE",Integer.class)).isZero();
        System.out.printf("COMMITS tasks=%d captures=%d chat=%d files=%d aiJobs=%d mockCalls=%d teamActions=%d hot=%d%n",
                created.get(),captures.get(),chats.get(),uploads.get(),generated.get(),transfers.get(),teamActions.get(),focused.get());
    }

    private static final String[] NAMES = {"today","personalWrite","teamRead","chat","notifications","meetingWrite","ai","files"};

    static String name(int card) {
        return NAMES[card<35?0:card<55?1:card<70?2:card<80?3:card<90?4:card<95?5:card<98?6:7];
    }

    void run(int serial, SessionDeck.Action action) throws Exception {
        int pack=action.pack(),card=action.card();
        boolean fixed=action.actor()!=0;
        int n = fixed ? action.actor() : planners.get((pack*11+card)%planners.size());
        var user = sessions.get(n);
        UUID idempotency = key("write",serial);
        if (card<35) {
            var day = user.get(n>990?"today.large":n>890?"today.medium":"today.ordinary","/api/today?pagedUnplanned=true");
            var tasks = day.get("unplannedTasks");
            assertThat(tasks.size()).isLessThanOrEqualTo(20);
            if (card%3==0 && !day.get("unplannedNextCursor").isNull()) {
                var next = user.get("today.page","/api/today/unplanned?cursor="+day.get("unplannedNextCursor").asString());
                var ids = new HashSet<String>();
                for (var row:tasks) ids.add(row.get("id").asString());
                for (var row:next.get("items")) assertThat(ids.add(row.get("id").asString())).isTrue();
            }
        } else if (card<55) {
            if (card%2==1) {
                String task = "{\"title\":\"task "+serial+"\",\"memo\":null,\"plannedDate\":null,\"dueAt\":null}";
                var made = user.exchange("task.create","POST",TASKS,idempotency,task,201);
                assertThat(user.get("task.read",TASKS+"/"+made.get("id").asString())).isEqualTo(made);
                created.incrementAndGet();
            } else {
                editTask(user,n,2,serial,"task");
            }
        } else if (card>=80 && card<90) {
            var reader = fixed ? user : sessions.get(rooms.get(TEAMS[(card+pack)%TEAMS.length]).actors.get(1));
            var inbox = reader.get("inbox","/api/interactions");
            assertThat(inbox.get("viewer").asString()).isEqualTo(reader.owner.toString());
            for (var item:inbox.get("items")) if (item.get("unread").asBoolean()) {
                reader.exchange("inbox.read","POST","/api/interactions/read-chat/"+item.get("eventId").asString(),null,null,204);
                break;
            }
        } else if (card<95) {
            teamJourney(serial,action,idempotency);
        } else if (card<98) {
            boolean voice = card==97;
            var probe = voice ? BurstObservation.NONE : nextProbe.getAndSet(BurstObservation.NONE);
            boolean delayed = probe == BurstObservation.DELAY || probe == BurstObservation.SMOKE;
            String memo = delayed ? "응답 대기" : "synthetic";
            String body = voice ? """
                    {"kind":"PERSONAL_AUDIO","audio":"data:audio/webm;base64,AQID","externalConsent":true}
                    """ : "{\"kind\":\"PERSONAL_PLAN\",\"text\":\""+memo+"\",\"externalConsent\":true}";
            var job = user.exchange("ai.create","POST","/api/ai/jobs",idempotency,body,202);
            String path = "/api/ai/jobs/"+job.get("id").asString();
            long accepted=System.nanoTime();
            double during=0;
            for (int i=0;i<90;i++) {
                Thread.sleep(500);
                String status=user.get("ai.status",path+"/status").get("status").asString();
                assertThat(status).isIn("PENDING","RUNNING","REVIEW");
                // The undelayed control can already be in REVIEW at the first poll.
                if (during==0 && (probe == BurstObservation.PROBE || (delayed && status.equals("RUNNING")))) {
                    during=editTask(user,n,4,serial,"probe.during");
                    if (delayed)
                        assertThat(user.get("ai.status",path+"/status").get("status").asString()).isEqualTo("RUNNING");
                }
                if (status.equals("REVIEW")) {
                    if (probe.watchesSave()) {
                        double wait=(System.nanoTime()-accepted)/1e6;
                        if (delayed) assertThat(wait).isGreaterThanOrEqualTo(9000);
                        assertThat(during).isPositive();
                        double after=editTask(user,n,4,serial+1,"probe.after");
                        assertThat(after).isPositive();
                        System.out.printf(Locale.ROOT,"RECOVERY waitMs=%.3f duringSaveReadMs=%.3f afterSaveReadMs=%.3f%n",
                                wait,during,after);
                    }
                    generated.incrementAndGet();
                    transfers.addAndGet(voice ? 2 : 1);
                    return;
                }
            }
            throw new AssertionError("AI mock processing exceeded deadline");
        } else {
            int owner=fixed ? n : owners.get(pack%owners.size());
            var uploader=sessions.get(owner);
            if (card==98) {
                String body = "--fixture\r\nContent-Disposition: form-data; name=\"scope\"\r\n\r\nPRIVATE\r\n"
                        + "--fixture\r\nContent-Disposition: form-data; name=\"kind\"\r\n\r\nATTACHMENT\r\n"
                        + "--fixture\r\nContent-Disposition: form-data; name=\"file\"; filename=\"test.txt\"\r\n"
                        + "Content-Type: text/plain\r\n\r\n"+"x".repeat(1024)+"\r\n--fixture--\r\n";
                uploader.send("file.upload","POST","/api/files",idempotency,body,
                        "multipart/form-data; boundary=fixture",201);
                uploads.incrementAndGet();
            } else {
                var bytes = uploader.send("file.read","GET","/api/files/"+key("file",owner)+"/content",null,null,null,200);
                assertThat(bytes.length).isEqualTo(owner<=80 ? 1024 : 1048576);
            }
        }
    }

    private double editTask(FixtureApi.Session user,int n,int task,int serial,String label) throws Exception {
        synchronized (user) {
            long start=System.nanoTime();
            String path = TASKS+"/"+key("task:"+n,task);
            var original = user.get(label+".read",path);
            int v = original.get("version").asInt();
            String body = "{\"title\":\"edit "+serial+"\",\"memo\":null,\"plannedDate\":null,"
                    + "\"dueAt\":null,\"isCompleted\":false,\"expectedVersion\":"+v+"}";
            var saved = user.exchange(label+".edit","PUT",path,null,body,200);
            assertThat(saved.get("version").asInt()).isEqualTo(v+1);
            assertThat(user.get(label+".read",path)).isEqualTo(saved);
            return (System.nanoTime()-start)/1e6;
        }
    }

    private final Set<String> captured = new HashSet<>();

    private void teamJourney(int serial, SessionDeck.Action action, UUID idempotency) throws Exception {
        // Every fifth card in each team category stays distributed even in concentrated runs.
        int card=action.card(),pack=action.pack();
        boolean focus = hot && SessionDeck.focuses(pack,card);
        int t = action.actor()!=0 ? SessionDeck.team(action.actor(),focus)
                : focus ? 150 : TEAMS[(card+pack*7)%TEAMS.length];
        var team = rooms.get(t);
        int pos = action.actor()!=0 ? team.actors.indexOf(action.actor())+1
                : card==90 ? 1 : 2+(pack+card)%(team.actors.size()-1);
        var actor = sessions.get(team.actors.get(pos-1));
        teamActions.incrementAndGet();
        if (focus) focused.incrementAndGet();
        String segment = focus ? ".hot" : ".other";
        if (card<70) {
            var detail = actor.get("team",team.path);
            assertThat(detail.get("team").get("id").asString()).isEqualTo(key("team",t).toString());
            var meeting = actor.get("meeting",team.meeting);
            assertThat(meeting.get("meeting").get("teamId").asString()).isEqualTo(key("team",t).toString());
        } else if (card<80) {
            actor.get("chat.read",team.path+"/chat");
            actor.exchange("chat.write"+segment,"POST",team.path+"/chat",idempotency,"{\"body\":\"sample "+serial+"\"}",204);
            chats.incrementAndGet();
        } else {
            synchronized (actor) {
                String path=team.meeting+"/preparations/"+key("prep",t*100+pos);
                if (pos==1) {
                    var current=actor.get("meeting",team.meeting).get("preparations").get(0);
                    int v=current.get("version").asInt();
                    String body="{\"title\":\"review "+serial+"\",\"assigneeMembershipId\":\""+key("member",t*100+1)
                            +"\",\"dueKind\":\"MEETING_START\",\"fixedDueAt\":null,\"expectedVersion\":"+v+"}";
                    var saved=actor.exchange("prep.leader"+segment,"PUT",path,null,body,200);
                    assertThat(saved.get("version").asInt()).isEqualTo(v+1);
                } else {
                    boolean first;
                    synchronized (captured) { first=captured.add(path); }
                    var current=actor.exchange("prep.capture"+segment,"POST",path+"/capture",null,null,first?201:200);
                    if (first) captures.incrementAndGet();
                    int v=current.get("version").asInt();
                    String body="{\"memo\":\"review "+serial+"\",\"expectedVersion\":"+v+"}";
                    var saved=actor.exchange("prep.edit"+segment,"PATCH","/api/today/tasks/"+current.get("id").asString(),null,body,200);
                    assertThat(saved.get("version").asInt()).isEqualTo(v+1);
                }
            }
        }
    }
}
