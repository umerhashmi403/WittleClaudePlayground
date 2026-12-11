package dev.studyfirst;

import java.time.LocalDate;
import java.time.ZonedDateTime;

public final class PolicyChecks {
    static int checks;
    static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        checks++;
    }
    public static void main(String[] args) {
        checks = 0;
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
        for (int clauses = 2; clauses < 256; clauses += 2) {
            for (int satisfied = 0; satisfied < 8; satisfied++) {
                boolean expected = false;
                for (int subset = satisfied; subset != 0; subset = (subset - 1) & satisfied)
                    expected |= (clauses & (1 << subset)) != 0;
                check(Policy.allows(clauses, (satisfied&1)!=0, (satisfied&2)!=0,
                        (satisfied&4)!=0) == expected, "Rule combination " + clauses + "/" + satisfied);
            }
        }
        check(!Policy.allows(0,true,true,true),"No rules fail closed");
        check(Policy.redundant((1<<1)|(1<<3)), "Redundant clause");
        check(!Policy.redundant((1<<3)|(1<<4)), "Independent alternatives");
        ZonedDateTime monday = ZonedDateTime.parse("2026-12-14T18:00:00-06:00[America/Chicago]");
        check(Policy.inWindow(1,1080,1200,monday),"Inclusive start");
        check(!Policy.inWindow(1,1080,1200,monday.plusHours(2)),"Exclusive end");
        check(!Policy.inWindow(1,1080,1200,monday.plusDays(1)),"Day not selected");
        check(Policy.inWindow(1,1320,120,monday.plusHours(7)),"Overnight continuation");
        check(!Policy.inWindow(1,1320,120,monday.plusHours(8)),"Overnight end");
        check(Policy.inWindow(64,1320,120,monday.withHour(1)),"Sunday into Monday");
        check(!Policy.inWindow(1,540,540,monday),"No zero-length window");
        check(Policy.meets(4,5,80),"Exact threshold");
        check(!Policy.meets(2,3,67),"No rounded pass");
        check(Policy.meets(0,0,100),"Empty day");
        check(!Policy.meets(0,1,1),"One miss");
        check(Policy.meets(0,12,0),"Completion-only mode");
        check(Policy.matches("New\u00a0York", " new  YORK "),"Whitespace and case");
        check(Policy.matches("café","cafe\u0301"),"Canonical Unicode");
        check(!Policy.matches("cat","cats") && !Policy.matches(" ",""),"Mismatch and blank");
        System.out.println("PASS " + checks + " policy checks");
    }
}
