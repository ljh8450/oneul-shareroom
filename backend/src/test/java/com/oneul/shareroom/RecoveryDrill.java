package com.oneul.shareroom;

import java.time.Instant;

/** Emits only scenario labels and observation times during the opt-in local recovery drill. */
public final class RecoveryDrill {
    private RecoveryDrill() {}
    public static boolean enabled() { return "1".equals(System.getenv("SHAREROOM_RECOVERY_DRILL")); }
    public static void mark(String observation) {
        if (enabled()) System.out.println("RECOVERY_DRILL "+Instant.now()+" "+observation);
    }
}
