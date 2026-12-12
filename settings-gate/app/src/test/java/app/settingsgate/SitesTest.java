package app.settingsgate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;

import org.junit.Test;

/** 2.10: what's typed into Blocked sites becomes an entry in Chrome's block list. */
public class SitesTest {

    @Test
    public void addressesBecomeHosts() {
        assertEquals("example.com", Sites.normalize("example.com"));
        assertEquals("example.com", Sites.normalize("  https://www.Example.com/  "));
        assertEquals("example.com", Sites.normalize("http://user@example.com:8080/?q=1#top"));
        assertEquals("m.example.com", Sites.normalize("m.example.com"));
        assertEquals("example.com", Sites.normalize("example.com."));
    }

    @Test
    public void pathsAreKept() {
        assertEquals("youtube.com/shorts", Sites.normalize("https://www.youtube.com/shorts/"));
        assertEquals("reddit.com/r/all", Sites.normalize("reddit.com/r/all?sort=new"));
    }

    @Test
    public void nonSitesAreRefused() {
        assertNull(Sites.normalize(""));
        assertNull(Sites.normalize("   "));
        assertNull(Sites.normalize("localhost"));
        assertNull(Sites.normalize("*"));
        assertNull(Sites.normalize("not a site"));
        assertNull(Sites.normalize("-bad.com"));
        assertNull(Sites.normalize("chrome://settings"));
    }

    @Test
    public void severalAtOnce() {
        assertEquals(Arrays.asList("a.com", "b.org", "c.net/x"),
                Sites.parse("a.com, https://www.b.org\nc.net/x a.com"));
        assertFalse(Sites.hasInvalid("a.com b.org"));
        assertTrue(Sites.hasInvalid("a.com nonsense"));
    }
}
