package app.settingsgate;

import java.util.List;
import java.util.Locale;

/**
 * The packet work behind the site filter (2.11), kept free of Android so it can be unit-tested:
 * reading a DNS lookup out of an IPv4 or IPv6 UDP packet, deciding whether its site is blocked,
 * and wrapping an answer back into a packet for the VPN.
 */
final class Dns {
    private Dns() {}

    /** One DNS lookup that came in through the VPN. */
    static final class Query {
        int version;
        byte[] src;   // the asking app's address
        byte[] dst;   // the DNS server address it asked (the VPN's)
        int srcPort;
        byte[] dns;   // the DNS message itself
        String name;  // the looked-up name, lower case, no trailing dot
        int questionEnd; // offset in dns just past the first question
    }

    /** The lookup in an IP packet, or null when it isn't a UDP packet to port 53. */
    static Query parseUdpDns(byte[] p, int len) {
        if (len < 1) return null;
        int v = (p[0] >> 4) & 0xF;
        int udp;
        Query q = new Query();
        q.version = v;
        if (v == 4) {
            if (len < 20) return null;
            int ihl = (p[0] & 0xF) * 4;
            int total = u16(p, 2);
            if (ihl < 20 || total > len || total < ihl + 8) return null;
            if ((p[9] & 0xFF) != 17) return null;
            if ((u16(p, 6) & 0x3FFF) != 0) return null; // fragments: not for us
            q.src = slice(p, 12, 4);
            q.dst = slice(p, 16, 4);
            udp = ihl;
            len = total;
        } else if (v == 6) {
            if (len < 48) return null;
            if ((p[6] & 0xFF) != 17) return null; // extension headers aren't used for DNS
            int payload = u16(p, 4);
            if (40 + payload > len) return null;
            q.src = slice(p, 8, 16);
            q.dst = slice(p, 24, 16);
            udp = 40;
            len = 40 + payload;
        } else {
            return null;
        }
        if (len < udp + 8) return null;
        if (u16(p, udp + 2) != 53) return null;
        q.srcPort = u16(p, udp);
        int ulen = u16(p, udp + 4);
        int end = Math.min(len, udp + Math.max(ulen, 8));
        if (end - (udp + 8) < 12) return null;
        q.dns = slice(p, udp + 8, end - (udp + 8));
        if (!readQuestion(q)) return null;
        return q;
    }

    private static boolean readQuestion(Query q) {
        byte[] d = q.dns;
        if (u16(d, 4) < 1) return false; // no question
        if ((d[2] & 0x80) != 0) return false; // a response, not a lookup
        StringBuilder name = new StringBuilder();
        int i = 12;
        while (true) {
            if (i >= d.length) return false;
            int l = d[i] & 0xFF;
            if (l == 0) {
                i++;
                break;
            }
            if ((l & 0xC0) != 0) return false; // no compression in a question
            if (i + 1 + l > d.length) return false;
            if (name.length() > 0) name.append('.');
            for (int k = 0; k < l; k++) name.append((char) (d[i + 1 + k] & 0xFF));
            i += 1 + l;
            if (name.length() > 255) return false;
        }
        if (i + 4 > d.length) return false;
        q.questionEnd = i + 4;
        q.name = name.toString().toLowerCase(Locale.ROOT);
        return true;
    }

    /** True when the name is a blocked site or one of its subdomains. */
    static boolean isBlocked(String name, List<String> hosts) {
        if (name == null || name.isEmpty()) return false;
        String n = name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
        for (String h : hosts) {
            if (n.equals(h) || n.endsWith("." + h)) return true;
        }
        return false;
    }

    /** "No such site" for the lookup: its header and question, nothing else. */
    static byte[] nxdomain(byte[] query, int questionEnd) {
        byte[] r = slice(query, 0, questionEnd);
        r[2] = (byte) ((query[2] & 0x79) | 0x80); // QR=1, keep opcode and RD, clear AA and TC
        r[3] = (byte) 0x83;                        // RA=1, RCODE=3 (NXDOMAIN)
        r[4] = 0;
        r[5] = 1;                                  // one question
        for (int k = 6; k < 12; k++) r[k] = 0;     // no answers, authority or additional records
        return r;
    }

    /** The answer, wrapped in a UDP packet from the DNS server back to the app that asked. */
    static byte[] reply(Query q, byte[] dns) {
        if (dns == null) return null;
        int udpLen = 8 + dns.length;
        if (q.version == 4) {
            byte[] p = new byte[20 + udpLen];
            p[0] = 0x45;
            put16(p, 2, p.length);
            put16(p, 6, 0x4000); // don't fragment
            p[8] = 64;
            p[9] = 17;
            System.arraycopy(q.dst, 0, p, 12, 4);
            System.arraycopy(q.src, 0, p, 16, 4);
            put16(p, 10, checksum(p, 0, 20, 0));
            put16(p, 20, 53);
            put16(p, 22, q.srcPort);
            put16(p, 24, udpLen);
            // UDP checksum 0: optional over IPv4
            System.arraycopy(dns, 0, p, 28, dns.length);
            return p;
        }
        byte[] p = new byte[40 + udpLen];
        p[0] = 0x60;
        put16(p, 4, udpLen);
        p[6] = 17;
        p[7] = 64;
        System.arraycopy(q.dst, 0, p, 8, 16);
        System.arraycopy(q.src, 0, p, 24, 16);
        put16(p, 40, 53);
        put16(p, 42, q.srcPort);
        put16(p, 44, udpLen);
        System.arraycopy(dns, 0, p, 48, dns.length);
        // IPv6 needs the UDP checksum: over a pseudo-header of the addresses, length and protocol.
        long sum = 0;
        for (int k = 8; k < 40; k += 2) sum += u16(p, k);
        sum += udpLen;
        sum += 17;
        int c = checksum(p, 40, udpLen, sum);
        if (c == 0) c = 0xFFFF;
        put16(p, 46, c);
        return p;
    }

    static int checksum(byte[] p, int off, int len, long start) {
        long sum = start;
        int i = off;
        for (; i + 1 < off + len; i += 2) sum += u16(p, i);
        if (i < off + len) sum += (p[i] & 0xFF) << 8;
        while ((sum >> 16) != 0) sum = (sum & 0xFFFF) + (sum >> 16);
        return (int) (~sum & 0xFFFF);
    }

    static int u16(byte[] p, int i) {
        return ((p[i] & 0xFF) << 8) | (p[i + 1] & 0xFF);
    }

    static void put16(byte[] p, int i, int v) {
        p[i] = (byte) (v >> 8);
        p[i + 1] = (byte) v;
    }

    static byte[] slice(byte[] p, int off, int len) {
        byte[] r = new byte[len];
        System.arraycopy(p, off, r, 0, len);
        return r;
    }
}
