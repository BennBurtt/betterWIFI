package fr.benjaminmartin.wifidiag;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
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
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static fr.benjaminmartin.wifidiag.Fmt.FR;

public class MainActivity extends Activity {

    static final int BG = 0xFF0F1113, CARD = 0xFF1B1E22, BTN = 0xFF2A2F35, TXT = 0xFFE6E8EB, SUB = 0xFF98A0A8;
    static final int GOOD = 0xFF35C27A, WARN = 0xFFF2A93B, BAD = 0xFFEF5350, BLUE = 0xFF4FA3FF,
            PURPLE = 0xFFB388FF, YELLOW = 0xFFFFD166;
    static final long INTERVAL_MS = 3000;
    static final int MAX_SAMPLES = 4000, MAX_EVENTS = 400;

    private static final class Ev {
        final long time;
        final int color;
        final String msg;

        Ev(long time, int color, String msg) {
            this.time = time;
            this.color = color;
            this.msg = msg;
        }
    }

    private ConnectivityManager cm;
    private WifiManager wm;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss", FR);

    // État réseau, mis à jour par les rappels système
    private volatile Network wifiNet;
    private volatile LinkProperties wifiLp;
    private volatile NetworkCapabilities wifiCaps;

    // Données (thread UI uniquement)
    private final ArrayList<Sample> samples = new ArrayList<>();
    private final ArrayList<Ev> events = new ArrayList<>();
    private final Analyzer.Counters counters = new Analyzer.Counters();
    private Boolean lastValidated = null;
    private boolean lastPortal = false;
    private String lastDefault = null;
    private String lastState = null;
    private Sample lastConnected = null;
    private String scanReport = null;
    private String speedReport = null;
    private long startedAt = 0;

    // Exécution
    private ExecutorService loopExec;
    private ExecutorService probeExec, miscExec, ioExec;
    // Fichier d'analyse unique, réécrit automatiquement (thread ioExec uniquement)
    private Uri analysisUri;
    private volatile String analysisName = null;
    private volatile long lastSaveAt = 0;
    private TextView fileTv;
    private volatile boolean running = false;
    private volatile boolean foreground = false;
    private boolean wasStopped = false;
    private WifiManager.WifiLock lowLatLock;
    private volatile boolean lowLatency = false;

    // Méthodes de test adaptatives
    private volatile boolean icmpAvailable = true;
    private volatile boolean gwUseTcp = false;
    private volatile boolean gwIcmpEverOk = false;
    private volatile int gwIcmpAttempts = 0;
    private volatile int gwTcpPort = 80;

    private ConnectivityManager.NetworkCallback wifiCb, defCb;

    // Vues
    private TextView statusTv, verdictTv, connTv, liveTv, diagTv, eventsTv, scanTv, speedTv;
    private Button btnRun, btnLowLat, btnSpeed;
    private GraphView graph;

    // ------------------------------------------------------------------ cycle de vie

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        System.setProperty("http.keepAlive", "false");
        cm = getSystemService(ConnectivityManager.class);
        wm = getApplicationContext().getSystemService(WifiManager.class);
        probeExec = Executors.newCachedThreadPool(); // un test bloqué (DNS lent) ne doit pas retarder les suivants
        miscExec = Executors.newSingleThreadExecutor();
        ioExec = Executors.newSingleThreadExecutor();
        buildUi();
        registerWifiCallback();
        registerDefaultCallback();
        askPermissions();
        startTest();
    }

    @Override
    protected void onStart() {
        super.onStart();
        foreground = true;
        if (wasStopped && running) event(SUB, "Appli au premier plan : mesures reprises");
        wasStopped = false;
        refresh();
    }

    @Override
    protected void onStop() {
        super.onStop();
        foreground = false;
        wasStopped = true;
        if (running) event(SUB, "Appli en arrière-plan : mesures en pause");
        saveAnalysis(null);
    }

    @Override
    protected void onDestroy() {
        running = false;
        if (loopExec != null) loopExec.shutdownNow();
        probeExec.shutdownNow();
        miscExec.shutdownNow();
        ioExec.shutdown();
        try {
            cm.unregisterNetworkCallback(wifiCb);
        } catch (Exception ignored) {
        }
        try {
            cm.unregisterNetworkCallback(defCb);
        } catch (Exception ignored) {
        }
        if (lowLatLock != null && lowLatLock.isHeld()) lowLatLock.release();
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void askPermissions() {
        String[] want = Build.VERSION.SDK_INT >= 33
                ? new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.NEARBY_WIFI_DEVICES}
                : new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION};
        ArrayList<String> need = new ArrayList<>();
        for (String p : want) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need.add(p);
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), 1);
    }

    private boolean hasLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        // Ré-inscription pour obtenir le nom du réseau et l'identifiant de borne.
        try {
            cm.unregisterNetworkCallback(wifiCb);
        } catch (Exception ignored) {
        }
        registerWifiCallback();
        if (!hasLocationPermission()) {
            toast("Sans l'autorisation de localisation, Android masque le nom du réseau et les réseaux voisins.");
        }
        refresh();
    }

    // ------------------------------------------------------------------ rappels système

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
                    counters.lost++;
                    lastValidated = null;
                    event(BAD, "Wi-Fi DÉCONNECTÉ");
                    refresh();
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
                            counters.unvalidated++;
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
        defCb = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
                final String t = transportName(c);
                ui.post(() -> {
                    if (t.equals(lastDefault)) return;
                    if (lastDefault == null) {
                        event(SUB, "Connexion utilisée : " + t);
                    } else {
                        boolean toMobile = t.equals("données mobiles") && "Wi-Fi".equals(lastDefault);
                        if (toMobile) counters.toMobile++;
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
        };
        cm.registerDefaultNetworkCallback(defCb);
    }

    private static String transportName(NetworkCapabilities c) {
        if (c == null) return "aucune";
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return "VPN";
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "Wi-Fi";
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return "données mobiles";
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "Ethernet";
        return "autre";
    }

    // ------------------------------------------------------------------ boucle de mesure

    private void startTest() {
        if (running) return;
        running = true;
        if (startedAt == 0) startedAt = System.currentTimeMillis();
        btnRun.setText("Pause");
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        loopExec = Executors.newSingleThreadExecutor();
        loopExec.execute(this::loop);
        event(SUB, "Mesures démarrées (une toutes les 3 s)");
        refresh();
    }

    private void stopTest() {
        running = false;
        if (loopExec != null) {
            loopExec.shutdownNow();
            loopExec = null;
        }
        btnRun.setText("Reprendre");
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        event(SUB, "Mesures en pause");
        refresh();
    }

    private void loop() {
        while (running && !Thread.currentThread().isInterrupted()) {
            long t0 = SystemClock.elapsedRealtime();
            if (foreground) {
                final Sample s = takeSample();
                if (!running || Thread.currentThread().isInterrupted()) return;
                ui.post(() -> addSample(s));
            }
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
        s.lowLatency = lowLatency;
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
                String sig = s.rssi != Integer.MIN_VALUE ? " (signal " + s.rssi + " dBm" + (s.defaultWifi ? "" : ", téléphone sur mobile") + ")" : "";
                event(col, st + sig);
            }
            lastState = st;
        }
        if (samples.size() >= 10 && System.currentTimeMillis() - lastSaveAt > 60_000) saveAnalysis(null);
        refresh();
    }

    // ------------------------------------------------------------------ actions

    private void toggleRun() {
        if (running) stopTest();
        else startTest();
    }

    private void clearAll() {
        samples.clear();
        events.clear();
        counters.reset();
        lastState = null;
        lastConnected = null;
        startedAt = System.currentTimeMillis();
        ioExec.execute(() -> {
            analysisUri = null;
            analysisName = null;
        });
        event(SUB, "Mesures effacées : la prochaine sauvegarde crée un nouveau fichier");
        refresh();
    }

    private void toggleLowLatency() {
        if (lowLatLock == null) {
            lowLatLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "betterWIFI:basseLatence");
            lowLatLock.setReferenceCounted(false);
        }
        lowLatency = !lowLatency;
        if (lowLatency) lowLatLock.acquire();
        else if (lowLatLock.isHeld()) lowLatLock.release();
        btnLowLat.setText(lowLatency ? "Basse latence\nACTIVÉE" : "Basse latence\ndésactivée");
        event(BLUE, lowLatency
                ? "Mode basse latence ACTIVÉ (économie d'énergie Wi-Fi coupée)"
                : "Mode basse latence désactivé");
        refresh();
    }

    @SuppressWarnings("deprecation")
    private void scanNeighbors() {
        if (!hasLocationPermission()) {
            askPermissions();
            toast("Autorise la localisation : Android l'exige pour lister les réseaux Wi-Fi.");
            return;
        }
        if (!locationOn()) toast("Active la localisation du téléphone, sinon le scan revient vide.");
        boolean started = false;
        try {
            started = wm.startScan();
        } catch (Exception ignored) {
        }
        scanTv.setText(started ? "Scan en cours..." : "Android limite les scans (4 toutes les 2 minutes) : affichage du dernier scan disponible...");
        ui.postDelayed(this::showScan, started ? 4500 : 300);
    }

    private void showScan() {
        List<ScanResult> res;
        try {
            res = wm.getScanResults();
        } catch (SecurityException e) {
            scanTv.setText("Permission refusée.");
            return;
        }
        scanReport = scanText(res);
        scanTv.setText(scanReport);
        refresh();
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
        sb.append(list.size()).append(" réseaux détectés.\n");
        if (curBand != 0) {
            sb.append("Ta borne : ").append(Fmt.band(curF)).append(", canal ").append(curCh);
            if (width > 0) sb.append(", ").append(width).append(" MHz");
            sb.append('\n');
            sb.append("Autres réseaux sur le même canal : ").append(same).append('\n');
            if (curBand == 2) sb.append("Réseaux qui se chevauchent (2,4 GHz) : ").append(overlap).append('\n');
        }
        if (own.length() > 0) sb.append("Ton réseau émet aussi sur :\n").append(own);
        sb.append('\n').append(rows);
        sb.append("\n◆ = borne utilisée, ★ = même nom de réseau");
        return sb.toString();
    }

    private void speedTest() {
        final Network n = wifiNet;
        if (n == null) {
            toast("Pas de Wi-Fi connecté.");
            return;
        }
        btnSpeed.setEnabled(false);
        speedTv.setText("Téléchargement en cours (10 s max)...");
        miscExec.execute(() -> {
            String res;
            double mbps = -1;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) n.openConnection(new URL("https://speed.cloudflare.com/__down?bytes=100000000"));
                c.setConnectTimeout(6000);
                c.setReadTimeout(6000);
                c.setRequestProperty("User-Agent", "betterWIFI/1.0");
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
                        ui.post(() -> speedTv.setText(String.format(FR, "Téléchargement... %.0f Mbit/s", cur)));
                    }
                }
                double secs = (System.nanoTime() - t0) / 1e9;
                mbps = total * 8.0 / secs / 1e6;
                res = String.format(FR, "%.0f Mbit/s en réception via le Wi-Fi (%.0f Mo en %.1f s)", mbps, total / 1e6, secs);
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
                speedTv.setText(speedReport);
                counters.speedMbps = fm;
                btnSpeed.setEnabled(true);
                event(BLUE, "Test de débit : " + fr);
                refresh();
            });
        });
    }

    /** Bouton « Exporter » : sauvegarde le fichier d'analyse puis ouvre le partage (pour l'envoyer à Claude). */
    private void exportReport() {
        if (samples.isEmpty()) {
            toast("Pas encore de mesures à exporter.");
            return;
        }
        saveAnalysis(uri -> {
            if (uri == null) {
                toast("Impossible d'enregistrer le fichier d'analyse.");
                return;
            }
            toast("Fichier enregistré : Téléchargements/betterWIFI/" + analysisName);
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_STREAM, uri);
            i.putExtra(Intent.EXTRA_SUBJECT, "Analyse betterWIFI " + analysisName);
            i.setClipData(ClipData.newRawUri(analysisName, uri));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(i, "Envoyer le fichier d'analyse"));
        });
    }

    private interface SavedCallback {
        void done(Uri uri);
    }

    /**
     * Écrit LE fichier d'analyse (rapport + mesures brutes) dans Téléchargements/betterWIFI.
     * Un seul fichier par série de mesures, réécrit à chaque sauvegarde.
     */
    private void saveAnalysis(SavedCallback cb) {
        if (samples.isEmpty()) {
            if (cb != null) cb.done(null);
            return;
        }
        final String content = buildAnalysisFile();
        final String wantedName = "betterwifi_" + new SimpleDateFormat("yyyy-MM-dd_HH'h'mm", FR).format(new Date(startedAt)) + ".txt";
        lastSaveAt = System.currentTimeMillis();
        ioExec.execute(() -> {
            Uri uri = writeAnalysis(wantedName, content);
            final long when = System.currentTimeMillis();
            ui.post(() -> {
                if (uri != null && fileTv != null) {
                    fileTv.setText("Fichier d'analyse : Téléchargements/betterWIFI/" + analysisName
                            + "\nEnregistré automatiquement, dernière sauvegarde à " + clock.format(new Date(when)));
                }
                if (cb != null) cb.done(uri);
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
                    analysisUri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                    analysisName = wantedName;
                    if (analysisUri == null) return null;
                }
                try (OutputStream os = getContentResolver().openOutputStream(analysisUri, "wt")) {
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

    /** Le fichier que l'utilisateur envoie à Claude : diagnostic, contexte, journal et toutes les mesures. */
    private String buildAnalysisFile() {
        return "FICHIER D'ANALYSE BETTERWIFI (à envoyer à Claude)\n"
                + "Contenu : diagnostic automatique, connexion, statistiques, débit, réseaux voisins, journal, puis toutes les mesures brutes.\n"
                + "Convention des mesures : latences en ms, « echec » = pas de réponse, vide = non testé. Une mesure toutes les 3 s.\n\n"
                + buildReport()
                + "\n== MESURES BRUTES (CSV, séparateur ;) ==\n"
                + buildCsv();
    }

    // ------------------------------------------------------------------ textes

    @SuppressWarnings("deprecation")
    private String connectionText() {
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
            sb.append("Bande : ").append(Fmt.band(f)).append(", canal ").append(Fmt.channel(f))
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
        if (!locationOn()) sb.append("\n\n⚠ Localisation désactivée : nom du réseau et scan des voisins indisponibles.");
        return sb.toString();
    }

    private String activeName() {
        try {
            Network a = cm.getActiveNetwork();
            if (a == null) return "aucune";
            return transportName(cm.getNetworkCapabilities(a));
        } catch (Exception e) {
            return "?";
        }
    }

    private boolean locationOn() {
        LocationManager lm = getSystemService(LocationManager.class);
        return lm != null && lm.isLocationEnabled();
    }

    private ArrayList<Sample> connectedSamples() {
        ArrayList<Sample> con = new ArrayList<>();
        for (Sample s : samples) if (s.connected) con.add(s);
        return con;
    }

    private String liveText() {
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
        double rMed = Analyzer.median(con, Analyzer::rssiOf), rMin = Analyzer.min(con, Analyzer::rssiOf);
        double lMed = Analyzer.median(con, s -> s.rxLink > 0 ? s.rxLink : Double.NaN);
        if (last != null && last.rssi != Integer.MIN_VALUE) {
            sb.append(String.format(FR, "Signal   %d dBm (méd %.0f, min %.0f)\n", last.rssi, rMed, rMin));
            sb.append(String.format(FR, "Liaison  %d Mbps (méd %.0f)\n", last.rxLink, lMed));
        }
        long mins = startedAt == 0 ? 0 : (System.currentTimeMillis() - startedAt) / 60000;
        sb.append(String.format(FR, "Mesures  %d en %d min\n", samples.size(), mins));
        sb.append(String.format(FR, "Déconnexions %d · « Pas d'internet » %d\n", counters.lost, counters.unvalidated));
        sb.append(String.format(FR, "Bascules vers mobile %d · Changements de borne %d", counters.toMobile, counters.bssidChanges));
        return sb.toString();
    }

    private static void line(StringBuilder sb, String label, double last, Analyzer.Stat st) {
        sb.append(String.format(FR, "%-11s%8s%8s%6s%6s\n", label, Fmt.ms(last),
                st.tested == 0 ? "-" : Fmt.pct(st.loss()), Fmt.ms(st.med), Fmt.ms(st.p95)));
    }

    private CharSequence diagText(List<Analyzer.Finding> fs) {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        for (Analyzer.Finding f : fs) {
            int col = levelColor(f.level);
            int a = sb.length();
            sb.append("● ");
            sb.setSpan(new ForegroundColorSpan(col), a, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            int t = sb.length();
            sb.append(f.title);
            sb.setSpan(new StyleSpan(Typeface.BOLD), t, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append('\n');
            int dd = sb.length();
            sb.append(f.detail);
            sb.setSpan(new ForegroundColorSpan(0xFFC9CDD2), dd, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append("\n\n");
        }
        return sb;
    }

    private static int levelColor(int level) {
        switch (level) {
            case Analyzer.PROBLEM: return BAD;
            case Analyzer.WATCH: return WARN;
            case Analyzer.OK: return GOOD;
            default: return BLUE;
        }
    }

    private CharSequence eventsText() {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        int k = 0;
        for (int i = events.size() - 1; i >= 0 && k < 80; i--, k++) {
            Ev e = events.get(i);
            int a = sb.length();
            sb.append(clock.format(new Date(e.time))).append("  ");
            sb.setSpan(new ForegroundColorSpan(SUB), a, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            int b = sb.length();
            sb.append(e.msg);
            sb.setSpan(new ForegroundColorSpan(e.color == SUB ? TXT : e.color), b, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append('\n');
        }
        if (k == 0) sb.append("Rien pour l'instant.");
        return sb;
    }

    private void event(int color, String msg) {
        events.add(new Ev(System.currentTimeMillis(), color, msg));
        if (events.size() > MAX_EVENTS) events.remove(0);
        if (eventsTv != null) eventsTv.setText(eventsText());
    }

    private void syncCounters() {
        LinkProperties lp = wifiLp;
        counters.privateDns = lp != null && lp.isPrivateDnsActive();
        counters.privateDnsName = lp == null ? null : lp.getPrivateDnsServerName();
        InetAddress d = Net.dnsServer(lp);
        counters.dnsServer = d == null ? null : d.getHostAddress();
    }

    private void refresh() {
        if (statusTv == null) return;
        long mins = startedAt == 0 ? 0 : (System.currentTimeMillis() - startedAt) / 60000;
        statusTv.setText(running
                ? String.format(FR, "● Mesure en cours : %d mesures, %d min", samples.size(), mins)
                : "❚❚ En pause (" + samples.size() + " mesures)");
        statusTv.setTextColor(running ? GOOD : WARN);
        syncCounters();
        List<Analyzer.Finding> fs = Analyzer.analyze(samples, counters);
        Analyzer.Finding top = fs.get(0);
        verdictTv.setText(top.title);
        verdictTv.setTextColor(levelColor(top.level));
        diagTv.setText(diagText(fs));
        connTv.setText(connectionText());
        liveTv.setText(liveText());
        graph.setData(samples);
        eventsTv.setText(eventsText());
    }

    private String buildReport() {
        StringBuilder sb = new StringBuilder();
        sb.append("RAPPORT BETTERWIFI\n");
        sb.append("Date : ").append(new SimpleDateFormat("dd/MM/yyyy HH:mm", FR).format(new Date())).append('\n');
        sb.append("Téléphone : ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(", Android ").append(Build.VERSION.RELEASE).append(", logiciel ").append(Build.DISPLAY)
                .append(", correctif ").append(Build.VERSION.SECURITY_PATCH).append('\n');
        sb.append("Appli : betterWIFI 1.1, début des mesures ").append(new SimpleDateFormat("dd/MM/yyyy HH:mm:ss", FR).format(new Date(startedAt))).append('\n');
        sb.append("Mesures : ").append(samples.size()).append(" (une toutes les 3 s)");
        sb.append(", mode basse latence ").append(lowLatency ? "activé" : "désactivé").append(" à l'export\n\n");

        sb.append("== DIAGNOSTIC ==\n");
        for (Analyzer.Finding f : Analyzer.analyze(samples, counters)) {
            String tag = f.level == Analyzer.PROBLEM ? "[PROBLÈME] " : f.level == Analyzer.WATCH ? "[À SURVEILLER] "
                    : f.level == Analyzer.OK ? "[OK] " : "[INFO] ";
            sb.append(tag).append(f.title).append('\n').append(f.detail).append("\n\n");
        }
        sb.append("== CONNEXION ==\n").append(connectionText()).append("\n\n");
        sb.append("== MESURES (ms) ==\n").append(liveText()).append("\n\n");
        if (speedReport != null) sb.append("== DÉBIT RÉEL ==\n").append(speedReport).append("\n\n");
        if (scanReport != null) sb.append("== RÉSEAUX VOISINS ==\n").append(scanReport).append("\n\n");
        sb.append("== JOURNAL ==\n");
        for (Ev e : events) sb.append(clock.format(new Date(e.time))).append("  ").append(e.msg).append('\n');
        return sb.toString();
    }

    private String buildCsv() {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", FR);
        StringBuilder sb = new StringBuilder();
        sb.append("heure;wifi_connecte;android_valide;wifi_utilise;basse_latence;signal_dbm;liaison_envoi_mbps;liaison_reception_mbps;")
                .append("frequence_mhz;borne_bssid;box_ms;internet_ms;dns_box_ms;dns_public_ms;web_ms;erreur_web\n");
        for (Sample s : samples) {
            sb.append(f.format(new Date(s.time))).append(';')
                    .append(s.connected ? 1 : 0).append(';')
                    .append(s.validated ? 1 : 0).append(';')
                    .append(s.defaultWifi ? 1 : 0).append(';')
                    .append(s.lowLatency ? 1 : 0).append(';')
                    .append(s.rssi == Integer.MIN_VALUE ? "" : String.valueOf(s.rssi)).append(';')
                    .append(s.txLink < 0 ? "" : String.valueOf(s.txLink)).append(';')
                    .append(s.rxLink < 0 ? "" : String.valueOf(s.rxLink)).append(';')
                    .append(s.freq < 0 ? "" : String.valueOf(s.freq)).append(';')
                    .append(s.bssid == null ? "" : s.bssid).append(';')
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
        if (v < 0) return "echec";
        return String.format(FR, "%.1f", v);
    }

    // ------------------------------------------------------------------ interface

    private void buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        sv.setFillViewport(true);
        sv.setOnApplyWindowInsetsListener((v, ins) -> {
            Insets i = ins.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return WindowInsets.CONSUMED;
        });

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(14), dp(10), dp(14), dp(28));
        sv.addView(root);

        text(root, "betterWIFI", 24, TXT, true);
        text(root, "Pourquoi ton Wi-Fi a toutes les barres mais ne passe pas", 13, SUB, false);
        statusTv = text(root, "", 13, GOOD, false);
        ((LinearLayout.LayoutParams) statusTv.getLayoutParams()).topMargin = dp(8);
        verdictTv = text(root, "", 16, TXT, true);
        fileTv = text(root, "Fichier d'analyse : créé automatiquement après 30 secondes de mesures.", 12, SUB, false);
        ((LinearLayout.LayoutParams) fileTv.getLayoutParams()).topMargin = dp(4);
        ((LinearLayout.LayoutParams) verdictTv.getLayoutParams()).topMargin = dp(4);

        LinearLayout row1 = row(root);
        btnRun = button(row1, "Pause", v -> toggleRun());
        button(row1, "Effacer", v -> clearAll());
        btnLowLat = button(row1, "Basse latence\ndésactivée", v -> toggleLowLatency());
        LinearLayout row2 = row(root);
        button(row2, "Scanner\nles voisins", v -> scanNeighbors());
        btnSpeed = button(row2, "Test\nde débit", v -> speedTest());
        button(row2, "Envoyer\nl'analyse", v -> exportReport());

        LinearLayout cDiag = card(root, "DIAGNOSTIC");
        diagTv = body(cDiag, false);

        LinearLayout cGraph = card(root, "SIGNAL ET LATENCE, 6 DERNIÈRES MINUTES");
        graph = new GraphView(this);
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(230));
        glp.topMargin = dp(8);
        cGraph.addView(graph, glp);
        TextView legend = body(cGraph, false);
        legend.setTextSize(11);
        legend.setText(legendText());

        LinearLayout cLive = card(root, "MESURES");
        liveTv = body(cLive, true);

        LinearLayout cConn = card(root, "CONNEXION ACTUELLE");
        connTv = body(cConn, false);

        LinearLayout cSpeed = card(root, "DÉBIT RÉEL");
        speedTv = body(cSpeed, false);
        speedTv.setText("Appuie sur « Test de débit » (téléchargement de 10 s maximum, via le Wi-Fi uniquement).");

        LinearLayout cScan = card(root, "RÉSEAUX VOISINS");
        scanTv = body(cScan, true);
        scanTv.setText("Appuie sur « Scanner les voisins » pour voir l'encombrement des canaux.");

        LinearLayout cEv = card(root, "JOURNAL (le plus récent en haut)");
        eventsTv = body(cEv, true);

        LinearLayout cHelp = card(root, "MODE D'EMPLOI");
        TextView help = body(cHelp, false);
        help.setText("1. Laisse l'appli ouverte (l'écran reste allumé) là où le Wi-Fi pose problème, au moins 5 à 10 minutes, "
                + "idéalement pendant un « bug ».\n"
                + "2. Toutes les 3 s, l'appli teste la box, Internet, le DNS et le web, uniquement par le Wi-Fi (jamais par la 4G/5G).\n"
                + "3. Active « Basse latence » pendant quelques minutes pour voir si l'économie d'énergie du téléphone est en cause.\n"
                + "4. Le fichier d'analyse (diagnostic + toutes les mesures) s'enregistre tout seul chaque minute dans Téléchargements/betterWIFI. "
                + "« Envoyer l'analyse » le met à jour et ouvre le partage : choisis Claude, ou joins le fichier dans une conversation avec Claude.");

        setContentView(sv);
    }

    private CharSequence legendText() {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        legendItem(sb, GOOD, "signal  ");
        legendItem(sb, BLUE, "box  ");
        legendItem(sb, YELLOW, "Internet");
        sb.append("\nFond : ");
        legendItem(sb, BAD, "box injoignable  ");
        legendItem(sb, WARN, "Internet coupé  ");
        legendItem(sb, PURPLE, "DNS/web en échec  ");
        legendItem(sb, 0xFFAAAAAA, "Wi-Fi absent");
        sb.setSpan(new ForegroundColorSpan(SUB), 0, sb.length(), Spanned.SPAN_INCLUSIVE_INCLUSIVE);
        return sb;
    }

    private static void legendItem(SpannableStringBuilder sb, int color, String label) {
        int a = sb.length();
        sb.append("■ ");
        sb.setSpan(new ForegroundColorSpan(color), a, a + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append(label);
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private TextView text(LinearLayout parent, String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        parent.addView(t, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return t;
    }

    private LinearLayout card(LinearLayout parent, String title) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(14));
        c.setBackground(bg);
        c.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        parent.addView(c, lp);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(GOOD);
        t.setTextSize(12);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setLetterSpacing(0.06f);
        c.addView(t);
        return c;
    }

    private TextView body(LinearLayout card, boolean mono) {
        TextView t = new TextView(this);
        t.setTextColor(TXT);
        t.setTextSize(mono ? 12 : 14);
        if (mono) t.setTypeface(Typeface.MONOSPACE);
        t.setLineSpacing(0, 1.15f);
        t.setTextIsSelectable(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        card.addView(t, lp);
        return t;
    }

    private LinearLayout row(LinearLayout parent) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        parent.addView(r, lp);
        return r;
    }

    private Button button(LinearLayout row, String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTextColor(TXT);
        GradientDrawable g = new GradientDrawable();
        g.setColor(BTN);
        g.setCornerRadius(dp(12));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), g, null));
        b.setPadding(dp(6), dp(10), dp(6), dp(10));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setStateListAnimator(null);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        if (row.getChildCount() > 0) lp.leftMargin = dp(8);
        row.addView(b, lp);
        return b;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
