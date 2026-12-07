package com.oneul.shareroom.auth;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import com.sun.net.httpserver.HttpServer;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/** Loopback comparison of the unplanned-list portion; the companion test measures the complete authenticated API. */
final class UnplannedComparison {
    private static final String SELECT = """
            SELECT id,title,memo,created_at,completed_at FROM personal_tasks
            WHERE owner_id=? AND deleted_at IS NULL AND planned_date IS NULL AND due_at IS NULL
            """;
    private static final String ORDER = " ORDER BY (completed_at IS NOT NULL),created_at,id";
    private record Query(String sql, Object... args) {}
    static void measure(JdbcTemplate db, UUID owner, int rows) throws Exception {
        int offset = rows - 20;
        var anchor = db.queryForMap(SELECT + ORDER + " OFFSET ? LIMIT 1", owner, offset-1);
        var queries = Map.of(
                "all", new Query(SELECT+ORDER,owner),
                "first", new Query(SELECT+ORDER+" LIMIT 21",owner),
                "offset", new Query(SELECT+ORDER+" OFFSET ? LIMIT 21",owner,offset),
                "cursor", new Query(SELECT+" AND ((completed_at IS NOT NULL),created_at,id) > (false,?,?)"+ORDER+" LIMIT 21",
                        owner,anchor.get("created_at"),anchor.get("id"))
        );
        for (var e : queries.entrySet()) {
            String plan = String.join("\n", db.queryForList("EXPLAIN(ANALYZE,BUFFERS,TIMING OFF) "+e.getValue().sql,
                    String.class,e.getValue().args));
            System.out.printf("PAGEPLAN rows=%d mode=%s%n%s%nENDPAGEPLAN%n",rows,e.getKey(),plan);
        }
        var http = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        http.createContext("/", exchange -> {
            String route=exchange.getRequestURI().getPath().substring(1);
            String result="[]";
            try {
                if(!route.equals("defer")) {
                    var query=queries.get(route);
                    result=db.queryForObject("SELECT coalesce(json_agg(q),'[]'::json)::text FROM ("+query.sql+") q",
                            String.class,query.args);
                }
                byte[] body=result.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200,body.length);
                exchange.getResponseBody().write(body);
            } finally { exchange.close(); }
        });
        http.start();
        try (var client=HttpClient.newHttpClient()) {
            var base=URI.create("http://127.0.0.1:"+http.getAddress().getPort()+"/");
            for(String mode:List.of("full","keyset","deferred","offset")) {
                var first=new long[20]; var opened=new long[20]; var deep=new long[20];
                int bytes=0;
                for(int i=-2;i<20;i++) {
                    long started=System.nanoTime();
                    String path = switch(mode) { case "full" -> "all"; case "deferred" -> "defer"; default -> "first"; };
                    bytes=get(client,base.resolve(path));
                    long initial=System.nanoTime()-started;
                    if(mode.equals("deferred")) get(client,base.resolve("first"));
                    long firstList=System.nanoTime()-started;
                    long further=System.nanoTime();
                    if(!mode.equals("full")) get(client,base.resolve(mode.equals("offset")?"offset":"cursor"));
                    long later=System.nanoTime()-further;
                    if(i>=0){first[i]=initial; opened[i]=firstList; deep[i]=later;}
                }
                System.out.printf(Locale.ROOT,"PAGEMODEL rows=%d mode=%s initial_p95_ms=%.3f opened_p95_ms=%.3f deep_request_p95_ms=%.3f initial_bytes=%d%n",
                        rows,mode,p95(first),p95(opened),p95(deep),bytes);
            }
        } finally { http.stop(0); }
    }

    private static int get(HttpClient client, URI uri) throws Exception {
        var result=client.send(HttpRequest.newBuilder(uri).GET().build(),HttpResponse.BodyHandlers.ofByteArray());
        assertThat(result.statusCode()).isEqualTo(200);
        return result.body().length;
    }
    private static double p95(long[] samples){Arrays.sort(samples);return samples[18]/1e6;}
}
