package fr.benjaminmartin.wifidiag;

/** Prompt placé en tête du fichier d'analyse : il suffit de joindre le fichier à une conversation avec Claude. */
final class Prompt {
    private Prompt() {}

    static final String TEXT = """
            ===================== PROMPT POUR CLAUDE =====================
            Tu es un expert des réseaux Wi-Fi (Android, Samsung One UI, box d'opérateurs français).
            Ce fichier vient de betterWIFI, une appli de diagnostic installée sur mon Samsung Galaxy S25 FE.
            Mon problème : le Wi-Fi affiche 4 ou 5 barres, mais par moments la connexion ne passe plus du tout ou très mal.
            Analyse ce fichier en détail et dis-moi précisément d'où vient le problème et quoi faire.

            COMMENT L'APPLI MESURE
            Toutes les 3 s, en continu, même appli fermée et écran éteint (service de premier plan), uniquement par le Wi-Fi,
            jamais par les données mobiles. Colonnes de la section CSV :
            - heure : HH:mm:ss (la date de début est dans l'en-tête du rapport).
            - wifi : 1 si un réseau Wi-Fi est connecté.
            - valide : 1 si Android considère que ce Wi-Fi a accès à internet (NET_CAPABILITY_VALIDATED).
            - wifi_utilise : 1 si le Wi-Fi est la connexion réellement utilisée par le téléphone
              (0 = Samsung/Android est passé sur les données mobiles, même si le Wi-Fi reste connecté).
            - ecran : 1 écran allumé, 0 écran éteint. appli : 1 si betterWIFI était à l'écran.
            - basse_lat : 1 si le verrou WIFI_MODE_FULL_LOW_LATENCY était réellement actif
              (économie d'énergie Wi-Fi coupée ; Android ne l'applique qu'appli à l'écran et écran allumé).
            - signal (dBm), tx / rx (débit de liaison radio en Mbps), freq (MHz), borne (2 derniers octets du BSSID).
            - box : ping ICMP de la passerelle (la box). Si la box ignore le ping, connexion TCP port 80 ou 53 (voir journal).
            - internet : ping de 1.1.1.1, puis 8.8.8.8 en secours (TCP 443 si l'ICMP est indisponible).
            - dns_box : requête DNS directe (UDP 53) au serveur DNS annoncé par le Wi-Fi, sans cache Android.
            - dns_pub : même requête vers 1.1.1.1.
            - web : GET http://connectivitycheck.gstatic.com/generate_204, le test qu'Android utilise pour valider
              le Wi-Fi. Il passe par le DNS système, donc par le DNS privé s'il est actif.
            - Latences en ms. « X » = pas de réponse dans le délai (1 s pour les pings, 1,5 s DNS, 3 s web).
              Vide = non testé (Wi-Fi absent).
            - Toutes les sondes partent en même temps. Si internet ≈ box à chaque mesure, les réponses attendent
              ensemble avant d'atteindre le téléphone (piste : économie d'énergie Wi-Fi).
            - Les sections avant les mesures brutes (diagnostic automatique, liste des incidents, connexion, statistiques,
              débit, voisins, journal) sont produites par l'appli : vérifie-les, ne les recopie pas.
            - Un incident = mesures consécutives où quelque chose échoue, ou où Android ne valide plus le Wi-Fi,
              ou où le téléphone n'utilise plus le Wi-Fi.

            CE QUE JE TE DEMANDE
            1. Si tu peux exécuter du code, analyse la section CSV avec du code plutôt qu'à l'œil. Recalcule les taux
               d'échec et les latences (médiane, p95), globalement et par tranches de temps, et dis si tu es d'accord
               avec le diagnostic automatique.
            2. Localise où la chaîne casse pendant les incidents : radio téléphone <-> box, box <-> Internet, DNS, web,
               ou décision d'Android/Samsung (Wi-Fi non validé, bascule vers les données mobiles) alors que les tests passent.
            3. Dresse la chronologie des incidents (début, durée, ce qui échoue, signal, borne et bande à ce moment) et
               cherche les corrélations : écran allumé ou éteint, appli ouverte ou non, signal, débit de liaison,
               changement de borne ou de bande, mode basse latence, régularité dans le temps, réseaux voisins.
            4. Classe les causes probables de la plus à la moins probable, avec pour chacune les preuves chiffrées
               tirées du fichier et ton niveau de confiance.
            5. Donne les actions concrètes dans l'ordre : réglages du S25 FE (chemin des menus One UI) et réglages de
               la box. Pour chacune, dis ce que je devrais observer dans une nouvelle mesure si c'était bien la cause.
            6. Dis ce que ces données ne permettent pas de trancher et quel test refaire avec l'appli pour le savoir
               (par exemple : avec « Basse latence » activé, près de la box, sur l'autre bande, avec un autre appareil).
            Réponds en français, clairement, pour quelqu'un qui n'est pas ingénieur réseau. Va droit au but.
            ===================== FIN DU PROMPT =====================

            """;
}
