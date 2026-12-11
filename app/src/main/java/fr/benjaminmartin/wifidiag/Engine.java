package fr.benjaminmartin.wifidiag;

import android.content.ContentValues;
import android.content.Context;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.MediaStore;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static fr.benjaminmartin.wifidiag.Fmt.FR;
import static fr.benjaminmartin.wifidiag.MainActivity.BAD;
import static fr.benjaminmartin.wifidiag.MainActivity.BLUE;
import static fr.benjaminmartin.wifidiag.MainActivity.GOOD;
import static fr.benjaminmartin.wifidiag.MainActivity.PURPLE;
import static fr.benjaminmartin.wifidiag.MainActivity.SUB;
import static fr.benjaminmartin.wifidiag.MainActivity.WARN;

/**
 * Moteur de mesure. Il vit tant que le processus vit et tourne dans le service de premier plan :
 * les mesures continuent appli fermée et écran éteint. Toutes les méthodes s'appellent sur le thread principal.
 */
final class Engine {
    static final long INTERVAL_MS = 3000;
    static final int MAX_SAMPLES = 12000; // 10 h de mesures
    static final int MAX_EVENTS = 1500;

    static final class Ev {
        final long time;
        final int color;
        final String msg;

        Ev(long time, int color, String msg) {
            this.time = time;
            this.color = color;
            this.msg = msg;
        }
    }

    interface Listener {
        void changed();
    }

    interface Notifier {
        void status(String text);

        void alert(String title, String text);
    }

    interface SavedCallback {
        void done(Uri uri);
    }

    private static Engine instance;

    static synchronized Engine get(Context c) {
        if (instance == null) instance = new Engine(c.getApplicationContext());
        return instance;
    }

    final Context ctx;
    final ConnectivityManager cm;
    final WifiManager wm;
    final PowerManager pm;
    final Handler ui = new Handler(Looper.getMainLooper());
    final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss", FR);

    // État réseau, mis à jour par les rappels système
    volatile Network wifiNet;
    volatile LinkProperties wifiLp;
    volatile NetworkCapabilities wifiCaps;

    // Données (thread principal uniquement)
    final ArrayList<Sample> samples = new ArrayList<>();
    final ArrayList<Ev> events = new ArrayList<>();
    final Analyzer.Counters counters = new Analyzer.Counters();
    String scanReport, speedReport;
    long startedAt = 0;
    private Boolean lastValidated = null;
    private boolean lastPortal = false;
    private String lastDefault = null;
    private String lastState = null;
    private Boolean lastScreen = null;
    private Sample lastConnected = null;

    // Exécution
    private final ExecutorService probeExec = Executors.newCachedThreadPool(); // un test bloqué ne retarde pas les suivants
    private final ExecutorService miscExec = Executors.newSingleThreadExecutor();
    private final ExecutorService ioExec = Executors.newSingleThreadExecutor();
    private ExecutorService loopExec;
    volatile boolean running = false;
    volatile boolean appVisible = false;
    volatile boolean lowLatency = false;
    private WifiManager.WifiLock lowLatLock;
    boolean speedRunning = false;

    // Méthodes de test adaptatives
    private volatile boolean icmpAvailable = true;
    volatile boolean gwUseTcp = false;
    private volatile boolean gwIcmpEverOk = false;
    private volatile int gwIcmpAttempts = 0;
    private volatile int gwTcpPort = 80;

    // Fichier d'analyse (analysisUri : thread ioExec uniquement)
    private Uri analysisUri;
    volatile String analysisName = null;
    volatile long lastSaveAt = 0;
    long lastSavedOkAt = 0;

    // Notifications
    private Listener listener;
    private Notifier notifier;
    private long lastAlertAt = 0;
    private boolean latencyAlerted = false;

    private ConnectivityManager.NetworkCallback wifiCb;

    private Engine(Context c) {
        ctx = c;
        System.setProperty("http.keepAlive", "false");
        cm = c.getSystemService(ConnectivityManager.class);
        wm = c.getSystemService(WifiManager.class);
        pm = c.getSystemService(PowerManager.class);
        registerWifiCallback();
        registerDefaultCallback();
    }

    void setListener(Listener l) {
        listener = l;
    }

    void setNotifier(Notifier n) {
        notifier = n;
    }

    private void changed() {
        if (listener != null) listener.changed();
    }

    // ------------------------------------------------------------------ rappels système

    /** À rappeler après l'octroi de la localisation, pour obtenir le nom du réseau et l'identifiant de borne. */
    void reRegisterWifi() {
        try {
            cm.unregisterNetworkCallback(wifiCb);
        } catch (Exception ignored) {
        }
        registerWifiCallback();
    }

    private void registerWifiCallback() {
        NetworkRequest req = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build();
        wifiCb = new ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
            @Override
            public void onAvailable(Network n) {
                boolean known = n.equals(wifiNet);
                wifiNet = n;
                if (!known) ui.post(() -> event(GOOD, "Wi-Fi connecté"));
            }

            @Override
            public void onLost(Network n) {
                if (n.equals(wifiNet)) {
                    wifiNet = null;
                    wifiCaps = null;
                    wifiLp = null;
                }
                ui.post(() -> {
                    lastValidated = null;
                    if (running) {
                        counters.lost++;
                        alert("Wi-Fi déconnecté");
                    }
                    event(BAD, "Wi-Fi DÉCONNECTÉ");
                    changed();
                });
            }

            @Override
            public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
                wifiNet = n;
                wifiCaps = c;
                final boolean v = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                final boolean portal = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
                ui.post(() -> {
                    if (lastValidated == null) {
                        if (v) event(GOOD, "Android : accès internet validé");
                    } else if (lastValidated != v) {
                        if (v) {
                            event(GOOD, "Android : accès internet validé");
                        } else {
                            if (running) {
                                counters.unvalidated++;
                                alert("Android : ce Wi-Fi n'a plus internet");
                            }
                            event(BAD, "Android : ce Wi-Fi n'a plus accès à internet (« pas d'internet »)");
                        }
                    }
                    lastValidated = v;
                    if (portal && !lastPortal) event(WARN, "Portail captif détecté (page de connexion à valider)");
                    lastPortal = portal;
                });
            }

            @Override
            public void onLinkPropertiesChanged(Network n, LinkProperties lp) {
                wifiLp = lp;
            }
        };
        cm.registerNetworkCallback(req, wifiCb);
    }

    private void registerDefaultCallback() {
        cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
            @Override
            public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
                final String t = transportName(c);
                ui.post(() -> {
                    if (t.equals(lastDefault)) return;
                    if (lastDefault == null) {
                        event(SUB, "Connexion utilisée : " + t);
                    } else {
                        boolean toMobile = t.equals("données mobiles") && "Wi-Fi".equals(lastDefault);
                        if (toMobile && running) {
                            counters.toMobile++;
                            alert("Le téléphone est passé sur les données mobiles");
                        }
                        event(toMobile ? BAD : SUB, "Connexion utilisée : " + lastDefault + " → " + t);
                    }
                    lastDefault = t;
                });
            }

            @Override
            public void onLost(Network n) {
                ui.postDelayed(() -> {
                    if (cm.getActiveNetwork() == null && !"aucune".equals(lastDefault)) {
                        event(BAD, "Aucune connexion active (ni Wi-Fi ni mobile)");
                        lastDefault = "aucune";
                    }
                }, 1500);
            }
        });
    }

    static String transportName(NetworkCapabilities c) {
        if (c == null) return "aucune";
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return "VPN";
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "Wi-Fi";
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return "données mobiles";
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "Ethernet";
        return "autre";
    }

    // ------------------------------------------------------------------ marche / arrêt

    void start() {
        if (running) return;
        running = true;
        if (startedAt == 0) startedAt = System.currentTimeMillis();
        loopExec = Executors.newSingleThreadExecutor();
        loopExec.execute(this::loop);
        event(SUB, "Mesures démarrées (toutes les 3 s, aussi appli fermée et écran éteint)");
        changed();
    }

    void stop() {
        if (!running) return;
        running = false;
        if (loopExec != null) {
            loopExec.shutdownNow();
            loopExec = null;
        }
        if (lowLatency) toggleLowLatency();
        event(SUB, "Mesures arrêtées");
        saveAnalysis(null);
        changed();
    }

    void clear() {
        samples.clear();
        events.clear();
        counters.reset();
        lastState = null;
        lastConnected = null;
        lastScreen = null;
        latencyAlerted = false;
        startedAt = System.currentTimeMillis();
        ioExec.execute(() -> {
            analysisUri = null;
            analysisName = null;
        });
        event(SUB, "Mesures effacées : la prochaine sauvegarde crée un nouveau fichier");
        changed();
    }

    // ------------------------------------------------------------------ boucle de mesure

    private void loop() {
        while (running && !Thread.currentThread().isInterrupted()) {
            long t0 = SystemClock.elapsedRealtime();
            final Sample s = takeSample();
            if (!running || Thread.currentThread().isInterrupted()) return;
            ui.post(() -> addSample(s));
            long wait = INTERVAL_MS - (SystemClock.elapsedRealtime() - t0);
            if (wait > 0) {
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    @SuppressWarnings("deprecation")
    private Sample takeSample() {
        Sample s = new Sample();
        s.time = System.currentTimeMillis();
        s.screenOn = pm.isInteractive();
        s.appVisible = appVisible;
        s.lowLatency = lowLatency && s.appVisible && s.screenOn;
        final Network n = wifiNet;
        NetworkCapabilities caps = wifiCaps;
        LinkProperties lp = wifiLp;
        try {
            Network act = cm.getActiveNetwork();
            NetworkCapabilities ac = act == null ? null : cm.getNetworkCapabilities(act);
            s.defaultWifi = ac != null && ac.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        } catch (Exception ignored) {
        }
        s.connected = n != null;
        if (!s.connected) return s;
        s.validated = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        try {
            WifiInfo wi = wm.getConnectionInfo();
            if (wi != null && wi.getRssi() > -127) {
                s.rssi = wi.getRssi();
                s.txLink = wi.getTxLinkSpeedMbps();
                s.rxLink = wi.getRxLinkSpeedMbps();
                s.freq = wi.getFrequency();
                s.bssid = wi.getBSSID();
            }
        } catch (Exception ignored) {
        }

        final InetAddress gw = Net.gateway(lp, wm);
        final InetAddress dns = Net.dnsServer(lp);
        final String[] note = new String[1];
        Future<Double> fGw = probeExec.submit(() -> probeGateway(n, gw));
        Future<Double> fNet = probeExec.submit(() -> probeInternet(n));
        Future<Double> fDnsBox = probeExec.submit(() -> dns == null ? -2.0 : Net.dns(n, dns, Net.nextHost(), 1500));
        Future<Double> fDnsPub = probeExec.submit(() -> Net.dns(n, Net.CLOUDFLARE, Net.nextHost(), 1500));
        Future<Double> fHttp = probeExec.submit(() -> Net.http204(n, 3000, note));
        s.gw = result(fGw);
        s.net = result(fNet);
        s.dnsBox = result(fDnsBox);
        s.dnsPub = result(fDnsPub);
        s.http = result(fHttp);
        s.httpNote = note[0];
        return s;
    }

    private static double result(Future<Double> f) {
        try {
            Double v = f.get(8, TimeUnit.SECONDS);
            return v == null ? -1 : v;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -2;
        } catch (Exception e) {
            f.cancel(true);
            return -1;
        }
    }

    private double probeGateway(Network n, InetAddress gw) {
        if (gw == null) return -2;
        if (!gwUseTcp && icmpAvailable) {
            try {
                double ms = Net.icmp(n, gw, 1000);
                gwIcmpAttempts++;
                if (ms >= 0) {
                    gwIcmpEverOk = true;
                    return ms;
                }
                if (!gwIcmpEverOk && gwIcmpAttempts >= 3) {
                    // La box ignore peut-être le ping : on vérifie en TCP avant de conclure.
                    double t = Net.tcp(n, gw, 80, 1000);
                    int port = 80;
                    if (t < 0) {
                        t = Net.tcp(n, gw, 53, 1000);
                        port = 53;
                    }
                    if (t >= 0) {
                        gwTcpPort = port;
                        gwUseTcp = true;
                        ui.post(() -> event(SUB, "La box ne répond pas au ping : elle est testée en TCP (port " + gwTcpPort + ")"));
                        return t;
                    }
                }
                return -1;
            } catch (UnsupportedOperationException e) {
                icmpAvailable = false;
                ui.post(() -> event(SUB, "Ping ICMP indisponible sur ce téléphone : tests en TCP"));
            }
        }
        return Net.tcp(n, gw, gwTcpPort, 1000);
    }

    private double probeInternet(Network n) {
        if (icmpAvailable) {
            try {
                double ms = Net.icmp(n, Net.CLOUDFLARE, 1000);
                if (ms >= 0) return ms;
                return Net.icmp(n, Net.GOOGLE, 1000);
            } catch (UnsupportedOperationException e) {
                icmpAvailable = false;
            }
        }
        double t = Net.tcp(n, Net.CLOUDFLARE, 443, 1500);
        if (t < 0) t = Net.tcp(n, Net.GOOGLE, 443, 1500);
        return t;
    }

    private void addSample(Sample s) {
        if (!running) return;
        samples.add(s);
        if (samples.size() > MAX_SAMPLES) samples.remove(0);
        if (s.http == -1 && s.httpNote != null) counters.lastHttpNote = s.httpNote;

        if (lastScreen != null && lastScreen != s.screenOn) event(SUB, s.screenOn ? "Écran allumé" : "Écran éteint");
        lastScreen = s.screenOn;

        if (s.connected) {
            Sample p = lastConnected;
            if (p != null && p.bssid != null && s.bssid != null && !s.bssid.equalsIgnoreCase(p.bssid)) {
                counters.bssidChanges++;
                event(WARN, "Changement de borne : " + p.bssid + " → " + s.bssid);
            }
            if (p != null && Fmt.bandId(p.freq) != 0 && Fmt.bandId(s.freq) != 0 && Fmt.bandId(p.freq) != Fmt.bandId(s.freq)) {
                counters.bandChanges++;
                event(WARN, "Changement de bande : " + Fmt.band(p.freq) + " → " + Fmt.band(s.freq));
            }
            lastConnected = s;
        }

        // Journal des changements d'état (avec le signal au même moment)
        String st;
        int col;
        if (!s.connected) {
            st = "absent";
            col = SUB;
        } else if (s.gw == -1) {
            st = "Box injoignable";
            col = BAD;
        } else if (s.net == -1) {
            st = "Internet injoignable (la box répond)";
            col = WARN;
        } else if (s.dnsBox == -1 && s.http == -1) {
            st = "Résolution DNS en échec";
            col = PURPLE;
        } else if (s.http == -1) {
            st = "Accès web en échec" + (s.httpNote != null ? " : " + s.httpNote : "");
            col = PURPLE;
        } else {
            st = "Tout répond";
            col = GOOD;
        }
        if (!st.equals(lastState)) {
            boolean firstOk = lastState == null && st.equals("Tout répond");
            if (s.connected && !firstOk) {
                String ctxt = (s.rssi != Integer.MIN_VALUE ? "signal " + s.rssi + " dBm" : "")
                        + (s.screenOn ? "" : ", écran éteint") + (s.defaultWifi ? "" : ", téléphone sur mobile");
                event(col, st + (ctxt.isEmpty() ? "" : " (" + ctxt + ")"));
                if (col != GOOD) alert(st + (s.rssi != Integer.MIN_VALUE ? " (signal " + s.rssi + " dBm)" : ""));
            }
            lastState = st;
        }

        checkLatencyAlert();
        if (samples.size() >= 10 && System.currentTimeMillis() - lastSaveAt > 60_000) saveAnalysis(null);
        if (notifier != null) notifier.status(statusLine(s));
        changed();
    }

    private void checkLatencyAlert() {
        int from = Math.max(0, samples.size() - 20);
        ArrayList<Double> v = new ArrayList<>();
        for (int i = from; i < samples.size(); i++) if (samples.get(i).gw >= 0) v.add(samples.get(i).gw);
        if (v.size() < 15) return;
        Collections.sort(v);
        double med = v.get((v.size() - 1) / 2);
        if (!latencyAlerted && med >= 30) {
            latencyAlerted = true;
            event(WARN, "Délai vers la box élevé : médiane " + Fmt.ms(med) + " ms sur la dernière minute (normal : 1 à 5 ms)");
            if (notifier != null) {
                notifier.alert("Délai Wi-Fi élevé", "Ton téléphone met " + Fmt.ms(med) + " ms à joindre la box (normal : 1 à 5 ms). C'est noté dans le fichier d'analyse.");
            }
        } else if (latencyAlerted && med <= 15) {
            latencyAlerted = false;
            event(GOOD, "Délai vers la box redevenu normal (" + Fmt.ms(med) + " ms)");
        }
    }

    /** Alerte de coupure, seulement quand l'appli n'est pas à l'écran, au plus une par minute. */
    private void alert(String what) {
        if (notifier == null || appVisible) return;
        long now = System.currentTimeMillis();
        if (now - lastAlertAt < 60_000) return;
        lastAlertAt = now;
        notifier.alert("Problème Wi-Fi à " + clock.format(new Date(now)),
                what + ". C'est enregistré dans le fichier d'analyse.");
    }

    private String statusLine(Sample s) {
        int inc = Analyzer.incidents(samples).size();
        if (!s.connected) return "Wi-Fi absent · " + inc + " incident(s) · " + samples.size() + " mesures";
        return "Box " + Fmt.ms(s.gw) + " ms · Internet " + Fmt.ms(s.net) + " ms · Web " + Fmt.ms(s.http) + " ms\n"
                + inc + " incident(s) · " + samples.size() + " mesures · signal " + (s.rssi == Integer.MIN_VALUE ? "?" : s.rssi + " dBm");
    }

    // ------------------------------------------------------------------ actions

    void toggleLowLatency() {
        if (lowLatLock == null) {
            lowLatLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "betterWIFI:basseLatence");
            lowLatLock.setReferenceCounted(false);
        }
        lowLatency = !lowLatency;
        if (lowLatency) lowLatLock.acquire();
        else if (lowLatLock.isHeld()) lowLatLock.release();
        event(BLUE, lowLatency
                ? "Mode basse latence ACTIVÉ (actif seulement appli ouverte et écran allumé)"
                : "Mode basse latence désactivé");
        changed();
    }

    /** Lance un scan ; le résultat arrive dans scanReport. Retourne false si Android refuse un nouveau scan. */
    @SuppressWarnings("deprecation")
    boolean scan() {
        boolean started = false;
        try {
            started = wm.startScan();
        } catch (Exception ignored) {
        }
        ui.postDelayed(() -> {
            List<ScanResult> res;
            try {
                res = wm.getScanResults();
            } catch (SecurityException e) {
                scanReport = "Permission refusée.";
                changed();
                return;
            }
            scanReport = scanText(res);
            changed();
        }, started ? 4500 : 300);
        return started;
    }

    @SuppressWarnings("deprecation")
    private String scanText(List<ScanResult> res) {
        if (res == null || res.isEmpty()) return "Aucun réseau trouvé (localisation désactivée ?).";
        WifiInfo wi = wm.getConnectionInfo();
        String curB = wi == null ? null : wi.getBSSID();
        String curS = wi == null ? null : Fmt.unquote(wi.getSSID());
        int curF = wi == null ? -1 : wi.getFrequency();
        int curCh = Fmt.channel(curF), curBand = Fmt.bandId(curF);
        ArrayList<ScanResult> list = new ArrayList<>(res);
        list.sort((a, b) -> b.level - a.level);
        int same = 0, overlap = 0, width = -1;
        StringBuilder own = new StringBuilder();
        StringBuilder rows = new StringBuilder();
        rows.append(" dBm GHz  can. MHz  réseau\n");
        int shown = 0;
        for (ScanResult r : list) {
            boolean mine = curS != null && curS.equals(r.SSID);
            boolean cur = curB != null && curB.equalsIgnoreCase(r.BSSID);
            int ch = Fmt.channel(r.frequency), bd = Fmt.bandId(r.frequency);
            int w = Fmt.widthMhz(r.channelWidth);
            if (cur) width = w;
            if (!mine && curBand != 0 && bd == curBand) {
                if (ch == curCh) same++;
                if (curBand == 2 && Math.abs(ch - curCh) <= 4) overlap++;
            }
            if (mine && !cur) {
                own.append("  ").append(Fmt.band(r.frequency)).append(" canal ").append(ch)
                        .append(" (").append(r.level).append(" dBm)\n");
            }
            if (shown < 30) {
                String name = r.SSID == null || r.SSID.isEmpty() ? "(masqué)" : r.SSID;
                if (name.length() > 18) name = name.substring(0, 17) + "…";
                rows.append(String.format(FR, "%4d %-4s %4d %4s  %s%s\n", r.level, Fmt.bandShort(r.frequency), ch,
                        w > 0 ? String.valueOf(w) : "?", name, cur ? "  ◆ toi" : (mine ? "  ★" : "")));
                shown++;
            }
        }
        counters.scanSameChannel = same;
        counters.scanOverlap24 = curBand == 2 ? overlap : -1;
        counters.scanWidthMhz = width;

        StringBuilder sb = new StringBuilder();
        sb.append(list.size()).append(" réseaux détectés à ").append(clock.format(new Date())).append(".\n");
        if (curBand != 0) {
            sb.append("Ta borne : ").append(Fmt.band(curF)).append(", canal ").append(curCh);
            if (width > 0) sb.append(", ").append(width).append(" MHz");
            if (curBand == 5 && curCh >= 52 && curCh <= 144) sb.append(" (canal DFS « radar »)");
            sb.append('\n');
            sb.append("Autres réseaux sur le même canal : ").append(same).append('\n');
            if (curBand == 2) sb.append("Réseaux qui se chevauchent (2,4 GHz) : ").append(overlap).append('\n');
        }
        if (own.length() > 0) sb.append("Ton réseau émet aussi sur :\n").append(own);
        sb.append('\n').append(rows);
        sb.append("\n◆ = borne utilisée, ★ = même nom de réseau");
        return sb.toString();
    }

    /** Test de débit descendant de 10 s maximum, uniquement par le Wi-Fi. */
    void speedTest() {
        final Network n = wifiNet;
        if (n == null || speedRunning) return;
        speedRunning = true;
        speedReport = "Téléchargement en cours (10 s max)...";
        changed();
        miscExec.execute(() -> {
            String res;
            double mbps = -1;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) n.openConnection(new URL("https://speed.cloudflare.com/__down?bytes=100000000"));
                c.setConnectTimeout(6000);
                c.setReadTimeout(6000);
                c.setRequestProperty("User-Agent", "betterWIFI/1.2");
                long t0 = System.nanoTime();
                InputStream in = c.getInputStream();
                byte[] buf = new byte[128 * 1024];
                long total = 0, lastUi = t0;
                int r;
                while ((r = in.read(buf)) > 0) {
                    total += r;
                    long now = System.nanoTime();
                    if (now - t0 > 10_000_000_000L) break;
                    if (now - lastUi > 500_000_000L) {
                        lastUi = now;
                        final double cur = total * 8.0 / ((now - t0) / 1e9) / 1e6;
                        ui.post(() -> {
                            speedReport = String.format(FR, "Téléchargement... %.0f Mbit/s", cur);
                            changed();
                        });
                    }
                }
                double secs = (System.nanoTime() - t0) / 1e9;
                mbps = total * 8.0 / secs / 1e6;
                res = String.format(FR, "%.0f Mbit/s en réception via le Wi-Fi (%.0f Mo en %.1f s, à %s)", mbps, total / 1e6, secs,
                        clock.format(new Date()));
            } catch (Exception e) {
                res = "Échec du test : " + Net.err(e);
            } finally {
                if (c != null) c.disconnect();
            }
            final String fr = res;
            final double fm = mbps;
            ui.post(() -> {
                Sample last = lastConnected;
                speedReport = fr + (last != null && last.rxLink > 0
                        ? "\nLiaison radio au même moment : " + last.rxLink + " Mbps (" + last.rssi + " dBm)" : "");
                counters.speedMbps = fm;
                speedRunning = false;
                event(BLUE, "Test de débit : " + fr);
                changed();
            });
        });
    }

    // ------------------------------------------------------------------ fichier d'analyse

    /** Écrit LE fichier d'analyse dans Téléchargements/betterWIFI (un fichier par série, réécrit à chaque fois). */
    void saveAnalysis(SavedCallback cb) {
        if (samples.isEmpty()) {
            if (cb != null) cb.done(null);
            return;
        }
        final String content = buildAnalysisFile();
        final String wantedName = "betterwifi_" + new SimpleDateFormat("yyyy-MM-dd_HH'h'mm", FR).format(new Date(startedAt)) + ".txt";
        lastSaveAt = System.currentTimeMillis();
        ioExec.execute(() -> {
            Uri uri = writeAnalysis(wantedName, content);
            ui.post(() -> {
                if (uri != null) lastSavedOkAt = System.currentTimeMillis();
                if (cb != null) cb.done(uri);
                changed();
            });
        });
    }

    /** Thread ioExec uniquement. */
    private Uri writeAnalysis(String wantedName, String content) {
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                if (analysisUri == null) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.MediaColumns.DISPLAY_NAME, wantedName);
                    v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/betterWIFI");
                    analysisUri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                    analysisName = wantedName;
                    if (analysisUri == null) return null;
                }
                try (OutputStream os = ctx.getContentResolver().openOutputStream(analysisUri, "wt")) {
                    if (os == null) throw new IllegalStateException("flux nul");
                    os.write(content.getBytes(StandardCharsets.UTF_8));
                }
                return analysisUri;
            } catch (Exception e) {
                analysisUri = null; // fichier supprimé entre-temps : on en recrée un
            }
        }
        return null;
    }

    String buildAnalysisFile() {
        return Prompt.TEXT + buildReport() + "\n== MESURES BRUTES (CSV, séparateur ;) ==\n" + buildCsv();
    }

    String buildReport() {
        syncCounters();
        StringBuilder sb = new StringBuilder();
        sb.append("RAPPORT BETTERWIFI\n");
        sb.append("Date : ").append(new SimpleDateFormat("dd/MM/yyyy HH:mm", FR).format(new Date())).append('\n');
        sb.append("Téléphone : ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(", Android ").append(Build.VERSION.RELEASE).append(", logiciel ").append(Build.DISPLAY)
                .append(", correctif ").append(Build.VERSION.SECURITY_PATCH).append('\n');
        sb.append("Appli : betterWIFI 1.2, début des mesures ")
                .append(new SimpleDateFormat("dd/MM/yyyy HH:mm:ss", FR).format(new Date(startedAt))).append('\n');
        sb.append("Mesures : ").append(samples.size()).append(" (une toutes les 3 s, appli ouverte ou non)");
        sb.append(", mesure ").append(running ? "en cours" : "arrêtée").append(" à l'export\n\n");

        sb.append("== DIAGNOSTIC AUTOMATIQUE ==\n");
        for (Analyzer.Finding f : Analyzer.analyze(samples, counters)) {
            String tag = f.level == Analyzer.PROBLEM ? "[PROBLÈME] " : f.level == Analyzer.WATCH ? "[À SURVEILLER] "
                    : f.level == Analyzer.OK ? "[OK] " : "[INFO] ";
            sb.append(tag).append(f.title).append('\n').append(f.detail).append("\n\n");
        }
        List<Analyzer.Incident> inc = Analyzer.incidents(samples);
        sb.append("== INCIDENTS (").append(inc.size()).append(") ==\n");
        if (inc.isEmpty()) sb.append("Aucun incident pendant les mesures.\n");
        for (int i = Math.max(0, inc.size() - 200); i < inc.size(); i++) sb.append(inc.get(i).describe(clock)).append('\n');
        sb.append('\n');
        sb.append("== CONNEXION AU MOMENT DE L'EXPORT ==\n").append(connectionText()).append("\n\n");
        sb.append("== MESURES (ms) ==\n").append(liveText()).append("\n\n");
        if (speedReport != null) sb.append("== DÉBIT RÉEL ==\n").append(speedReport).append("\n\n");
        if (scanReport != null) sb.append("== RÉSEAUX VOISINS ==\n").append(scanReport).append("\n\n");
        sb.append("== JOURNAL ==\n");
        for (int i = Math.max(0, events.size() - 600); i < events.size(); i++) {
            Ev e = events.get(i);
            sb.append(clock.format(new Date(e.time))).append("  ").append(e.msg).append('\n');
        }
        return sb.toString();
    }

    /** CSV compact : X = échec, vide = non testé, borne = 2 derniers octets du BSSID. */
    String buildCsv() {
        StringBuilder sb = new StringBuilder(samples.size() * 64 + 200);
        sb.append("heure;wifi;valide;wifi_utilise;ecran;appli;basse_lat;signal;tx;rx;freq;borne;box;internet;dns_box;dns_pub;web;erreur_web\n");
        for (Sample s : samples) {
            sb.append(clock.format(new Date(s.time))).append(';')
                    .append(s.connected ? 1 : 0).append(';')
                    .append(s.validated ? 1 : 0).append(';')
                    .append(s.defaultWifi ? 1 : 0).append(';')
                    .append(s.screenOn ? 1 : 0).append(';')
                    .append(s.appVisible ? 1 : 0).append(';')
                    .append(s.lowLatency ? 1 : 0).append(';')
                    .append(s.rssi == Integer.MIN_VALUE ? "" : String.valueOf(s.rssi)).append(';')
                    .append(s.txLink < 0 ? "" : String.valueOf(s.txLink)).append(';')
                    .append(s.rxLink < 0 ? "" : String.valueOf(s.rxLink)).append(';')
                    .append(s.freq < 0 ? "" : String.valueOf(s.freq)).append(';')
                    .append(s.bssid == null || s.bssid.length() < 5 ? "" : s.bssid.substring(s.bssid.length() - 5)).append(';')
                    .append(csvMs(s.gw)).append(';')
                    .append(csvMs(s.net)).append(';')
                    .append(csvMs(s.dnsBox)).append(';')
                    .append(csvMs(s.dnsPub)).append(';')
                    .append(csvMs(s.http)).append(';')
                    .append(s.httpNote == null || s.http != -1 ? "" : s.httpNote.replace(';', ','))
                    .append('\n');
        }
        return sb.toString();
    }

    private static String csvMs(double v) {
        if (v == -2) return "";
        if (v < 0) return "X";
        return String.valueOf(Math.round(v));
    }

    // ------------------------------------------------------------------ textes

    void syncCounters() {
        LinkProperties lp = wifiLp;
        counters.privateDns = lp != null && lp.isPrivateDnsActive();
        counters.privateDnsName = lp == null ? null : lp.getPrivateDnsServerName();
        InetAddress d = Net.dnsServer(lp);
        counters.dnsServer = d == null ? null : d.getHostAddress();
    }

    @SuppressWarnings("deprecation")
    String connectionText() {
        StringBuilder sb = new StringBuilder();
        Network n = wifiNet;
        if (n == null) {
            sb.append("Pas connecté à un Wi-Fi.\nConnexion utilisée : ").append(activeName());
            return sb.toString();
        }
        WifiInfo wi = null;
        try {
            wi = wm.getConnectionInfo();
        } catch (Exception ignored) {
        }
        if (wi != null) {
            String ssid = Fmt.unquote(wi.getSSID());
            if (ssid == null || ssid.contains("unknown ssid")) ssid = "(masqué : autorise et active la localisation)";
            sb.append("Réseau : ").append(ssid).append('\n');
            sb.append("Borne (BSSID) : ").append(wi.getBSSID()).append('\n');
            int f = wi.getFrequency();
            int ch = Fmt.channel(f);
            sb.append("Bande : ").append(Fmt.band(f)).append(", canal ").append(ch)
                    .append(Fmt.bandId(f) == 5 && ch >= 52 && ch <= 144 ? " (DFS « radar »)" : "")
                    .append(", ").append(Fmt.standard(wi.getWifiStandard())).append('\n');
            int rssi = wi.getRssi();
            sb.append("Signal : ").append(rssi).append(" dBm (").append(wm.calculateSignalLevel(rssi)).append('/')
                    .append(wm.getMaxSignalLevel()).append(" barres, ").append(Fmt.quality(rssi)).append(")\n");
            sb.append("Liaison : envoi ").append(wi.getTxLinkSpeedMbps()).append(" Mbps, réception ")
                    .append(wi.getRxLinkSpeedMbps()).append(" Mbps (max ").append(wi.getMaxSupportedRxLinkSpeedMbps()).append(")\n");
            sb.append("Sécurité : ").append(Fmt.security(wi.getCurrentSecurityType())).append('\n');
        }
        LinkProperties lp = wifiLp;
        if (lp != null) {
            for (LinkAddress la : lp.getLinkAddresses()) {
                if (la.getAddress() instanceof Inet4Address) {
                    sb.append("IP : ").append(la.getAddress().getHostAddress()).append('/').append(la.getPrefixLength()).append('\n');
                }
            }
            InetAddress gw = Net.gateway(lp, wm);
            sb.append("Box (passerelle) : ").append(gw == null ? "?" : gw.getHostAddress()).append('\n');
            StringBuilder dns = new StringBuilder();
            for (InetAddress a : lp.getDnsServers()) {
                if (dns.length() > 0) dns.append(", ");
                dns.append(a.getHostAddress());
            }
            sb.append("DNS : ").append(dns.length() == 0 ? "?" : dns).append('\n');
            sb.append("DNS privé : ");
            if (lp.isPrivateDnsActive()) {
                sb.append("actif").append(lp.getPrivateDnsServerName() != null ? " (" + lp.getPrivateDnsServerName() + ")" : " (automatique)");
            } else {
                sb.append("inactif");
            }
            sb.append('\n');
        }
        NetworkCapabilities c = wifiCaps;
        boolean valid = c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        sb.append("Android : ").append(valid ? "internet validé ✓" : "internet NON validé ✗").append('\n');
        String act = activeName();
        sb.append("Connexion utilisée : ").append(act);
        if (!"Wi-Fi".equals(act)) sb.append("  ⚠ le Wi-Fi est connecté mais pas utilisé");
        sb.append("\nÉconomie d'énergie du téléphone : ").append(pm.isPowerSaveMode() ? "ACTIVÉE" : "désactivée");
        sb.append("\nOptimisation batterie pour betterWIFI : ")
                .append(pm.isIgnoringBatteryOptimizations(ctx.getPackageName()) ? "désactivée (bien)" : "active (peut couper les mesures)");
        if (!locationOn()) sb.append("\n\n⚠ Localisation désactivée : nom du réseau et scan des voisins indisponibles.");
        return sb.toString();
    }

    String activeName() {
        try {
            Network a = cm.getActiveNetwork();
            if (a == null) return "aucune";
            return transportName(cm.getNetworkCapabilities(a));
        } catch (Exception e) {
            return "?";
        }
    }

    boolean locationOn() {
        LocationManager lm = ctx.getSystemService(LocationManager.class);
        return lm != null && lm.isLocationEnabled();
    }

    ArrayList<Sample> connectedSamples() {
        ArrayList<Sample> con = new ArrayList<>();
        for (Sample s : samples) if (s.connected) con.add(s);
        return con;
    }

    String liveText() {
        ArrayList<Sample> con = connectedSamples();
        Sample last = con.isEmpty() ? null : con.get(con.size() - 1);
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(FR, "%-11s%8s%8s%6s%6s\n", "ms", "dernier", "échecs", "méd", "p95"));
        line(sb, gwUseTcp || !icmpAvailable ? "Box (TCP)" : "Box", last == null ? -2 : last.gw, Analyzer.stat(con, s -> s.gw, s -> true));
        line(sb, "Internet", last == null ? -2 : last.net, Analyzer.stat(con, s -> s.net, s -> true));
        line(sb, "DNS box", last == null ? -2 : last.dnsBox, Analyzer.stat(con, s -> s.dnsBox, s -> true));
        line(sb, "DNS 1.1.1.1", last == null ? -2 : last.dnsPub, Analyzer.stat(con, s -> s.dnsPub, s -> true));
        line(sb, "Web (HTTP)", last == null ? -2 : last.http, Analyzer.stat(con, s -> s.http, s -> true));
        sb.append('\n');
        Analyzer.Stat on = Analyzer.stat(con, s -> s.gw, s -> s.screenOn), off = Analyzer.stat(con, s -> s.gw, s -> !s.screenOn);
        if (on.tested > 0) sb.append(String.format(FR, "Box écran allumé : méd %s ms, échecs %s\n", Fmt.ms(on.med), Fmt.pct(on.loss())));
        if (off.tested > 0) sb.append(String.format(FR, "Box écran éteint : méd %s ms, échecs %s\n", Fmt.ms(off.med), Fmt.pct(off.loss())));
        double rMed = Analyzer.median(con, Analyzer::rssiOf), rMin = Analyzer.min(con, Analyzer::rssiOf);
        double lMed = Analyzer.median(con, s -> s.rxLink > 0 ? s.rxLink : Double.NaN);
        if (last != null && last.rssi != Integer.MIN_VALUE) {
            sb.append(String.format(FR, "Signal   %d dBm (méd %.0f, min %.0f)\n", last.rssi, rMed, rMin));
            sb.append(String.format(FR, "Liaison  %d Mbps (méd %.0f)\n", last.rxLink, lMed));
        }
        long mins = startedAt == 0 ? 0 : (System.currentTimeMillis() - startedAt) / 60000;
        sb.append(String.format(FR, "Mesures  %d en %d min\n", samples.size(), mins));
        sb.append(String.format(FR, "Incidents %d · Déconnexions %d · « Pas d'internet » %d\n",
                Analyzer.incidents(samples).size(), counters.lost, counters.unvalidated));
        sb.append(String.format(FR, "Bascules vers mobile %d · Changements de borne %d", counters.toMobile, counters.bssidChanges));
        return sb.toString();
    }

    private static void line(StringBuilder sb, String label, double last, Analyzer.Stat st) {
        sb.append(String.format(FR, "%-11s%8s%8s%6s%6s\n", label, Fmt.ms(last),
                st.tested == 0 ? "-" : Fmt.pct(st.loss()), Fmt.ms(st.med), Fmt.ms(st.p95)));
    }

    void event(int color, String msg) {
        events.add(new Ev(System.currentTimeMillis(), color, msg));
        if (events.size() > MAX_EVENTS) events.remove(0);
        changed();
    }
}
