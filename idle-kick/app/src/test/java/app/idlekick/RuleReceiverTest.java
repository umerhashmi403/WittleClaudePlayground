package app.idlekick;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Intent;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowToast;

import java.util.List;

/** The add-only Tasker API. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class RuleReceiverTest {

    private static final long DAY = 24 * 3_600_000L;

    @Before
    public void setUp() {
        TestEnv.reset();
        TestEnv.install("jp.target", "Target");
        TestEnv.install("jp.other", "Other");
        TestEnv.install("com.android.dialer", "Phone");
        TestEnv.setHomeApp("com.example.launcher");
    }

    private Intent add(String packages, String duration) {
        Intent i = new Intent(RuleReceiver.ACTION_ADD);
        if (packages != null) i.putExtra("packages", packages);
        if (duration != null) i.putExtra("duration", duration);
        return i;
    }

    private Intent withKey(Intent i) {
        return i.putExtra("key", Util.taskerKey(TestEnv.ctx()));
    }

    private void send(Intent i) {
        new RuleReceiver().onReceive(TestEnv.ctx(), i);
        TestEnv.idleMain();
    }

    private List<Rules.Rule> rules() {
        return Rules.get(TestEnv.ctx()).snapshot();
    }

    @Test
    public void rejectsMissingKey() {
        send(add("jp.target", "2h"));
        assertEquals(0, rules().size());
        assertTrue(ShadowToast.getTextOfLatestToast().contains("key"));
    }

    @Test
    public void rejectsWrongKey() {
        send(add("jp.target", "2h").putExtra("key", "AAAA-AAAA"));
        assertEquals(0, rules().size());
    }

    @Test
    public void keyIsCaseAndDashInsensitive() {
        String k = Util.taskerKey(TestEnv.ctx());
        send(add("jp.target", "2h").putExtra("key", k.replace("-", "").toLowerCase()));
        assertEquals(1, rules().size());
    }

    @Test
    public void keyIsStableAndWellFormed() {
        String k = Util.taskerKey(TestEnv.ctx());
        assertTrue(k.matches("[A-Z2-9]{4}-[A-Z2-9]{4}"));
        assertEquals(k, Util.taskerKey(TestEnv.ctx()));
    }

    @Test
    public void addsRuleWithLabelsAndDefaults() {
        send(withKey(add("jp.target, jp.other", "90m")));
        List<Rules.Rule> r = rules();
        assertEquals(1, r.size());
        assertArrayEquals(new String[]{"jp.target", "jp.other"}, r.get(0).pkgs);
        assertArrayEquals(new String[]{"Target", "Other"}, r.get(0).labels);
        assertEquals(30, r.get(0).idleSec);
        assertEquals(90 * 60_000L, r.get(0).remainingMs);
        assertEquals("Tasker", r.get(0).source);
    }

    @Test
    public void capsEachCallAtSevenDays() {
        send(withKey(add("jp.target", "100d")));
        assertEquals(7 * DAY, rules().get(0).remainingMs);
    }

    @Test
    public void acceptsIntegerExtrasAndClampsIdle() {
        Intent i = withKey(add("jp.target", "1h"));
        i.putExtra("idle_seconds", 1);
        send(i);
        assertEquals(Rules.MIN_IDLE, rules().get(0).idleSec);
    }

    @Test
    public void skipsUnknownPackages() {
        send(withKey(add("jp.target,not.installed", "1h")));
        assertArrayEquals(new String[]{"jp.target"}, rules().get(0).pkgs);
    }

    @Test
    public void neverLocksPhoneHomeOrItself() {
        send(withKey(add("com.android.dialer,com.example.launcher,app.idlekick", "1h")));
        assertEquals(0, rules().size());
        send(withKey(add("com.android.dialer,jp.target", "1h")));
        assertArrayEquals(new String[]{"jp.target"}, rules().get(0).pkgs);
    }

    @Test
    public void rejectsBadDuration() {
        send(withKey(add("jp.target", "soon")));
        send(withKey(add("jp.target", "-1h")));
        send(withKey(add("jp.target", null)));
        send(withKey(add(null, "1h")));
        assertEquals(0, rules().size());
    }

    @Test
    public void ignoresOtherActions() {
        Intent i = withKey(add("jp.target", "1h"));
        i.setAction("something.else");
        send(i);
        assertEquals(0, rules().size());
    }
}
