package fr.benjaminmartin.wifidiag;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import static fr.benjaminmartin.wifidiag.Fmt.FR;

/** Écran de l'appli. Les mesures elles-mêmes tournent dans Engine, porté par MeasureService. */
public class MainActivity extends Activity {

    static final int BG = 0xFF0F1113, CARD = 0xFF1B1E22, BTN = 0xFF2A2F35, TXT = 0xFFE6E8EB, SUB = 0xFF98A0A8;
    static final int GOOD = 0xFF35C27A, WARN = 0xFFF2A93B, BAD = 0xFFEF5350, BLUE = 0xFF4FA3FF,
            PURPLE = 0xFFB388FF, YELLOW = 0xFFFFD166;

    private Engine engine;
    private boolean batteryAsked = false;

    private TextView statusTv, verdictTv, fileTv, connTv, liveTv, diagTv, incTv, eventsTv, scanTv, speedTv;
    private Button btnRun, btnLowLat, btnSpeed;
    private GraphView graph;

    // ------------------------------------------------------------------ cycle de vie

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        engine = Engine.get(this);
        buildUi();
        askPermissions();
        if (!engine.running) MeasureService.start(this);
    }

    @Override
    protected void onStart() {
        super.onStart();
        engine.appVisible = true;
        engine.setListener(this::refresh);
        refresh();
    }

    @Override
    protected void onStop() {
        super.onStop();
        engine.appVisible = false;
        engine.setListener(null);
        engine.saveAnalysis(null);
    }

    private void askPermissions() {
        ArrayList<String> want = new ArrayList<>();
        want.add(Manifest.permission.ACCESS_FINE_LOCATION);
        want.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        if (Build.VERSION.SDK_INT >= 33) {
            want.add(Manifest.permission.NEARBY_WIFI_DEVICES);
            want.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        ArrayList<String> need = new ArrayList<>();
        for (String p : want) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need.add(p);
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), 1);
        else askBattery();
    }

    /** Sans ça, Samsung peut endormir l'appli et couper les mesures écran éteint. */
    private void askBattery() {
        if (batteryAsked || engine.pm.isIgnoringBatteryOptimizations(getPackageName())) return;
        batteryAsked = true;
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            toast("Mets la batterie de betterWIFI sur « Non restreinte » dans Paramètres > Applications.");
        }
    }

    private boolean hasLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        engine.reRegisterWifi();
        if (!hasLocationPermission()) {
            toast("Sans l'autorisation de localisation, Android masque le nom du réseau et les réseaux voisins.");
        }
        askBattery();
        refresh();
    }

    // ------------------------------------------------------------------ actions

    private void toggleRun() {
        if (engine.running) MeasureService.stop(this);
        else MeasureService.start(this);
        btnRun.postDelayed(this::refresh, 300);
    }

    private void scanNeighbors() {
        if (!hasLocationPermission()) {
            askPermissions();
            toast("Autorise la localisation : Android l'exige pour lister les réseaux Wi-Fi.");
            return;
        }
        if (!engine.locationOn()) toast("Active la localisation du téléphone, sinon le scan revient vide.");
        boolean started = engine.scan();
        scanTv.setText(started ? "Scan en cours..." : "Android limite les scans (4 toutes les 2 minutes) : affichage du dernier scan disponible...");
    }

    private void speedTest() {
        if (engine.wifiNet == null) {
            toast("Pas de Wi-Fi connecté.");
            return;
        }
        engine.speedTest();
    }

    /** « Envoyer l'analyse » : met à jour le fichier puis ouvre le partage (pour le joindre à Claude). */
    private void exportReport() {
        if (engine.samples.isEmpty()) {
            toast("Pas encore de mesures à exporter.");
            return;
        }
        engine.saveAnalysis(uri -> {
            if (uri == null) {
                toast("Impossible d'enregistrer le fichier d'analyse.");
                return;
            }
            toast("Fichier enregistré : Téléchargements/betterWIFI/" + engine.analysisName);
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_STREAM, uri);
            i.putExtra(Intent.EXTRA_SUBJECT, "Analyse betterWIFI " + engine.analysisName);
            i.setClipData(ClipData.newRawUri(engine.analysisName, uri));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(i, "Envoyer le fichier d'analyse"));
        });
    }

    // ------------------------------------------------------------------ affichage

    private void refresh() {
        if (statusTv == null) return;
        long mins = engine.startedAt == 0 ? 0 : (System.currentTimeMillis() - engine.startedAt) / 60000;
        statusTv.setText(engine.running
                ? String.format(FR, "● Mesure en cours, même appli fermée : %d mesures, %d min", engine.samples.size(), mins)
                : "❚❚ Mesures arrêtées (" + engine.samples.size() + " mesures)");
        statusTv.setTextColor(engine.running ? GOOD : WARN);
        btnRun.setText(engine.running ? "Arrêter" : "Reprendre");
        btnLowLat.setText(engine.lowLatency ? "Basse latence\nACTIVÉE" : "Basse latence\ndésactivée");
        btnSpeed.setEnabled(!engine.speedRunning);

        engine.syncCounters();
        List<Analyzer.Finding> fs = Analyzer.analyze(engine.samples, engine.counters);
        Analyzer.Finding top = fs.get(0);
        verdictTv.setText(top.title);
        verdictTv.setTextColor(levelColor(top.level));
        fileTv.setText(engine.analysisName == null
                ? "Fichier d'analyse : créé automatiquement après 30 secondes de mesures."
                : "Fichier d'analyse : Téléchargements/betterWIFI/" + engine.analysisName
                + (engine.lastSavedOkAt > 0 ? "\nEnregistré automatiquement, dernière sauvegarde à " + engine.clock.format(new Date(engine.lastSavedOkAt)) : ""));
        diagTv.setText(diagText(fs));
        incTv.setText(incidentsText());
        connTv.setText(engine.connectionText());
        liveTv.setText(engine.liveText());
        graph.setData(engine.samples);
        eventsTv.setText(eventsText());
        if (engine.scanReport != null) scanTv.setText(engine.scanReport);
        if (engine.speedReport != null) speedTv.setText(engine.speedReport);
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

    private String incidentsText() {
        List<Analyzer.Incident> inc = Analyzer.incidents(engine.samples);
        if (inc.isEmpty()) return "Aucun incident pour l'instant. Chaque coupure apparaîtra ici avec son heure, sa durée et ce qui a lâché.";
        StringBuilder sb = new StringBuilder();
        sb.append(inc.size()).append(" incident(s), le plus récent en haut :\n\n");
        for (int i = inc.size() - 1, k = 0; i >= 0 && k < 15; i--, k++) {
            sb.append("• ").append(inc.get(i).describe(engine.clock)).append("\n\n");
        }
        return sb.toString().trim();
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
        for (int i = engine.events.size() - 1; i >= 0 && k < 80; i--, k++) {
            Engine.Ev e = engine.events.get(i);
            int a = sb.length();
            sb.append(engine.clock.format(new Date(e.time))).append("  ");
            sb.setSpan(new ForegroundColorSpan(SUB), a, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            int b = sb.length();
            sb.append(e.msg);
            sb.setSpan(new ForegroundColorSpan(e.color == SUB ? TXT : e.color), b, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append('\n');
        }
        if (k == 0) sb.append("Rien pour l'instant.");
        return sb;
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
        ((LinearLayout.LayoutParams) verdictTv.getLayoutParams()).topMargin = dp(4);
        fileTv = text(root, "", 12, SUB, false);
        ((LinearLayout.LayoutParams) fileTv.getLayoutParams()).topMargin = dp(4);

        LinearLayout row1 = row(root);
        btnRun = button(row1, "Arrêter", v -> toggleRun());
        button(row1, "Effacer", v -> engine.clear());
        btnLowLat = button(row1, "Basse latence\ndésactivée", v -> engine.toggleLowLatency());
        LinearLayout row2 = row(root);
        button(row2, "Scanner\nles voisins", v -> scanNeighbors());
        btnSpeed = button(row2, "Test\nde débit", v -> speedTest());
        button(row2, "Envoyer\nl'analyse", v -> exportReport());

        LinearLayout cDiag = card(root, "DIAGNOSTIC");
        diagTv = body(cDiag, false);

        LinearLayout cInc = card(root, "INCIDENTS");
        incTv = body(cInc, false);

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
        help.setText("1. Les mesures tournent en continu, même appli fermée et écran éteint (notification « betterWIFI mesure ton Wi-Fi »). "
                + "Utilise ton téléphone normalement : quand le Wi-Fi « bugge », c'est enregistré avec l'heure exacte.\n"
                + "2. Toutes les 3 s : box, Internet, DNS et web, uniquement par le Wi-Fi. Une alerte s'affiche en cas de coupure (au plus une par minute) "
                + "et si le délai vers la box est trop élevé.\n"
                + "3. « Basse latence » coupe l'économie d'énergie Wi-Fi, mais seulement appli ouverte et écran allumé : laisse l'appli à l'écran "
                + "quelques minutes pour comparer.\n"
                + "4. Le fichier d'analyse (diagnostic + incidents + toutes les mesures + consignes pour Claude) s'enregistre chaque minute dans "
                + "Téléchargements/betterWIFI. « Envoyer l'analyse » le met à jour et ouvre le partage : joins-le à une nouvelle conversation avec Claude.\n"
                + "5. Pour arrêter : bouton « Arrêter » ici ou dans la notification. Les mesures consomment un peu de batterie.");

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
