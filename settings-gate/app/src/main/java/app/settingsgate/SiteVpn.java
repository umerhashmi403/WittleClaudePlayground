package app.settingsgate;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.UserManager;
import android.util.Log;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Blocked sites for every app (2.11): a local VPN that carries only DNS. Settings Gate makes it the
 * phone's always-on VPN while any site is blocked, and switches VPN settings off, so it can't be
 * disconnected. A lookup for a blocked site (or any of its subdomains) gets "no such site";
 * everything else is passed to the network's own DNS server. No other traffic goes through it.
 *
 * Unlike Chrome's list this works by site name only: "example.com/path" entries are Chrome's alone,
 * and a blocked site in another app just fails to load, with no block page.
 */
public class SiteVpn extends VpnService {
    static final String ACTION_STOP = "app.settingsgate.SITE_VPN_STOP";
    private static final String TUN4 = "10.111.222.1";
    private static final String DNS4 = "10.111.222.2";
    private static final String TUN6 = "fd00:5347:7465::1";
    private static final String DNS6 = "fd00:5347:7465::2";
    private static final int UPSTREAM_TIMEOUT_MS = 4000;

    static volatile SiteVpn running;
    static final AtomicLong lookups = new AtomicLong();
    static final AtomicLong blocked = new AtomicLong();
    static final AtomicLong forwarded = new AtomicLong();
    static final AtomicLong failed = new AtomicLong();
    static volatile String lastError = "";
    private static volatile long lastErrorLog;
    static volatile String upstreamNow = "";

    private ParcelFileDescriptor tun;
    private FileOutputStream out;
    private Thread reader;
    private ExecutorService pool;

    // ---- control, from Sites.apply -------------------------------------------------------------

    /** The site names (no paths) that DNS can block. */
    static List<String> hosts(Context c) {
        List<String> out = new ArrayList<>();
        for (String s : Sites.sites(c)) if (s.indexOf('/') < 0) out.add(s);
        return out;
    }

    /**
     * Makes the filter the always-on VPN while any site name is blocked, with VPN settings locked,
     * and takes it all away when none is. Private DNS is held at automatic: a fixed private DNS
     * server would answer lookups outside the filter.
     */
    static void apply(Context c, boolean active) {
        DevicePolicyManager dpm = Gate.dpm(c);
        ComponentName admin = Gate.admin(c);
        String self = c.getPackageName();
        if (active) {
            Gate.step("site filter vpn", () -> {
                String cur = dpm.getAlwaysOnVpnPackage(admin);
                if (!self.equals(cur)) {
                    try {
                        dpm.setAlwaysOnVpnPackage(admin, self, false);
                        Log.w(Gate.TAG, "site filter: always-on VPN set (was " + cur + ")");
                    } catch (android.content.pm.PackageManager.NameNotFoundException e) {
                        Log.w(Gate.TAG, "site filter: always-on VPN refused", e);
                    }
                }
            });
            Gate.step("no vpn changes", () -> dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_VPN));
            if (Build.VERSION.SDK_INT >= 29) {
                Gate.step("private dns automatic", () -> {
                    if (dpm.getGlobalPrivateDnsMode(admin) != DevicePolicyManager.PRIVATE_DNS_MODE_OPPORTUNISTIC) {
                        dpm.setGlobalPrivateDnsModeOpportunistic(admin);
                        Log.w(Gate.TAG, "site filter: private DNS set to automatic");
                    }
                });
                Gate.step("no private dns changes", () -> dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_PRIVATE_DNS));
            }
            // Always-on starts it; this covers a filter that stopped and wasn't restarted.
            if (running == null && VpnService.prepare(c) == null) {
                Gate.step("start site filter", () -> c.startService(new Intent(c, SiteVpn.class)));
            }
        } else {
            Gate.step("vpn changes allowed", () -> {
                Bundle r = dpm.getUserRestrictions(admin);
                if (r != null && r.getBoolean(UserManager.DISALLOW_CONFIG_VPN)) {
                    dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_VPN);
                }
                if (r != null && r.getBoolean(UserManager.DISALLOW_CONFIG_PRIVATE_DNS)) {
                    dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_PRIVATE_DNS);
                }
            });
            Gate.step("site filter vpn off", () -> {
                if (self.equals(dpm.getAlwaysOnVpnPackage(admin))) {
                    try {
                        dpm.setAlwaysOnVpnPackage(admin, null, false);
                        Log.w(Gate.TAG, "site filter: always-on VPN cleared");
                    } catch (android.content.pm.PackageManager.NameNotFoundException e) {
                        Log.w(Gate.TAG, "site filter: couldn't clear the always-on VPN", e);
                    }
                }
            });
            SiteVpn r = running;
            if (r != null) r.shutdown();
        }
    }

    /** For the report and Blocker status. */
    static String state(Context c) {
        String always;
        try {
            always = Gate.dpm(c).getAlwaysOnVpnPackage(Gate.admin(c));
        } catch (RuntimeException e) {
            always = "?";
        }
        return "always-on VPN: " + (always == null ? "none" : always)
                + "; filter " + (running != null ? "running" : "not running")
                + "; lookups " + lookups.get() + ", blocked " + blocked.get()
                + ", passed on " + forwarded.get() + ", unanswered " + failed.get()
                + (lastError.isEmpty() ? "" : " (last: " + lastError + ")")
                + (upstreamNow.isEmpty() ? "" : "; upstream " + upstreamNow);
    }

    // ---- the service ---------------------------------------------------------------------------

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            shutdown();
            return START_NOT_STICKY;
        }
        if (!Gate.isDeviceOwner(this) || !Gate.hasPassword(this) || hosts(this).isEmpty()) {
            Log.w(Gate.TAG, "site filter: nothing to block, not starting");
            shutdown();
            return START_NOT_STICKY;
        }
        if (tun == null) establish();
        return START_STICKY;
    }

    private synchronized void establish() {
        Builder b = new Builder()
                .setSession("Settings Gate site filter")
                .addAddress(TUN4, 32)
                .addRoute(DNS4, 32)
                .addDnsServer(DNS4);
        try {
            b.addAddress(TUN6, 128).addRoute(DNS6, 128).addDnsServer(DNS6);
        } catch (IllegalArgumentException e) {
            Log.w(Gate.TAG, "site filter: no IPv6 DNS", e);
        }
        try {
            b.addDisallowedApplication(getPackageName()); // its own lookups go straight out
        } catch (Exception ignored) {
        }
        if (Build.VERSION.SDK_INT >= 29) {
            b.setBlocking(true);
            b.setMetered(false);
        }
        try {
            tun = b.establish();
        } catch (RuntimeException e) {
            Log.w(Gate.TAG, "site filter: couldn't start", e);
            tun = null;
        }
        if (tun == null) {
            Log.w(Gate.TAG, "site filter: Android didn't hand over the VPN");
            stopSelf();
            return;
        }
        out = new FileOutputStream(tun.getFileDescriptor());
        pool = Executors.newFixedThreadPool(4);
        running = this;
        Log.w(Gate.TAG, "site filter: running");
        ParcelFileDescriptor fd = tun;
        reader = new Thread(() -> readLoop(fd), "site-filter");
        reader.start();
    }

    synchronized void shutdown() {
        if (running == this) running = null;
        ParcelFileDescriptor t = tun;
        tun = null;
        if (t != null) {
            try {
                t.close();
            } catch (IOException ignored) {
            }
            Log.w(Gate.TAG, "site filter: stopped");
        }
        if (pool != null) pool.shutdownNow();
        stopSelf();
    }

    @Override
    public void onRevoke() {
        Log.w(Gate.TAG, "site filter: Android revoked the VPN");
        shutdown();
        super.onRevoke();
    }

    @Override
    public void onDestroy() {
        if (running == this) running = null;
        ParcelFileDescriptor t = tun;
        tun = null;
        if (t != null) {
            try {
                t.close();
            } catch (IOException ignored) {
            }
        }
        if (pool != null) pool.shutdownNow();
        super.onDestroy();
    }

    private void readLoop(ParcelFileDescriptor fd) {
        byte[] buf = new byte[32767];
        try (FileInputStream in = new FileInputStream(fd.getFileDescriptor())) {
            while (tun == fd) {
                int n = in.read(buf);
                if (n <= 0) {
                    if (n < 0) break;
                    continue;
                }
                byte[] pkt = new byte[n];
                System.arraycopy(buf, 0, pkt, 0, n);
                try {
                    handle(pkt);
                } catch (RuntimeException e) {
                    Log.w(Gate.TAG, "site filter: bad packet", e);
                }
            }
        } catch (IOException e) {
            if (tun == fd) Log.w(Gate.TAG, "site filter: read failed", e);
        }
    }

    private void handle(byte[] pkt) {
        Dns.Query q = Dns.parseUdpDns(pkt, pkt.length);
        if (q == null) return; // not a DNS lookup over UDP: dropped (only DNS is routed here)
        lookups.incrementAndGet();
        if (Dns.isBlocked(q.name, hosts(this))) {
            blocked.incrementAndGet();
            write(Dns.reply(q, Dns.nxdomain(q.dns, q.questionEnd)));
            return;
        }
        ExecutorService p = pool;
        if (p == null || p.isShutdown()) return;
        try {
            p.execute(() -> forward(q));
        } catch (RuntimeException ignored) {
        }
    }

    private void forward(Dns.Query q) {
        for (InetAddress server : upstream()) {
            try (DatagramSocket s = new DatagramSocket()) {
                protect(s);
                s.setSoTimeout(UPSTREAM_TIMEOUT_MS);
                s.send(new DatagramPacket(q.dns, q.dns.length, server, 53));
                byte[] resp = new byte[4096];
                DatagramPacket in = new DatagramPacket(resp, resp.length);
                s.receive(in);
                byte[] dns = new byte[in.getLength()];
                System.arraycopy(resp, 0, dns, 0, dns.length);
                write(Dns.reply(q, dns));
                forwarded.incrementAndGet();
                return;
            } catch (IOException | RuntimeException e) {
                lastError = server.getHostAddress() + ": " + e;
            }
        }
        failed.incrementAndGet();
        long now = System.currentTimeMillis();
        if (now - lastErrorLog > 60_000) { // at most once a minute
            lastErrorLog = now;
            Log.w(Gate.TAG, "site filter: no DNS server answered " + q.name + " (" + lastError + ")");
        }
    }

    private void write(byte[] pkt) {
        FileOutputStream o = out;
        if (o == null || pkt == null) return;
        synchronized (this) {
            try {
                o.write(pkt);
            } catch (IOException ignored) {
            }
        }
    }

    /** The network's own DNS servers (not this VPN's), then two public ones. */
    private List<InetAddress> upstream() {
        List<InetAddress> out = new ArrayList<>();
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            Network n = cm.getActiveNetwork(); // Settings Gate itself is outside the VPN
            LinkProperties lp = n == null ? null : cm.getLinkProperties(n);
            if (lp != null) {
                for (InetAddress a : lp.getDnsServers()) {
                    String h = a.getHostAddress();
                    if (h != null && !h.equals(DNS4) && !h.toLowerCase(Locale.ROOT).startsWith("fd00:5347")) out.add(a);
                }
            }
        } catch (RuntimeException ignored) {
        }
        try {
            out.add(InetAddress.getByName("8.8.8.8"));
            out.add(InetAddress.getByName("1.1.1.1"));
        } catch (IOException ignored) {
        }
        StringBuilder sb = new StringBuilder();
        for (InetAddress a : out) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(a.getHostAddress());
        }
        upstreamNow = sb.toString();
        return out;
    }
}
