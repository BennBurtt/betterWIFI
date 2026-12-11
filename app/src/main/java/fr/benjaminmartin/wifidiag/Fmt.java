package fr.benjaminmartin.wifidiag;

import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;

import java.util.Locale;

/** Petites fonctions de mise en forme. */
final class Fmt {
    static final Locale FR = Locale.FRANCE;

    private Fmt() {}

    static int bandId(int f) {
        if (f >= 2400 && f < 2500) return 2;
        if (f >= 4900 && f < 5925) return 5;
        if (f >= 5925 && f <= 7125) return 6;
        return 0;
    }

    static String band(int f) {
        switch (bandId(f)) {
            case 2: return "2,4 GHz";
            case 5: return "5 GHz";
            case 6: return "6 GHz";
            default: return "?";
        }
    }

    static String bandShort(int f) {
        switch (bandId(f)) {
            case 2: return "2,4";
            case 5: return "5";
            case 6: return "6";
            default: return "?";
        }
    }

    static int channel(int f) {
        if (f == 2484) return 14;
        if (f >= 2412 && f < 2484) return (f - 2407) / 5;
        if (f >= 5000 && f < 5925) return (f - 5000) / 5;
        if (f >= 5925 && f <= 7125) return (f - 5950) / 5;
        return -1;
    }

    static String standard(int s) {
        switch (s) {
            case ScanResult.WIFI_STANDARD_LEGACY: return "Wi-Fi ancien (a/b/g)";
            case ScanResult.WIFI_STANDARD_11N: return "Wi-Fi 4 (802.11n)";
            case ScanResult.WIFI_STANDARD_11AC: return "Wi-Fi 5 (802.11ac)";
            case ScanResult.WIFI_STANDARD_11AX: return "Wi-Fi 6/6E (802.11ax)";
            case ScanResult.WIFI_STANDARD_11AD: return "WiGig (802.11ad)";
            case ScanResult.WIFI_STANDARD_11BE: return "Wi-Fi 7 (802.11be)";
            default: return "norme inconnue";
        }
    }

    static String security(int t) {
        switch (t) {
            case WifiInfo.SECURITY_TYPE_OPEN: return "aucune (réseau ouvert)";
            case WifiInfo.SECURITY_TYPE_WEP: return "WEP (obsolète)";
            case WifiInfo.SECURITY_TYPE_PSK: return "WPA2 Personnel";
            case WifiInfo.SECURITY_TYPE_SAE: return "WPA3 Personnel";
            case WifiInfo.SECURITY_TYPE_EAP: return "WPA2 Entreprise";
            case WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE:
            case WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE_192_BIT: return "WPA3 Entreprise";
            case WifiInfo.SECURITY_TYPE_OWE: return "Enhanced Open (OWE)";
            default: return "inconnue";
        }
    }

    static String quality(int rssi) {
        if (rssi >= -55) return "excellent";
        if (rssi >= -67) return "bon";
        if (rssi >= -75) return "moyen";
        return "faible";
    }

    static int widthMhz(int cw) {
        switch (cw) {
            case ScanResult.CHANNEL_WIDTH_20MHZ: return 20;
            case ScanResult.CHANNEL_WIDTH_40MHZ: return 40;
            case ScanResult.CHANNEL_WIDTH_80MHZ: return 80;
            case ScanResult.CHANNEL_WIDTH_160MHZ:
            case ScanResult.CHANNEL_WIDTH_80MHZ_PLUS_MHZ: return 160;
            case ScanResult.CHANNEL_WIDTH_320MHZ: return 320;
            default: return -1;
        }
    }

    /** Latence lisible : "-" non testé, "échec", sinon ms. */
    static String ms(double v) {
        if (Double.isNaN(v) || v == -2) return "-";
        if (v < 0) return "échec";
        if (v < 10) return String.format(FR, "%.1f", v);
        return String.format(FR, "%.0f", v);
    }

    static String pct(double f) {
        if (f > 0 && f < 0.01) return "<1 %";
        return String.format(FR, "%.0f %%", f * 100);
    }

    static String unquote(String s) {
        if (s == null) return null;
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) return s.substring(1, s.length() - 1);
        return s;
    }
}
