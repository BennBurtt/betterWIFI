package fr.benjaminmartin.wifidiag;

import android.net.LinkProperties;
import android.net.Network;
import android.net.RouteInfo;
import android.net.wifi.WifiManager;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.net.ConnectException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests réseau. Chaque test est lié explicitement au réseau Wi-Fi (Network.bindSocket),
 * pour ne jamais passer par les données mobiles, même si le téléphone a basculé dessus.
 * Retour : latence en ms, -1 en cas d'échec.
 */
final class Net {
    static final InetAddress CLOUDFLARE = ip(1, 1, 1, 1);
    static final InetAddress GOOGLE = ip(8, 8, 8, 8);

    private static final String[] HOSTS = {
            "www.google.com", "www.wikipedia.org", "www.apple.com",
            "www.samsung.com", "www.cloudflare.com", "www.lemonde.fr"
    };
    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final AtomicInteger HOST_IDX = new AtomicInteger();
    private static final Random RNG = new Random();

    private Net() {}

    static InetAddress ip(int a, int b, int c, int d) {
        try {
            return InetAddress.getByAddress(new byte[]{(byte) a, (byte) b, (byte) c, (byte) d});
        } catch (UnknownHostException e) {
            throw new RuntimeException(e);
        }
    }

    static String nextHost() {
        return HOSTS[Math.floorMod(HOST_IDX.getAndIncrement(), HOSTS.length)];
    }

    /** Passerelle (la box) du Wi-Fi. */
    static InetAddress gateway(LinkProperties lp, WifiManager wm) {
        if (lp != null) {
            for (RouteInfo r : lp.getRoutes()) {
                InetAddress g = r.getGateway();
                if (r.isDefaultRoute() && g instanceof Inet4Address && !g.isAnyLocalAddress()) return g;
            }
        }
        try {
            @SuppressWarnings("deprecation")
            int gi = wm.getDhcpInfo().gateway;
            if (gi != 0) return ip(gi & 0xff, (gi >> 8) & 0xff, (gi >> 16) & 0xff, (gi >>> 24) & 0xff);
        } catch (Exception ignored) {
        }
        return null;
    }

    /** Serveur DNS annoncé par le Wi-Fi (souvent la box elle-même). */
    static InetAddress dnsServer(LinkProperties lp) {
        if (lp == null) return null;
        List<InetAddress> list = lp.getDnsServers();
        for (InetAddress a : list) if (a instanceof Inet4Address) return a;
        return list.isEmpty() ? null : list.get(0);
    }

    /**
     * Ping ICMP sans root (socket "ping" du noyau).
     * Lance UnsupportedOperationException si le téléphone refuse ce type de socket.
     */
    static double icmp(Network n, InetAddress addr, int timeoutMs) {
        boolean v6 = addr instanceof Inet6Address;
        FileDescriptor fd;
        try {
            fd = Os.socket(v6 ? OsConstants.AF_INET6 : OsConstants.AF_INET, OsConstants.SOCK_DGRAM,
                    v6 ? OsConstants.IPPROTO_ICMPV6 : OsConstants.IPPROTO_ICMP);
        } catch (ErrnoException e) {
            throw new UnsupportedOperationException("ICMP indisponible : " + e.getMessage());
        }
        try {
            n.bindSocket(fd);
            int sq = SEQ.incrementAndGet() & 0xffff;
            byte[] pkt = new byte[24];
            pkt[0] = (byte) (v6 ? 128 : 8); // echo request ; identifiant et somme de contrôle remplis par le noyau
            pkt[6] = (byte) (sq >> 8);
            pkt[7] = (byte) sq;
            for (int i = 8; i < pkt.length; i++) pkt[i] = (byte) i;
            long t0 = System.nanoTime();
            Os.sendto(fd, pkt, 0, pkt.length, 0, addr, 0);
            long deadline = t0 + timeoutMs * 1_000_000L;
            byte[] buf = new byte[1500];
            StructPollfd p = new StructPollfd();
            p.fd = fd;
            p.events = (short) OsConstants.POLLIN;
            while (true) {
                int left = (int) ((deadline - System.nanoTime()) / 1_000_000L);
                if (left <= 0) return -1;
                p.revents = 0;
                if (Os.poll(new StructPollfd[]{p}, left) <= 0) continue;
                int r = Os.recvfrom(fd, buf, 0, buf.length, 0, null);
                long t1 = System.nanoTime();
                int type = buf[0] & 0xff;
                int rseq = ((buf[6] & 0xff) << 8) | (buf[7] & 0xff);
                if (r >= 8 && type == (v6 ? 129 : 0) && rseq == sq) return (t1 - t0) / 1e6;
            }
        } catch (Exception e) {
            return -1;
        } finally {
            try {
                Os.close(fd);
            } catch (Exception ignored) {
            }
        }
    }

    /** Connexion TCP : un refus (RST) prouve aussi que l'appareil a répondu. */
    static double tcp(Network n, InetAddress addr, int port, int timeoutMs) {
        Socket s = new Socket();
        long t0 = 0;
        try {
            n.bindSocket(s);
            t0 = System.nanoTime();
            s.connect(new InetSocketAddress(addr, port), timeoutMs);
            return (System.nanoTime() - t0) / 1e6;
        } catch (ConnectException e) {
            String m = String.valueOf(e.getMessage());
            if (t0 != 0 && m.contains("ECONNREFUSED")) return (System.nanoTime() - t0) / 1e6;
            return -1;
        } catch (Exception e) {
            return -1;
        } finally {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** Requête DNS (enregistrement A) envoyée directement à un serveur, sans cache Android. */
    static double dns(Network n, InetAddress server, String host, int timeoutMs) {
        DatagramSocket ds = null;
        try {
            ds = new DatagramSocket();
            n.bindSocket(ds);
            int id = RNG.nextInt(0x10000);
            byte[] q = query(id, host);
            long t0 = System.nanoTime();
            ds.send(new DatagramPacket(q, q.length, server, 53));
            long deadline = t0 + timeoutMs * 1_000_000L;
            byte[] buf = new byte[1500];
            while (true) {
                int left = (int) ((deadline - System.nanoTime()) / 1_000_000L);
                if (left <= 0) return -1;
                ds.setSoTimeout(left);
                DatagramPacket r = new DatagramPacket(buf, buf.length);
                ds.receive(r);
                int rid = ((buf[0] & 0xff) << 8) | (buf[1] & 0xff);
                if (r.getLength() >= 12 && rid == id && (buf[2] & 0x80) != 0) {
                    int rcode = buf[3] & 0x0f;
                    return rcode == 0 ? (System.nanoTime() - t0) / 1e6 : -1;
                }
            }
        } catch (Exception e) {
            return -1;
        } finally {
            if (ds != null) ds.close();
        }
    }

    private static byte[] query(int id, String host) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(id >> 8);
        b.write(id & 0xff);
        b.write(0x01); // récursion demandée
        b.write(0x00);
        b.write(0);
        b.write(1); // 1 question
        for (int i = 0; i < 6; i++) b.write(0);
        for (String label : host.split("\\.")) {
            byte[] l = label.getBytes(StandardCharsets.US_ASCII);
            b.write(l.length);
            b.write(l, 0, l.length);
        }
        b.write(0);
        b.write(0);
        b.write(1); // type A
        b.write(0);
        b.write(1); // classe IN
        return b.toByteArray();
    }

    /** Même test que celui d'Android pour décider si le Wi-Fi « a internet » (DNS + TCP + HTTP). */
    static double http204(Network n, int timeoutMs, String[] note) {
        HttpURLConnection c = null;
        try {
            long t0 = System.nanoTime();
            c = (HttpURLConnection) n.openConnection(new URL("http://connectivitycheck.gstatic.com/generate_204"));
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setUseCaches(false);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("Connection", "close");
            c.setRequestProperty("User-Agent", "betterWIFI/1.2");
            int code = c.getResponseCode();
            double ms = (System.nanoTime() - t0) / 1e6;
            if (code == 204) return ms;
            note[0] = "réponse HTTP " + code + (code >= 300 && code < 400 ? " (redirection : portail captif ?)" : "");
            return -1;
        } catch (Exception e) {
            note[0] = err(e);
            return -1;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    static String err(Exception e) {
        if (e instanceof UnknownHostException) return "nom introuvable (DNS)";
        if (e instanceof SocketTimeoutException) return "délai dépassé";
        if (e instanceof ConnectException) return "connexion impossible";
        if (e instanceof javax.net.ssl.SSLException) return "erreur de sécurité TLS";
        String m = e.getMessage();
        if (m != null && m.length() > 60) m = m.substring(0, 60);
        return e.getClass().getSimpleName() + (m == null ? "" : " : " + m);
    }
}
