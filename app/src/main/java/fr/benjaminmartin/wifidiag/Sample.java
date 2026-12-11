package fr.benjaminmartin.wifidiag;

/** Une mesure (toutes les 3 s). Latences en ms : -1 = échec, -2 = non testé. */
final class Sample {
    long time;
    boolean connected;    // un réseau Wi-Fi est connecté
    boolean validated;    // Android considère que ce Wi-Fi a accès à internet
    boolean defaultWifi;  // le téléphone utilise réellement le Wi-Fi (et pas les données mobiles)
    boolean lowLatency;   // mode basse latence actif pendant la mesure
    int rssi = Integer.MIN_VALUE;
    int txLink = -1, rxLink = -1, freq = -1;
    String bssid;
    double gw = -2, net = -2, dnsBox = -2, dnsPub = -2, http = -2;
    String httpNote;
}
