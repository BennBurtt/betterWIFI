package fr.benjaminmartin.wifidiag;

/** Une mesure (toutes les 3 s). Latences en ms : -1 = échec, -2 = non testé. */
final class Sample {
    long time;
    boolean connected;    // un réseau Wi-Fi est connecté
    boolean validated;    // Android considère que ce Wi-Fi a accès à internet
    boolean defaultWifi;  // le téléphone utilise réellement le Wi-Fi (et pas les données mobiles)
    boolean screenOn;     // écran allumé
    boolean appVisible;   // betterWIFI au premier plan
    boolean lowLatency;   // mode basse latence réellement actif (il ne l'est qu'appli visible et écran allumé)
    int rssi = Integer.MIN_VALUE;
    int txLink = -1, rxLink = -1, freq = -1;
    String bssid;
    double gw = -2, net = -2, dnsBox = -2, dnsPub = -2, http = -2;
    String httpNote;

    /** Une mesure « en incident » : quelque chose ne passe pas, ou Android/Samsung lâche le Wi-Fi. */
    boolean bad() {
        return !connected || gw == -1 || net == -1 || dnsBox == -1 || http == -1 || !validated || !defaultWifi;
    }
}
