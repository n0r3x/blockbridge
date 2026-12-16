package de.ps5bruecke;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Hält BlockBridge am Laufen, auch wenn die App nicht mehr im Vordergrund ist
 * oder der Bildschirm aus ist.
 *
 * Wichtig ist die Multicast-Sperre: Nur mit ihr lässt Android den Rundruf der
 * Konsole ("Gibt es hier LAN-Spiele?") bis zur App durch.
 */
public final class BrueckenService extends Service {

    static final String AKTION_START = "de.ps5bruecke.START";
    static final String AKTION_STOPP = "de.ps5bruecke.STOPP";
    /** Extra: per startForegroundService gestartet (Schnellschalter) – sofort in den Vordergrund. */
    static final String EXTRA_VORDERGRUND = "vordergrund";

    static final int GESTOPPT = 0;
    static final int STARTET = 1;
    static final int LAEUFT = 2;

    /** Aktueller Zustand, für die Oberfläche. */
    static volatile int zustand = GESTOPPT;
    static volatile String laufendeAdresse = "";

    private static final String KANAL = "bruecke";
    private static final int HINWEIS_ID = 1;

    private final Handler haupt = new Handler(Looper.getMainLooper());
    private volatile Object aktuellerLauf;
    private Process prozess;
    private volatile boolean sucheGesehen;
    private WifiManager.MulticastLock multicastSperre;
    private WifiManager.WifiLock wlanSperre;
    private WifiManager.WifiLock wlanSperreSchnell;
    private PowerManager.WakeLock wachSperre;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String aktion = intent == null ? null : intent.getAction();
        if (!AKTION_START.equals(aktion)) {
            beende();
            return START_NOT_STICKY;
        }
        boolean vordergrundPflicht = intent.getBooleanExtra(EXTRA_VORDERGRUND, false);
        if (zustand != GESTOPPT) {
            if (vordergrundPflicht) {
                imVordergrundHalten(laufendeAdresse);
            }
            return START_NOT_STICKY; // läuft schon
        }

        final List<Favoriten.Eintrag> aktive = Favoriten.aktive(this);
        if (aktive.isEmpty()) {
            Protokoll.melde(T.s(R.string.m_kein_server_angehakt));
            if (vordergrundPflicht) {
                imVordergrundHalten(""); // Android verlangt das nach startForegroundService
            }
            beende();
            return START_NOT_STICKY;
        }

        zustand = STARTET;
        BrueckenKachel.auffrischen(this);
        laufendeAdresse = aktive.size() == 1 ? aktive.get(0).adresse : T.s(R.string.server_anzahl, aktive.size());
        imVordergrundHalten(laufendeAdresse);
        sperrenHolen();
        Favoriten.ZUSTAND.clear();
        Protokoll.anstossen();

        final Object lauf = new Object();
        aktuellerLauf = lauf;
        new Thread(() -> starteKern(lauf, aktive), "kern-start").start();
        return START_NOT_STICKY;
    }

    // ------------------------------------------------------------ der Kern (Go-Programm)

    /**
     * Startet den Kern. Er beantwortet die LAN-Suche der Konsole und schickt sie beim Beitritt
     * direkt zum gewählten Server weiter. Er liegt als "libblockbridge.so" bei der App.
     */
    private void starteKern(Object lauf, List<Favoriten.Eintrag> aktive) {
        File kern = new File(getApplicationInfo().nativeLibraryDir, "libblockbridge.so");
        if (!kern.exists()) {
            fehlerBeimStart(lauf, T.s(R.string.m_kern_fehlt, String.join(", ", Build.SUPPORTED_ABIS)));
            return;
        }
        List<String> befehl = new ArrayList<>();
        befehl.add(kern.getAbsolutePath());
        befehl.add("-sprache");
        befehl.add(T.s(R.string.kern_sprache));
        List<String> wlan = Bruecke.lokaleAdressen();
        if (!wlan.isEmpty()) {
            // Die App kennt die echte WLAN-Adresse; der Kern würde bei aktivem VPN sonst dessen Adresse nehmen.
            befehl.add("-wlan");
            befehl.add(wlan.get(0));
        }
        Https.status = "";
        if (Https.ausfuehrlich(this)) {
            befehl.add("-ausfuehrlich");
        }
        boolean mitHttps = Https.eingerichtet(this);
        if (mitHttps) {
            befehl.add("-duckdns");
            befehl.add(Https.name(this));
        }
        if (spielwegHandy(this)) {
            // Der Weg über dieses Handy hat zuletzt geklappt: gleich beim ersten Versuch nehmen.
            befehl.add("-spielweg");
            befehl.add("handy");
        }
        for (Favoriten.Eintrag e : aktive) {
            befehl.add(e.kernArgument());
        }
        final Process p;
        try {
            ProcessBuilder pb = new ProcessBuilder(befehl);
            pb.directory(getFilesDir());
            pb.environment().put("HOME", getFilesDir().getAbsolutePath());
            pb.environment().put("TMPDIR", getCacheDir().getAbsolutePath());
            if (mitHttps) {
                // Der Token geht nicht über die Befehlszeile, sondern über die Umgebung.
                pb.environment().put("BLOCKBRIDGE_DUCKDNS_TOKEN", Https.token(this));
            }
            p = pb.start();
        } catch (IOException fehler) {
            fehlerBeimStart(lauf, T.s(R.string.m_kern_startfehler, fehler.getMessage()));
            return;
        }
        synchronized (this) {
            if (aktuellerLauf != lauf) {
                p.destroy();
                return;
            }
            prozess = p;
        }
        Thread fehlerLeser = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
                String z;
                while ((z = r.readLine()) != null) {
                    Log.d("BlockBridgeKern", z);
                }
            } catch (IOException egal) {
                // Kern beendet
            }
        }, "kern-stderr");
        fehlerLeser.setDaemon(true);
        fehlerLeser.start();

        haupt.post(() -> {
            if (aktuellerLauf != lauf) {
                return;
            }
            zustand = LAEUFT;
            BrueckenKachel.auffrischen(this);
            Protokoll.anstossen();
            List<String> eigene = Bruecke.lokaleAdressen();
            Protokoll.melde(eigene.isEmpty()
                    ? T.s(R.string.m_kein_wlan)
                    : T.s(R.string.m_eigene_adressen, String.join(", ", eigene)));
            Protokoll.melde(T.s(R.string.m_auf_konsole));
            if (!imHintergrundErlaubt(this)) {
                Protokoll.melde(T.s(R.string.m_hintergrund_aus));
            }
            haupt.postDelayed(() -> {
                if (aktuellerLauf == lauf && !sucheGesehen) {
                    Protokoll.melde(T.s(R.string.m_keine_suche));
                }
            }, 45_000);
        });

        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String z;
            while ((z = r.readLine()) != null) {
                kernZeile(z, aktive);
            }
        } catch (IOException egal) {
            // Kern beendet
        }
        int code;
        try {
            code = p.waitFor();
        } catch (InterruptedException unterbrochen) {
            code = -1;
        }
        final int c = code;
        haupt.post(() -> {
            if (aktuellerLauf == lauf) {
                Protokoll.melde(T.s(R.string.m_kern_beendet, c));
                beende();
            }
        });
    }

    /** Eine Zeile vom Kern: Meldung f\u00fcrs Protokoll oder Zustand f\u00fcr die Liste. */
    private void kernZeile(String z, List<Favoriten.Eintrag> aktive) {
        if (z.startsWith("#S ")) {
            Favoriten.statusZeile(this, z, aktive);
            Protokoll.anstossen();
            return;
        }
        if (z.startsWith("#H ")) {
            Https.kernStatus(z);
            Protokoll.anstossen();
            return;
        }
        if (z.startsWith("#P ")) {
            sucheGesehen = true;
            konsoleSucht();
            return;
        }
        if (z.startsWith("#T ") && (z.endsWith(" spaet") || z.endsWith(" frueh"))) {
            wechselGeklappt();
            return;
        }
        if (z.equals("#A")) {
            serverHatAngenommen();
            return;
        }
        if (z.startsWith("#G ")) {
            try {
                spieleUeberHandy(Integer.parseInt(z.substring(3).trim()));
            } catch (NumberFormatException egal) {
                // unbekanntes Format: ignorieren
            }
            Protokoll.anstossen();
            return;
        }
        if (z.equals("#W handy")) {
            if (!spielwegHandy(this)) {
                setzeSpielwegHandy(this, true);
                Protokoll.melde(T.s(R.string.m_spielweg_gemerkt));
            }
            return;
        }
        if (z.startsWith("#U ")) {
            updateFuerNeuesMinecraft();
            return;
        }
        if (z.startsWith("#")) {
            return;
        }
        Protokoll.melde(z);
    }

    private void fehlerBeimStart(Object lauf, String text) {
        haupt.post(() -> {
            if (aktuellerLauf == lauf) {
                Protokoll.melde(text);
                beende();
            }
        });
    }

    @Override
    public void onDestroy() {
        aufraeumen();
        super.onDestroy();
    }

    private void beende() {
        aufraeumen();
        stopSelf();
    }

    private void aufraeumen() {
        aktuellerLauf = null;
        sucheGesehen = false;
        haupt.removeCallbacks(autoStopp);
        autoVerzoegerung = 0;
        spieleUeberHandy = 0;
        final Process p;
        synchronized (this) {
            p = prozess;
            prozess = null;
        }
        if (p != null) {
            new Thread(() -> {
                try {
                    p.getOutputStream().close(); // Kern endet, wenn seine Eingabe zugeht
                } catch (IOException egal) {
                    // schon zu
                }
                try {
                    if (!p.waitFor(1500, TimeUnit.MILLISECONDS)) {
                        p.destroy();
                        if (!p.waitFor(1000, TimeUnit.MILLISECONDS)) {
                            p.destroyForcibly();
                        }
                    }
                } catch (InterruptedException egal) {
                    p.destroyForcibly();
                }
            }, "kern-stopp").start();
        }
        sperrenFreigeben();
        boolean lief = zustand == LAEUFT;
        zustand = GESTOPPT;
        BrueckenKachel.auffrischen(this);
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (RuntimeException egal) {
            // war nicht im Vordergrund
        }
        if (lief) {
            Protokoll.melde(T.s(R.string.m_gestoppt));
        } else {
            Protokoll.anstossen();
        }
    }

    // ------------------------------------------------------------ Automatisch beenden

    private static final String KEY_AUTO_BEENDEN = "auto_beenden";
    /** Nach dem Wechsel, wenn der Server die Annahme (noch) nicht gemeldet hat. */
    private static final long AUTO_STOPP_MS = 5L * 60 * 1000;
    /**
     * Nachdem der Server die Konsole angenommen hat bzw. das Spiel über dieses Handy zu Ende ist.
     * 3 Minuten wie im Kern (wiederholungsFenster): Kommt die Konsole in dieser Zeit wieder, hat der
     * direkte Weg nicht geklappt, und der nächste Versuch läuft über dieses Handy. Dafür muss
     * BlockBridge dann noch laufen.
     */
    private static final long AUTO_STOPP_ANGENOMMEN_MS = 3L * 60 * 1000;
    /** 0 = kein automatisches Beenden geplant, sonst die aktuelle Wartezeit. */
    private volatile long autoVerzoegerung;

    static boolean autoBeenden(Context c) {
        return c.getSharedPreferences("einstellungen", MODE_PRIVATE).getBoolean(KEY_AUTO_BEENDEN, true);
    }

    static void setzeAutoBeenden(Context c, boolean an) {
        c.getSharedPreferences("einstellungen", MODE_PRIVATE).edit().putBoolean(KEY_AUTO_BEENDEN, an).apply();
    }

    private final Runnable autoStopp = () -> {
        if (zustand == LAEUFT && autoBeenden(this) && spieleUeberHandy == 0) {
            Protokoll.melde(T.s(R.string.auto_gestoppt));
            beende();
        }
    };

    // ------------------------------------------------------------ Spielverbindung über dieses Handy

    private static final String KEY_SPIELWEG_HANDY = "spielweg_handy";
    /** Wie viele Spielverbindungen gerade über dieses Handy laufen (Kernzeile #G). Dann nicht beenden. */
    static volatile int spieleUeberHandy = 0;

    static boolean spielwegHandy(Context c) {
        return c.getSharedPreferences("einstellungen", MODE_PRIVATE).getBoolean(KEY_SPIELWEG_HANDY, false);
    }

    static void setzeSpielwegHandy(Context c, boolean an) {
        c.getSharedPreferences("einstellungen", MODE_PRIVATE).edit().putBoolean(KEY_SPIELWEG_HANDY, an).apply();
    }

    /** Solange das Spiel über dieses Handy läuft, darf sich BlockBridge nicht beenden. */
    private void spieleUeberHandy(int anzahl) {
        int vorher = spieleUeberHandy;
        spieleUeberHandy = Math.max(0, anzahl);
        if (spieleUeberHandy > 0) {
            haupt.removeCallbacks(autoStopp);
            autoVerzoegerung = 0;
        } else if (vorher > 0 && autoBeenden(this)) {
            autoVerzoegerung = AUTO_STOPP_ANGENOMMEN_MS;
            haupt.removeCallbacks(autoStopp);
            haupt.postDelayed(autoStopp, AUTO_STOPP_ANGENOMMEN_MS);
            Protokoll.melde(T.s(R.string.auto_geplant_spielende));
        }
    }

    /** Eine Konsole wurde zum Server weitergeschickt: vorsorglich in 5 Minuten beenden. */
    private void wechselGeklappt() {
        if (!autoBeenden(this) || autoVerzoegerung != 0 || spieleUeberHandy > 0) {
            return;
        }
        autoVerzoegerung = AUTO_STOPP_MS;
        haupt.removeCallbacks(autoStopp);
        haupt.postDelayed(autoStopp, AUTO_STOPP_MS);
        Protokoll.melde(T.s(R.string.auto_geplant));
    }

    /** Der Server hat die Konsole angenommen: nach 3 Minuten beenden, wenn sie nicht wiederkommt. */
    private void serverHatAngenommen() {
        if (!autoBeenden(this) || spieleUeberHandy > 0) {
            return; // läuft das Spiel über dieses Handy, beendet sich BlockBridge erst danach
        }
        boolean schonGemeldet = autoVerzoegerung == AUTO_STOPP_ANGENOMMEN_MS;
        autoVerzoegerung = AUTO_STOPP_ANGENOMMEN_MS;
        haupt.removeCallbacks(autoStopp);
        haupt.postDelayed(autoStopp, AUTO_STOPP_ANGENOMMEN_MS);
        if (!schonGemeldet) {
            Protokoll.melde(T.s(R.string.auto_geplant_angenommen));
        }
    }

    /** Eine Konsole sucht (noch) nach LAN-Spielen: das Beenden verschieben. */
    private void konsoleSucht() {
        long warten = autoVerzoegerung;
        if (warten != 0) {
            haupt.removeCallbacks(autoStopp);
            haupt.postDelayed(autoStopp, warten);
        }
    }

    /** Ist BlockBridge vom Akku-Sparmodus ausgenommen? (Sonst hält manches Handy sie bei Bildschirm aus an.) */
    static boolean imHintergrundErlaubt(Context c) {
        try {
            PowerManager strom = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            return strom.isIgnoringBatteryOptimizations(c.getPackageName());
        } catch (RuntimeException unbekannt) {
            return true;
        }
    }

    // ------------------------------------------------------------ Update bei neuer Minecraft-Version

    private static final String KANAL_UPDATES = "updates";
    private static final int UPDATE_HINWEIS_ID = 2;
    private static volatile long letzteSofortSuche = 0;

    /** Konsole oder Server sind neuer als dieser Kern: gleich bei GitHub nach einem Update fragen. */
    private void updateFuerNeuesMinecraft() {
        if (!Aktualisierung.moeglich(this) || !Aktualisierung.automatisch(this)) {
            return;
        }
        long jetzt = System.currentTimeMillis();
        if (jetzt - letzteSofortSuche < 30L * 60 * 1000) {
            return;
        }
        letzteSofortSuche = jetzt;
        Protokoll.melde(T.s(R.string.m_update_suche_minecraft));
        final Context app = getApplicationContext();
        new Thread(() -> {
            try {
                Versionen.Freigabe f = Aktualisierung.neuere(app);
                if (f == null) {
                    Protokoll.melde(T.s(R.string.m_update_noch_keins));
                } else {
                    Protokoll.melde(T.s(R.string.m_update_da, f.name));
                    updateHinweis(app, f);
                }
            } catch (java.io.IOException fehler) {
                Protokoll.melde(T.s(R.string.m_update_suche_fehler, fehler.getMessage()));
            }
        }, "update-minecraft").start();
    }

    private static void updateHinweis(Context c, Versionen.Freigabe f) {
        try {
            NotificationManager nm = c.getSystemService(NotificationManager.class);
            nm.createNotificationChannel(new NotificationChannel(
                    KANAL_UPDATES, c.getString(R.string.kanal_updates), NotificationManager.IMPORTANCE_DEFAULT));
            PendingIntent oeffnen = PendingIntent.getActivity(c, 3,
                    new Intent(c, MainActivity.class).setAction(Aktualisierung.AKTION_ZEIGEN)
                            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            nm.notify(UPDATE_HINWEIS_ID, new Notification.Builder(c, KANAL_UPDATES)
                    .setSmallIcon(R.drawable.ic_stat_bruecke)
                    .setContentTitle(c.getString(R.string.update_hinweis_titel, f.name))
                    .setContentText(c.getString(R.string.update_hinweis_text))
                    .setAutoCancel(true)
                    .setContentIntent(oeffnen)
                    .build());
        } catch (RuntimeException keineErlaubnis) {
            // Ohne Benachrichtigungs-Erlaubnis steht es trotzdem im Protokoll.
        }
    }

    // ------------------------------------------------------------ Benachrichtigung

    private void imVordergrundHalten(String adresse) {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            NotificationChannel kanal = new NotificationChannel(
                    KANAL, getString(R.string.kanal_name), NotificationManager.IMPORTANCE_LOW);
            kanal.setShowBadge(false);
            nm.createNotificationChannel(kanal);

            int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
            PendingIntent oeffnen = PendingIntent.getActivity(this, 0,
                    new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), flags);
            PendingIntent stoppen = PendingIntent.getService(this, 1,
                    new Intent(this, BrueckenService.class).setAction(AKTION_STOPP), flags);

            Notification.Builder nb = new Notification.Builder(this, KANAL)
                    .setSmallIcon(R.drawable.ic_stat_bruecke)
                    .setContentTitle(getString(R.string.hinweis_titel))
                    .setContentText(adresse)
                    .setOngoing(true)
                    .setShowWhen(false)
                    .setCategory(Notification.CATEGORY_SERVICE)
                    .setContentIntent(oeffnen)
                    .addAction(new Notification.Action.Builder(
                            Icon.createWithResource(this, R.drawable.ic_stat_bruecke),
                            getString(R.string.stoppen_kurz), stoppen).build());
            if (Build.VERSION.SDK_INT >= 31) {
                nb.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
            }
            Notification hinweis = nb.build();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(HINWEIS_ID, hinweis, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(HINWEIS_ID, hinweis);
            }
        } catch (RuntimeException fehler) {
            Protokoll.melde(T.s(R.string.m_kein_dauerbetrieb, fehler.getClass().getSimpleName()));
        }
    }

    // ------------------------------------------------------------ Sperren

    private void sperrenHolen() {
        try {
            WifiManager wlan = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            multicastSperre = wlan.createMulticastLock("ps5bruecke");
            multicastSperre.setReferenceCounted(false);
            multicastSperre.acquire();
            wlanSperre = wlan.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ps5bruecke");
            wlanSperre.setReferenceCounted(false);
            wlanSperre.acquire();
            if (Build.VERSION.SDK_INT >= 29) {
                // Neuere Androids: kurze Antwortzeiten im WLAN, solange die Brücke läuft
                wlanSperreSchnell = wlan.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "ps5bruecke:schnell");
                wlanSperreSchnell.setReferenceCounted(false);
                wlanSperreSchnell.acquire();
            }
        } catch (RuntimeException fehler) {
            Protokoll.melde(T.s(R.string.m_keine_wlan_sperre, fehler.getClass().getSimpleName()));
        }
        try {
            PowerManager strom = (PowerManager) getSystemService(Context.POWER_SERVICE);
            wachSperre = strom.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ps5bruecke:wach");
            wachSperre.setReferenceCounted(false);
            wachSperre.acquire();
        } catch (RuntimeException egal) {
            // dann läuft sie nur bei eingeschaltetem Bildschirm zuverlässig
        }
    }

    private void sperrenFreigeben() {
        try {
            if (multicastSperre != null && multicastSperre.isHeld()) {
                multicastSperre.release();
            }
            if (wlanSperre != null && wlanSperre.isHeld()) {
                wlanSperre.release();
            }
            if (wlanSperreSchnell != null && wlanSperreSchnell.isHeld()) {
                wlanSperreSchnell.release();
            }
            if (wachSperre != null && wachSperre.isHeld()) {
                wachSperre.release();
            }
        } catch (RuntimeException egal) {
            // schon freigegeben
        }
        multicastSperre = null;
        wlanSperre = null;
        wlanSperreSchnell = null;
        wachSperre = null;
    }
}
