package fr.benjaminmartin.wifidiag;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Service de premier plan : garde les mesures actives appli fermée et écran éteint
 * (notification permanente + verrou de réveil du processeur).
 */
public class MeasureService extends Service {
    static final String ACTION_STOP = "fr.benjaminmartin.wifidiag.STOP";
    private static final String CH_STATUS = "mesure", CH_ALERT = "alertes";
    private static final int ID_STATUS = 1;

    static volatile boolean active = false;

    private PowerManager.WakeLock wakeLock;
    private NotificationManager nm;
    private int alertId = 100;

    static void start(Context c) {
        c.startForegroundService(new Intent(c, MeasureService.class));
    }

    static void stop(Context c) {
        c.stopService(new Intent(c, MeasureService.class));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        nm = getSystemService(NotificationManager.class);
        createChannels();
        Notification n = buildStatus("Démarrage des mesures...");
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(ID_STATUS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(ID_STATUS, n);
        }
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "betterWIFI:mesure");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        }
        active = true;
        Engine e = Engine.get(this);
        e.setNotifier(new Engine.Notifier() {
            @Override
            public void status(String text) {
                if (active) nm.notify(ID_STATUS, buildStatus(text));
            }

            @Override
            public void alert(String title, String text) {
                Notification a = new Notification.Builder(MeasureService.this, CH_ALERT)
                        .setSmallIcon(R.drawable.ic_stat)
                        .setContentTitle(title)
                        .setContentText(text)
                        .setStyle(new Notification.BigTextStyle().bigText(text))
                        .setAutoCancel(true)
                        .setContentIntent(openApp())
                        .build();
                nm.notify(alertId, a);
                alertId = alertId >= 140 ? 100 : alertId + 1;
            }
        });
        e.start();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        active = false;
        Engine e = Engine.get(this);
        e.setNotifier(null);
        e.stop();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createChannels() {
        NotificationChannel status = new NotificationChannel(CH_STATUS, "Mesure en cours", NotificationManager.IMPORTANCE_LOW);
        status.setDescription("Notification permanente pendant les mesures");
        status.setShowBadge(false);
        NotificationChannel alerts = new NotificationChannel(CH_ALERT, "Alertes Wi-Fi", NotificationManager.IMPORTANCE_HIGH);
        alerts.setDescription("Coupures et délai anormal détectés pendant les mesures");
        nm.createNotificationChannel(status);
        nm.createNotificationChannel(alerts);
    }

    private PendingIntent openApp() {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification buildStatus(String text) {
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, MeasureService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CH_STATUS)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("betterWIFI mesure ton Wi-Fi")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setContentIntent(openApp())
                .addAction(new Notification.Action.Builder((Icon) null, "Arrêter les mesures", stop).build())
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .build();
    }
}
