package fr.benjaminmartin.wifidiag;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;

import static fr.benjaminmartin.wifidiag.Fmt.FR;
import static fr.benjaminmartin.wifidiag.Fmt.pct;

/** Transforme les mesures en diagnostic lisible. */
final class Analyzer {
    static final int PROBLEM = 2, WATCH = 1, OK = 0, INFO = -1;

    /** Événements comptés par l'activité. */
    static final class Counters {
        int lost, unvalidated, toMobile, bssidChanges, bandChanges;
        int scanSameChannel = -1, scanOverlap24 = -1, scanWidthMhz = -1;
        double speedMbps = -1;
        boolean privateDns;
        String privateDnsName, dnsServer, lastHttpNote;

        void reset() {
            lost = unvalidated = toMobile = bssidChanges = bandChanges = 0;
            lastHttpNote = null;
        }
    }

    static final class Finding {
        final int level;
        final String title, detail;

        Finding(int level, String title, String detail) {
            this.level = level;
            this.title = title;
            this.detail = detail;
        }
    }

    static final class Stat {
        int tested, ok;
        double med = Double.NaN, p95 = Double.NaN, max = Double.NaN;

        double loss() {
            return tested == 0 ? 0 : 1.0 - (double) ok / tested;
        }
    }

    private Analyzer() {}

    static Stat stat(List<Sample> list, ToDoubleFunction<Sample> f, Predicate<Sample> filter) {
        Stat st = new Stat();
        ArrayList<Double> v = new ArrayList<>();
        for (Sample s : list) {
            if (!filter.test(s)) continue;
            double x = f.applyAsDouble(s);
            if (x == -2 || Double.isNaN(x)) continue;
            st.tested++;
            if (x >= 0) {
                st.ok++;
                v.add(x);
            }
        }
        if (!v.isEmpty()) {
            Collections.sort(v);
            st.med = v.get((v.size() - 1) / 2);
            st.p95 = v.get(Math.max(0, (int) Math.ceil(v.size() * 0.95) - 1));
            st.max = v.get(v.size() - 1);
        }
        return st;
    }

    static double median(List<Sample> list, ToDoubleFunction<Sample> f) {
        ArrayList<Double> v = new ArrayList<>();
        for (Sample s : list) {
            double x = f.applyAsDouble(s);
            if (!Double.isNaN(x)) v.add(x);
        }
        if (v.isEmpty()) return Double.NaN;
        Collections.sort(v);
        return v.get((v.size() - 1) / 2);
    }

    static double min(List<Sample> list, ToDoubleFunction<Sample> f) {
        double m = Double.NaN;
        for (Sample s : list) {
            double x = f.applyAsDouble(s);
            if (!Double.isNaN(x) && (Double.isNaN(m) || x < m)) m = x;
        }
        return m;
    }

    private static double frac(List<Sample> list, Predicate<Sample> p) {
        if (list.isEmpty()) return 0;
        int k = 0;
        for (Sample s : list) if (p.test(s)) k++;
        return (double) k / list.size();
    }

    private static int majorityBand(List<Sample> list) {
        int[] c = new int[7];
        for (Sample s : list) c[Fmt.bandId(s.freq)]++;
        int best = 0;
        for (int b : new int[]{2, 5, 6}) if (c[b] > c[best]) best = b;
        return best;
    }

    /** Un épisode continu de mesures en incident. */
    static final class Incident {
        long start, end;
        int n, gwFail, netFail, dnsFail, webFail, notValid, onMobile, absent, screenOff, background;
        int rssiMin = Integer.MAX_VALUE, rssiMax = Integer.MIN_VALUE;
        String bssid;
        int freq = -1;
        String note;

        String describe(java.text.SimpleDateFormat clock) {
            StringBuilder sb = new StringBuilder();
            long dur = (end - start) / 1000 + 3;
            sb.append(clock.format(new java.util.Date(start))).append(" → ").append(clock.format(new java.util.Date(end)))
                    .append(" (").append(dur).append(" s, ").append(n).append(" mesures) : ");
            ArrayList<String> what = new ArrayList<>();
            if (absent > 0) what.add("Wi-Fi absent " + absent + "/" + n);
            if (gwFail > 0) what.add("box injoignable " + gwFail + "/" + n);
            if (netFail > 0) what.add("Internet " + netFail + "/" + n);
            if (dnsFail > 0) what.add("DNS box " + dnsFail + "/" + n);
            if (webFail > 0) what.add("web " + webFail + "/" + n);
            if (notValid > 0) what.add("Android « pas d'internet » " + notValid + "/" + n);
            if (onMobile > 0) what.add("téléphone sur mobile " + onMobile + "/" + n);
            sb.append(String.join(", ", what));
            if (rssiMin != Integer.MAX_VALUE) {
                sb.append(" ; signal ").append(rssiMin == rssiMax ? rssiMin + " dBm" : rssiMin + " à " + rssiMax + " dBm");
            }
            if (freq > 0) sb.append(", ").append(Fmt.band(freq)).append(" canal ").append(Fmt.channel(freq));
            if (bssid != null) sb.append(", borne ").append(bssid);
            sb.append(screenOff == n ? ", écran éteint" : screenOff == 0 ? ", écran allumé" : ", écran éteint " + screenOff + "/" + n);
            sb.append(background == 0 ? ", appli ouverte" : ", appli en arrière-plan");
            if (note != null) sb.append(" ; erreur web : ").append(note);
            return sb.toString();
        }
    }

    /** Regroupe les mesures en incident en épisodes (un épisode se termine après 2 mesures normales). */
    static List<Incident> incidents(List<Sample> all) {
        ArrayList<Incident> out = new ArrayList<>();
        Incident cur = null;
        int good = 0;
        for (Sample s : all) {
            if (s.bad()) {
                if (cur == null) {
                    cur = new Incident();
                    cur.start = s.time;
                    out.add(cur);
                }
                good = 0;
                cur.end = s.time;
                cur.n++;
                if (!s.connected) cur.absent++;
                if (s.gw == -1) cur.gwFail++;
                if (s.net == -1) cur.netFail++;
                if (s.dnsBox == -1) cur.dnsFail++;
                if (s.http == -1) {
                    cur.webFail++;
                    if (s.httpNote != null) cur.note = s.httpNote;
                }
                if (s.connected && !s.validated) cur.notValid++;
                if (!s.defaultWifi) cur.onMobile++;
                if (!s.screenOn) cur.screenOff++;
                if (!s.appVisible) cur.background++;
                if (s.rssi != Integer.MIN_VALUE) {
                    cur.rssiMin = Math.min(cur.rssiMin, s.rssi);
                    cur.rssiMax = Math.max(cur.rssiMax, s.rssi);
                }
                if (s.bssid != null) cur.bssid = s.bssid;
                if (s.freq > 0) cur.freq = s.freq;
            } else if (cur != null && ++good >= 2) {
                cur = null;
            }
        }
        return out;
    }

    static double rssiOf(Sample s) {
        return s.rssi == Integer.MIN_VALUE ? Double.NaN : s.rssi;
    }

    static List<Finding> analyze(List<Sample> all, Counters c) {
        ArrayList<Finding> out = new ArrayList<>();
        if (all.isEmpty()) {
            out.add(new Finding(INFO, "Mesures en cours...",
                    "Une mesure toutes les 3 secondes. Le diagnostic se précise au bout d'une à deux minutes."));
            return out;
        }
        ArrayList<Sample> con = new ArrayList<>();
        for (Sample s : all) if (s.connected) con.add(s);
        int n = con.size();
        double absent = 1.0 - (double) n / all.size();

        double rssiMed = median(con, Analyzer::rssiOf);
        double rssiMin = min(con, Analyzer::rssiOf);
        double rxMed = median(con, s -> s.rxLink > 0 ? s.rxLink : Double.NaN);
        int band = majorityBand(con);
        boolean goodSignal = !Double.isNaN(rssiMed) && rssiMed >= -67;

        Stat gw = stat(con, s -> s.gw, s -> true);
        Stat net = stat(con, s -> s.net, s -> s.gw != -1);
        Stat dnsBox = stat(con, s -> s.dnsBox, s -> s.net >= 0);
        Stat dnsPub = stat(con, s -> s.dnsPub, s -> s.net >= 0);
        Stat http = stat(con, s -> s.http, s -> s.net >= 0);
        double notValidated = frac(con, s -> !s.validated);
        double onMobile = frac(con, s -> !s.defaultWifi);

        // 1. Déconnexions complètes
        if (c.lost > 0) {
            out.add(new Finding(PROBLEM, c.lost + " déconnexion(s) Wi-Fi complète(s)",
                    "Le téléphone a perdu le Wi-Fi " + c.lost + " fois (absent " + pct(absent) + " du temps de test). "
                            + "Regarde dans le journal si le signal était bon juste avant : si oui, c'est la box ou le téléphone qui coupe "
                            + "la liaison (compatibilité Wi-Fi 6/7, WPA3, bascule de bande), pas la portée."));
        } else if (absent >= 0.05 && all.size() >= 20) {
            out.add(new Finding(WATCH, "Wi-Fi absent pendant " + pct(absent) + " du test", "Aucun réseau Wi-Fi connecté pendant une partie des mesures."));
        }

        // 2. Liaison téléphone <-> box
        if (gw.tested >= 15 && gw.loss() >= 0.03) {
            if (goodSignal) {
                out.add(new Finding(PROBLEM, "La liaison téléphone ↔ box décroche malgré un bon signal",
                        String.format(FR, "%s des tests vers la box échouent alors que le signal médian est de %.0f dBm. ", pct(gw.loss()), rssiMed)
                                + "La portée n'est pas en cause : c'est la liaison radio elle-même. Causes fréquentes : compatibilité entre le S25 FE et la box "
                                + "(Wi-Fi 6/7, MLO, WPA3, canaux 160 MHz), canal encombré, économie d'énergie Wi-Fi du téléphone, box saturée.\n"
                                + "À essayer : 1) active « Basse latence » ici et compare ; 2) sur la box, donne un nom différent aux réseaux 2,4 et 5 GHz, "
                                + "désactive le Wi-Fi 7/MLO, fixe un canal et une largeur de 80 MHz ; 3) sur le téléphone, oublie le réseau puis reconnecte-toi."));
            } else {
                out.add(new Finding(PROBLEM, "Signal trop faible ou instable",
                        String.format(FR, "%s des tests vers la box échouent avec un signal médian de %.0f dBm (minimum %.0f dBm). ",
                                pct(gw.loss()), rssiMed, rssiMin)
                                + "Rapproche-toi de la box ou ajoute un point d'accès. En 5 et 6 GHz, la portée est plus courte qu'en 2,4 GHz."));
            }
        }
        boolean gwSpikes = gw.ok >= 15 && gw.med < 20 && gw.p95 > 100;
        if (gwSpikes) {
            out.add(new Finding(WATCH, "Pics de latence entre le téléphone et la box",
                    "Médiane " + Fmt.ms(gw.med) + " ms, mais 5 % des mesures dépassent " + Fmt.ms(gw.p95) + " ms. "
                            + "Typique de l'économie d'énergie Wi-Fi du téléphone, de scans en arrière-plan ou d'interférences. "
                            + "Compare en activant « Basse latence »."));
        }

        // 2b. Délai de base trop élevé vers la box
        if (gw.ok >= 20 && gw.med >= 15) {
            double extra = median(con, s -> s.gw >= 0 && s.net >= 0 ? s.net - s.gw : Double.NaN);
            String why = !Double.isNaN(extra) && extra < 3
                    ? String.format(FR, "Internet n'ajoute que %.1f ms par rapport à la box : les réponses de la box et d'Internet attendent ensemble "
                    + "que le Wi-Fi du téléphone se réveille. C'est la signature d'une économie d'énergie Wi-Fi (côté téléphone ou côté box). ", extra)
                    : "Le délai vient de la liaison Wi-Fi ou de la box elle-même. ";
            out.add(new Finding(WATCH, "Délai téléphone ↔ box anormalement élevé (médiane " + Fmt.ms(gw.med) + " ms)",
                    "Sur un Wi-Fi sain, la box répond en 1 à 5 ms. " + why
                            + "Active « Basse latence » quelques minutes : si le délai tombe sous 10 ms, c'est le téléphone ; sinon, c'est la box."));
        }

        // 2c. Incidents surtout écran éteint ?
        int badN = 0, badOff = 0, off = 0;
        for (Sample s : all) {
            if (!s.screenOn) off++;
            if (s.bad()) {
                badN++;
                if (!s.screenOn) badOff++;
            }
        }
        if (badN >= 5) {
            double fBadOff = (double) badOff / badN, fOff = (double) off / all.size();
            if (fBadOff >= 0.8 && fOff < 0.7) {
                out.add(new Finding(PROBLEM, "Les incidents arrivent surtout écran éteint",
                        pct(fBadOff) + " des mesures en incident ont lieu écran éteint, alors que l'écran n'est éteint que " + pct(fOff)
                                + " du temps. C'est la mise en veille du Wi-Fi du téléphone qui pose problème : batterie de l'appli en « Non restreinte », "
                                + "économie d'énergie désactivée, et vérifie l'option Wi-Fi « Garder le Wi-Fi activé en veille » si One UI la propose."));
            } else if (fBadOff <= 0.2 && fOff > 0.3) {
                out.add(new Finding(INFO, "Les incidents arrivent écran allumé",
                        pct(1 - fBadOff) + " des mesures en incident ont lieu écran allumé : la mise en veille du téléphone n'est pas en cause."));
            }
        }

        // 3. Box <-> Internet
        if (net.tested >= 15 && net.loss() >= 0.03) {
            out.add(new Finding(PROBLEM, "La box répond mais Internet décroche",
                    pct(net.loss()) + " des tests vers Internet échouent alors que la box répond. Le Wi-Fi du téléphone n'est pas en cause : "
                            + "c'est la box, la ligne ou l'opérateur. Vérifie si les autres appareils coupent au même moment, et redémarre la box."));
        } else if (net.ok >= 15 && net.p95 > 300 && net.med < 80 && !gwSpikes) {
            out.add(new Finding(WATCH, "Latence Internet irrégulière",
                    "Médiane " + Fmt.ms(net.med) + " ms mais pointes à " + Fmt.ms(net.p95) + " ms alors que la box répond vite. "
                            + "Souvent une ligne saturée (téléchargement ou sauvegarde sur un autre appareil) ou l'opérateur."));
        }

        // 4. DNS
        boolean pubBlocked = dnsPub.tested >= 15 && dnsPub.loss() >= 0.9;
        if (dnsBox.tested >= 15 && dnsBox.loss() >= 0.05) {
            String srv = c.dnsServer == null ? "" : " (" + c.dnsServer + ")";
            if (c.privateDns) {
                out.add(new Finding(WATCH, "Le DNS de la box répond mal (ton DNS privé le contourne)",
                        pct(dnsBox.loss()) + " des requêtes au DNS de la box" + srv + " échouent, mais ton DNS privé est actif, donc le téléphone ne s'en sert pas. "
                                + "Les autres appareils de la maison peuvent en souffrir."));
            } else {
                out.add(new Finding(PROBLEM, "Le DNS de la box répond mal",
                        pct(dnsBox.loss()) + " des résolutions de noms via la box" + srv + " échouent alors qu'Internet répond. "
                                + "Résultat typique : « connecté, pas d'internet » avec toutes les barres. "
                                + "Solution simple : Paramètres > Connexions > Plus de paramètres de connexion > DNS privé, puis saisis dns.google "
                                + "ou one.one.one.one."));
            }
        }
        if (pubBlocked && dnsBox.tested >= 15 && dnsBox.loss() < 0.05) {
            out.add(new Finding(INFO, "DNS public bloqué sur ce réseau",
                    "Les requêtes directes vers 1.1.1.1 n'aboutissent pas : c'est un filtrage du réseau, sans incidence tant que le DNS de la box fonctionne."));
        }

        // 5. Web
        if (http.tested >= 15 && http.loss() >= 0.05) {
            String extra = c.privateDns
                    ? " Ton DNS privé est actif" + (c.privateDnsName != null ? " (" + c.privateDnsName + ")" : "")
                    + " : s'il est mal réglé, c'est le suspect n°1. Essaie « Automatique » ou « Désactivé »."
                    : " Pistes : portail captif, filtrage par la box (contrôle parental), VPN ou bloqueur de pub.";
            String note = c.lastHttpNote == null ? "" : " Dernière erreur : " + c.lastHttpNote + ".";
            out.add(new Finding(PROBLEM, "Les accès web échouent alors que le réseau répond",
                    pct(http.loss()) + " des requêtes web échouent alors que la box et Internet répondent." + extra + note));
        }

        // 6. Validation Android
        if (c.unvalidated > 0 || (n >= 20 && notValidated >= 0.1)) {
            out.add(new Finding(PROBLEM, "Android a jugé que ce Wi-Fi n'avait pas internet",
                    (c.unvalidated > 0 ? c.unvalidated + " fois pendant le test, " : "")
                            + "non validé " + pct(notValidated) + " du temps. Android vérifie régulièrement l'accès à internet ; quand ce contrôle échoue, "
                            + "il affiche « pas d'internet » et peut passer en 4G/5G, même avec toutes les barres."));
        }

        // 7. Bascule vers les données mobiles
        if (c.toMobile > 0 || (n >= 20 && onMobile >= 0.1)) {
            boolean wifiTestsOk = gw.loss() < 0.03 && net.loss() < 0.03 && http.loss() < 0.05;
            out.add(new Finding(wifiTestsOk ? PROBLEM : WATCH, "Le téléphone bascule sur les données mobiles",
                    c.toMobile + " bascule(s) du Wi-Fi vers le mobile, Wi-Fi inutilisé " + pct(onMobile) + " du temps. "
                            + (wifiTestsOk
                            ? "Pendant ce temps, les tests Wi-Fi de l'appli restent bons : c'est l'option Samsung « Passer aux données mobiles » "
                            + "(Paramètres > Connexions > Wi-Fi > ⋮ > Wi-Fi intelligent, les intitulés varient selon One UI) qui abandonne le Wi-Fi. "
                            + "Désactive-la pour vérifier."
                            : "Ça accompagne les pannes détectées plus haut : le téléphone abandonne le Wi-Fi quand il ne passe plus.")));
        }

        // 8. Itinérance
        if (c.bssidChanges >= 3) {
            out.add(new Finding(WATCH, "Changements de borne fréquents (" + c.bssidChanges + ")",
                    "Le téléphone passe d'une borne à l'autre (répéteur, mesh ou box multi-bandes). Chaque bascule peut couper quelques secondes. "
                            + "Teste près d'une seule borne ou débranche temporairement le répéteur."));
        }
        if (c.bandChanges >= 3) {
            out.add(new Finding(WATCH, "Bascules fréquentes entre bandes (" + c.bandChanges + ")",
                    "La box pousse le téléphone entre 2,4 et 5/6 GHz (option « band steering » ou « smart connect »). "
                            + "Désactive-la sur la box et donne un nom différent à chaque bande."));
        }

        // 9. Qualité radio
        if (!Double.isNaN(rssiMed) && rssiMed >= -60 && band >= 5 && !Double.isNaN(rxMed) && rxMed < 100) {
            out.add(new Finding(WATCH, String.format(FR, "Débit de liaison faible pour un si bon signal (%.0f Mbps)", rxMed),
                    String.format(FR, "Avec %.0f dBm en %d GHz, la liaison devrait dépasser plusieurs centaines de Mbps. ", rssiMed, band)
                            + "Interférences, canal encombré ou largeur de canal réduite : lance « Scanner les voisins »."));
        }
        if (band == 2 && c.scanOverlap24 >= 6) {
            out.add(new Finding(WATCH, "Canal 2,4 GHz encombré (" + c.scanOverlap24 + " réseaux voisins qui se chevauchent)",
                    "En 2,4 GHz, les réseaux sur des canaux proches se gênent. Préfère le 5 GHz, ou règle la box sur le canal 1, 6 ou 11 le moins chargé."));
        } else if (band >= 5 && c.scanSameChannel >= 4) {
            out.add(new Finding(WATCH, "Canal encombré (" + c.scanSameChannel + " autres réseaux sur le même canal)",
                    "Change de canal sur la box (ou laisse-la choisir automatiquement après un redémarrage)."));
        }
        if (c.scanWidthMhz >= 160) {
            out.add(new Finding(INFO, "Ta borne émet sur " + c.scanWidthMhz + " MHz de large",
                    "C'est rapide mais plus sensible aux interférences, et certains téléphones le gèrent mal. Si ça décroche, essaie 80 MHz dans les réglages de la box."));
        }

        // 10. Test A/B du mode basse latence
        ArrayList<Sample> with = new ArrayList<>(), without = new ArrayList<>();
        for (Sample s : con) (s.lowLatency ? with : without).add(s);
        if (with.size() >= 20 && without.size() >= 20) {
            Stat a = stat(without, s -> s.gw, s -> true), b = stat(with, s -> s.gw, s -> true);
            String cmp = "Sans : médiane " + Fmt.ms(a.med) + " ms, p95 " + Fmt.ms(a.p95) + " ms, pertes " + pct(a.loss())
                    + ". Avec : médiane " + Fmt.ms(b.med) + " ms, p95 " + Fmt.ms(b.p95) + " ms, pertes " + pct(b.loss()) + ". ";
            boolean better = (a.loss() - b.loss() >= 0.02)
                    || (!Double.isNaN(a.p95) && !Double.isNaN(b.p95) && a.p95 > 2 * b.p95 && a.p95 - b.p95 > 30)
                    || (!Double.isNaN(a.med) && !Double.isNaN(b.med) && a.med > 2 * b.med && a.med - b.med > 10);
            if (better) {
                out.add(new Finding(PROBLEM, "Le mode basse latence améliore nettement la liaison",
                        cmp + "L'économie d'énergie Wi-Fi du téléphone est en cause. Pistes : mise à jour logicielle, désactiver l'économie "
                                + "d'énergie et la batterie adaptative, puis signaler le bug à Samsung (Samsung Members > Signaler un problème)."));
            } else {
                out.add(new Finding(INFO, "Le mode basse latence ne change rien", cmp + "L'économie d'énergie Wi-Fi du téléphone n'est pas la cause."));
            }
        }

        // 11. Débit réel
        if (c.speedMbps >= 0 && c.speedMbps < 10) {
            out.add(new Finding(WATCH, String.format(FR, "Débit réel très faible (%.1f Mbit/s)", c.speedMbps),
                    "Compare avec un autre appareil au même endroit : s'il est aussi lent, c'est la box ou la ligne."));
        }

        boolean anyProblem = false;
        for (Finding f : out) if (f.level >= WATCH) anyProblem = true;

        if (n < 20) {
            out.add(new Finding(INFO, "Collecte en cours (" + n + "/20 mesures)", "Le diagnostic complet apparaît après une minute environ."));
        } else if (!anyProblem) {
            out.add(new Finding(OK, "Aucune anomalie pendant ce test",
                    "Box, Internet, DNS et web répondent normalement (" + n + " mesures). Laisse l'appli ouverte au moment où le Wi-Fi « bugge » : "
                            + "c'est là que le diagnostic devient parlant."));
        }
        if (anyProblem && goodSignal) {
            out.add(new Finding(INFO, "Pourquoi toutes les barres et pas de connexion ?",
                    "Les barres ne mesurent que la puissance du signal radio. Elles ne disent rien de ce qui passe dedans : on peut avoir un signal "
                            + "parfait et une liaison qui perd des paquets, un DNS en panne ou une box qui ne route plus."));
        }

        out.sort(Comparator.comparingInt((Finding f) -> -f.level));
        return out;
    }
}
