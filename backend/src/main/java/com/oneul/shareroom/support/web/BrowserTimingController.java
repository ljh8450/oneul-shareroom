package com.oneul.shareroom.support.web;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.support.OperatorScope;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLongArray;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
class BrowserTimingController {
    enum Kind { FCP, TODAY, PLANNER, RETURN }
    record Timing(Kind kind, boolean mobile, int ms) {}
    record Row(Kind kind, boolean mobile, long count, int p50, int p75, int p95) {}
    private final OperatorScope scope;
    // Bounded counters only. No identifiers, histories or per-user storage.
    private final AtomicLongArray[] buckets = new AtomicLongArray[Kind.values().length * 2];
    BrowserTimingController(OperatorScope scope) {
        this.scope = scope;
        for (int i=0; i<buckets.length; i++) buckets[i] = new AtomicLongArray(6001);
    }
    private AtomicLongArray bucket(Kind kind, boolean mobile) {
        return buckets[kind.ordinal()*2 + (mobile ? 1 : 0)];
    }

    @PostMapping("/api/performance/browser")
    ResponseEntity<Void> accept(@CookieValue(value="sr_analytics_v1", defaultValue="no") String consent,
            @RequestHeader(value="DNT", defaultValue="0") String dnt,
            @RequestHeader(value="Sec-GPC", defaultValue="0") String gpc, @RequestBody Timing t) {
        if ("yes".equals(consent) && !"1".equals(dnt) && !"1".equals(gpc)
                && t.kind()!=null && t.ms()>0 && t.ms()<=60000) {
            bucket(t.kind(),t.mobile()).incrementAndGet((t.ms()+9)/10);
        }
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/operator/performance/browser")
    ResponseEntity<List<Row>> read(@AuthenticationPrincipal AccountOidcUser user) {
        if (!scope.isMaster(user)) throw new ApiFailure(ApiFailure.Reason.FORBIDDEN);
        var rows = new ArrayList<Row>();
        for (Kind k : Kind.values()) for (boolean mobile : new boolean[]{true,false}) {
            var counts = bucket(k,mobile);
            long[] sums = new long[counts.length()];
            for (int i=1; i<sums.length; i++) sums[i] = sums[i-1] + counts.get(i);
            rows.add(new Row(k, mobile, sums[sums.length-1], percentile(sums,50), percentile(sums,75), percentile(sums,95)));
        }
        return ResponseEntity.ok().header("Cache-Control","private, no-store").body(rows);
    }

    static int percentile(long[] sums,int p) {
        for (int i=0; i<sums.length; i++) if (sums[i]*100 >= sums[sums.length-1]*p) return i*10;
        return 0;
    }
}
