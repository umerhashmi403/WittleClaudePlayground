package app.settingsgate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

import org.junit.Test;

/** 2.9.2: a service that starts and stops over and over must not flood the log or the report. */
public class LogNoiseTest {

    @Test
    public void burstLineIsReplacedNotAdded() {
        String prefix = "Tasker: foreground service ServiceRequestQuery started ";
        List<String> lines = new ArrayList<>(Arrays.asList(
                "1000 Idle Kick: accessibility service running",
                "2000 " + prefix.trim() + " 4 times since 14:41:31 (stopped now)",
                "3000 Pop-up Closer: accessibility service running"));
        List<String> out = BlockerLog.putBurstLine(lines, prefix, " since 14:41:31", 4000,
                "Tasker: foreground service ServiceRequestQuery " + BlockerLog.burstWords(9, "14:41:31", false), 300);
        assertEquals(3, out.size());
        assertEquals("1000 Idle Kick: accessibility service running", out.get(0));
        assertEquals("3000 Pop-up Closer: accessibility service running", out.get(1));
        assertEquals("4000 Tasker: foreground service ServiceRequestQuery started 9 times since 14:41:31 (stopped now)",
                out.get(2));
    }

    @Test
    public void newBurstGetsItsOwnLine() {
        String prefix = "Tasker: foreground service ServiceRequestQuery started ";
        List<String> lines = new ArrayList<>(Arrays.asList(
                "2000 " + prefix + "4 times since 14:41:31 (stopped now)"));
        List<String> out = BlockerLog.putBurstLine(lines, prefix, " since 14:53:02", 5000,
                prefix + "3 times since 14:53:02 (running now)", 300);
        assertEquals(2, out.size());
        assertTrue(out.get(0).contains("since 14:41:31"));
        assertTrue(out.get(1).contains("since 14:53:02"));
    }

    @Test
    public void burstLineKeepsTheCap() {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < 300; i++) lines.add(i + " line " + i);
        List<String> out = BlockerLog.putBurstLine(lines, "X: foreground service Y started ", " since 01:00:00", 999,
                "X: foreground service Y " + BlockerLog.burstWords(1, "01:00:00", true), 300);
        assertEquals(300, out.size());
        assertEquals("1 line 1", out.get(0));
        assertEquals("999 X: foreground service Y started 1 time since 01:00:00 (running now)", out.get(299));
    }

    @Test
    public void busyForegroundServiceIsSummedUp() {
        SimpleDateFormat f = new SimpleDateFormat("HH:mm:ss", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        List<Diagnostics.Ev> evs = new ArrayList<>();
        evs.add(new Diagnostics.Ev(1_000, "com.stayfocused", 11, null, 10));
        for (int i = 0; i < 150; i++) {
            evs.add(new Diagnostics.Ev(2_000 + i * 1000L, "net.dinglisch.android.taskerm", i % 2 == 0 ? 19 : 20,
                    "com.joaomgcd.taskerm.plugin.ServiceRequestQuery", 0));
        }
        evs.add(new Diagnostics.Ev(200_000, "app.idlekick", 19, "app.idlekick.GuardService", 0));
        List<String> out = Diagnostics.usageLines(evs, f, 600);
        assertEquals("152 events", out.get(0));
        assertTrue(out.get(1), out.get(1).startsWith(
                "  busy foreground service net.dinglisch.android.taskerm com.joaomgcd.taskerm.plugin.ServiceRequestQuery: 150 starts and stops, last stop at"));
        assertEquals("2 listed:", out.get(2));
        assertTrue(out.get(3).contains("com.stayfocused type=11 standby-bucket=10"));
        assertTrue(out.get(4).contains("app.idlekick type=19 app.idlekick.GuardService"));
        assertEquals(5, out.size());
    }

    @Test
    public void quietServicesStayListedAndTheListIsCapped() {
        SimpleDateFormat f = new SimpleDateFormat("HH:mm:ss", Locale.US);
        List<Diagnostics.Ev> evs = new ArrayList<>();
        for (int i = 0; i < 10; i++) evs.add(new Diagnostics.Ev(i * 1000L, "app.idlekick", 1, "A", 0));
        List<String> out = Diagnostics.usageLines(evs, f, 4);
        assertEquals("10 events", out.get(0));
        assertEquals("last 4 of the other 10:", out.get(1));
        assertEquals(6, out.size());
    }
}
