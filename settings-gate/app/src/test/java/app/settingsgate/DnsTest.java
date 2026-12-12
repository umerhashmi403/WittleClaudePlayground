package app.settingsgate;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/** 2.11: the site filter's packet work, on hand-built lookups. */
public class DnsTest {

    /** A DNS lookup for name (type A), with an EDNS record after the question like real resolvers. */
    private static byte[] dnsQuery(String name) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(0x12); b.write(0x34);          // id
        b.write(0x01); b.write(0x00);          // RD
        b.write(0); b.write(1);                // one question
        b.write(0); b.write(0); b.write(0); b.write(0);
        b.write(0); b.write(1);                // one additional (EDNS)
        for (String l : name.split("\\.")) {
            b.write(l.length());
            b.write(l.getBytes(), 0, l.length());
        }
        b.write(0);
        b.write(0); b.write(1); b.write(0); b.write(1); // A, IN
        byte[] opt = {0, 0, 41, 0x10, 0, 0, 0, 0, 0, 0, 0};
        b.write(opt, 0, opt.length);
        return b.toByteArray();
    }

    private static byte[] ipv4Udp(byte[] dns, int dstPort) {
        byte[] p = new byte[28 + dns.length];
        p[0] = 0x45;
        Dns.put16(p, 2, p.length);
        p[8] = 64;
        p[9] = 17;
        p[12] = 10; p[13] = 111; p[14] = (byte) 222; p[15] = 1;
        p[16] = 10; p[17] = 111; p[18] = (byte) 222; p[19] = 2;
        Dns.put16(p, 10, Dns.checksum(p, 0, 20, 0));
        Dns.put16(p, 20, 40000);
        Dns.put16(p, 22, dstPort);
        Dns.put16(p, 24, 8 + dns.length);
        System.arraycopy(dns, 0, p, 28, dns.length);
        return p;
    }

    private static byte[] ipv6Udp(byte[] dns) {
        byte[] p = new byte[48 + dns.length];
        p[0] = 0x60;
        Dns.put16(p, 4, 8 + dns.length);
        p[6] = 17;
        p[7] = 64;
        p[8] = (byte) 0xfd; p[23] = 1;   // fd00::1
        p[24] = (byte) 0xfd; p[39] = 2;  // fd00::2
        Dns.put16(p, 40, 40001);
        Dns.put16(p, 42, 53);
        Dns.put16(p, 44, 8 + dns.length);
        System.arraycopy(dns, 0, p, 48, dns.length);
        return p;
    }

    @Test
    public void readsTheLookedUpName() {
        Dns.Query q = Dns.parseUdpDns(ipv4Udp(dnsQuery("WWW.Example.com"), 53), 28 + dnsQuery("WWW.Example.com").length);
        assertNotNull(q);
        assertEquals("www.example.com", q.name);
        assertEquals(40000, q.srcPort);
        assertEquals(12 + 17 + 4, q.questionEnd);
    }

    @Test
    public void ignoresWhatIsntALookup() {
        byte[] p = ipv4Udp(dnsQuery("example.com"), 443);
        assertNull(Dns.parseUdpDns(p, p.length));
        p = ipv4Udp(dnsQuery("example.com"), 53);
        p[9] = 6; // TCP
        assertNull(Dns.parseUdpDns(p, p.length));
        assertNull(Dns.parseUdpDns(new byte[] {0x45, 0, 0}, 3));
    }

    @Test
    public void blocksSitesAndSubdomainsOnly() {
        List<String> hosts = Arrays.asList("example.com", "reddit.com");
        assertTrue(Dns.isBlocked("example.com", hosts));
        assertTrue(Dns.isBlocked("www.example.com", hosts));
        assertTrue(Dns.isBlocked("old.reddit.com.", hosts));
        assertFalse(Dns.isBlocked("notexample.com", hosts));
        assertFalse(Dns.isBlocked("example.org", hosts));
    }

    @Test
    public void noSuchSiteKeepsTheQuestionAndDropsTheRest() {
        byte[] dns = dnsQuery("example.com");
        Dns.Query q = Dns.parseUdpDns(ipv4Udp(dns, 53), 28 + dns.length);
        byte[] r = Dns.nxdomain(q.dns, q.questionEnd);
        assertEquals(q.questionEnd, r.length);
        assertEquals(0x12, r[0]);
        assertEquals(0x34, r[1] & 0xFF);
        assertEquals(0x81, r[2] & 0xFF);  // response, RD kept
        assertEquals(0x83, r[3] & 0xFF);  // RA, NXDOMAIN
        assertEquals(1, Dns.u16(r, 4));
        assertEquals(0, Dns.u16(r, 10));  // the EDNS record is gone
        assertArrayEquals(Arrays.copyOfRange(dns, 12, q.questionEnd), Arrays.copyOfRange(r, 12, r.length));
    }

    @Test
    public void ipv4ReplyGoesBackToTheAsker() {
        byte[] dns = dnsQuery("example.com");
        Dns.Query q = Dns.parseUdpDns(ipv4Udp(dns, 53), 28 + dns.length);
        byte[] answer = Dns.nxdomain(q.dns, q.questionEnd);
        byte[] p = Dns.reply(q, answer);
        assertEquals(28 + answer.length, p.length);
        assertEquals(0, Dns.checksum(p, 0, 20, 0)); // header checksum checks out
        assertEquals(2, p[15]);                     // from the DNS address
        assertEquals(1, p[19]);                     // to the app's
        assertEquals(53, Dns.u16(p, 20));
        assertEquals(40000, Dns.u16(p, 22));
        assertEquals(8 + answer.length, Dns.u16(p, 24));
    }

    @Test
    public void ipv6ReplyHasAValidUdpChecksum() {
        byte[] dns = dnsQuery("example.com");
        byte[] in = ipv6Udp(dns);
        Dns.Query q = Dns.parseUdpDns(in, in.length);
        assertNotNull(q);
        assertEquals("example.com", q.name);
        byte[] answer = Dns.nxdomain(q.dns, q.questionEnd);
        byte[] p = Dns.reply(q, answer);
        int udpLen = 8 + answer.length;
        long sum = 0;
        for (int k = 8; k < 40; k += 2) sum += Dns.u16(p, k);
        sum += udpLen + 17;
        assertEquals(0, Dns.checksum(p, 40, udpLen, sum)); // verifies including the stored checksum
        assertEquals(2, p[23]);
        assertEquals(1, p[39]);
    }
}
