package dev.studyfirst;

import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.Collections;
import java.util.Set;

public final class PolicyChecks {
    static int checks;
    static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        checks++;
    }
    public static void main(String[] args) {
        checks = 0;
        Set<String> chosen = Collections.singleton("example.game");
        for (String stamp : new String[]{"2026-12-11", "2026-03-08", "2026-11-01", "2028-02-29"}) {
            ZonedDateTime start = LocalDate.parse(stamp).atTime(4, 0)
                    .atZone(java.time.ZoneId.of("America/Chicago"));
            long day = Policy.day(start);
            long prev = Policy.day(start.minusNanos(1));
            check(prev + 1 == day, "4am boundary");
            check(Policy.day(start.withHour(0)) == prev, "Midnight remains on previous study date");
            check(!Policy.locked(false, Policy.NEVER, day), "Inactive plan");
            check(Policy.locked(true, Policy.NEVER, day), "First use");
            check(Policy.locked(true, prev, day), "Rollover after completion");
            check(Policy.locked(true, day + 1, day), "Future receipt rejected");
            check(!Policy.locked(true, day, day), "Current completion");
            check(!Policy.canFinish(prev, day, 0, false), "Stale query");
            check(!Policy.canFinish(day, day, 1, false), "Learning wait");
            check(!Policy.canFinish(day, day, 0, true), "Outstanding card");
            check(Policy.canFinish(day, day, 0, false), "Empty queue");
        }
        for (boolean locked : new boolean[]{false,true}) {
            check(Policy.shouldBlock(locked, chosen, "com.ichi2.anki") == locked, "Anki editor follows lock");
            check(Policy.shouldBlock(locked, chosen, "example.game") == locked, "Selected package");
            check(!Policy.shouldBlock(locked, chosen, "example.game2"), "Exact package only");
            check(!Policy.shouldBlock(locked, chosen, "dev.studyfirst"), "Review always accessible");
        }
        System.out.println("PASS " + checks + " policy checks");
    }
}
