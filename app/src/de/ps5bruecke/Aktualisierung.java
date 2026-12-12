package de.ps5bruecke;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;

/**
 * Selbst-Update über GitHub-Releases:
 * neueste Version abfragen → APK laden → prüfen (Paket, Version, Signaturschlüssel)
 * → Android installiert sie nach Rückfrage beim Nutzer.
 */
final class Aktualisierung {

    /** Aktion, mit der Android das Ergebnis der Installation an MainActivity meldet. */
    static final String AKTION_ERGEBNIS = "de.ps5bruecke.UPDATE_ERGEBNIS";

    private static final String EINSTELLUNGEN = "aktualisierung";
    private static final String KEY_AUTO = "automatisch";
    private static final String KEY_ZULETZT = "zuletzt_gesucht";
    private static final long ABSTAND = 6L * 60 * 60 * 1000;    // beim Öffnen höchstens alle 6 Stunden
    /** Aktion: Benachrichtigung „Update ist da“ wurde angetippt. */
    static final String AKTION_ZEIGEN = "de.ps5bruecke.UPDATE_ZEIGEN";
    private static final long HOECHSTENS = 200L * 1024 * 1024;  // Schutz vor riesigen Dateien

    /** Wird während des Ladens regelmäßig aufgerufen (Prozent 0–100, -1 = unbekannt). */
    interface Fortschritt {
        void stand(int prozent);

        boolean abgebrochen();
    }

    private Aktualisierung() {
    }

    static String quelle(Context c) {
        return c.getString(R.string.update_quelle).trim();
    }

    static boolean moeglich(Context c) {
        return Versionen.quelleGueltig(quelle(c));
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(EINSTELLUNGEN, Context.MODE_PRIVATE);
    }

    static boolean automatisch(Context c) {
        return prefs(c).getBoolean(KEY_AUTO, true);
    }

    static void setzeAutomatisch(Context c, boolean an) {
        prefs(c).edit().putBoolean(KEY_AUTO, an).apply();
    }

    /** Soll beim Öffnen der App still gesucht werden? */
    static boolean faellig(Context c) {
        long zuletzt = prefs(c).getLong(KEY_ZULETZT, 0);
        long jetzt = System.currentTimeMillis();
        return moeglich(c) && automatisch(c) && (jetzt - zuletzt > ABSTAND || jetzt < zuletzt);
    }

    static void merkeGesucht(Context c) {
        prefs(c).edit().putLong(KEY_ZULETZT, System.currentTimeMillis()).apply();
    }

    static String installierteVersion(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException unmoeglich) {
            return "0";
        }
    }

    // ------------------------------------------------------------ Abfrage (Hintergrund-Thread)

    /** Fragt GitHub nach der neuesten Version. Gibt null zurück, wenn keine neuere da ist. */
    static Versionen.Freigabe neuere(Context c) throws IOException {
        HttpURLConnection v = (HttpURLConnection) new URL(
                "https://api.github.com/repos/" + quelle(c) + "/releases/latest").openConnection();
        v.setConnectTimeout(15_000);
        v.setReadTimeout(20_000);
        v.setRequestProperty("Accept", "application/vnd.github+json");
        v.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
        v.setRequestProperty("User-Agent", "BlockBridge/" + installierteVersion(c));
        try {
            int code = v.getResponseCode();
            if (code == 404) {
                throw new IOException(T.s(R.string.u_keine_version));
            }
            if (code == 403 || code == 429) {
                throw new IOException(T.s(R.string.u_bremst));
            }
            if (code != 200) {
                throw new IOException(T.s(R.string.u_code, code));
            }
            Versionen.Freigabe f;
            try {
                f = Versionen.auswerten(lesen(v.getInputStream(), 2 * 1024 * 1024));
            } catch (org.json.JSONException kaputt) {
                throw new IOException(T.s(R.string.u_unverstaendlich));
            }
            merkeGesucht(c);
            if (Versionen.vergleiche(f.name, installierteVersion(c)) <= 0) {
                return null;
            }
            if (f.apkAdresse.isEmpty()) {
                throw new IOException(T.s(R.string.u_keine_apk, f.name));
            }
            return f;
        } finally {
            v.disconnect();
        }
    }

    private static String lesen(InputStream in, int max) throws IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] puffer = new byte[16 * 1024];
            int n;
            while ((n = i.read(puffer)) > 0) {
                b.write(puffer, 0, n);
                if (b.size() > max) {
                    throw new IOException(T.s(R.string.u_antwort_zu_gross));
                }
            }
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** Lädt die APK in den Zwischenspeicher der App. */
    static File laden(Context c, Versionen.Freigabe f, Fortschritt fs) throws IOException {
        File ziel = new File(c.getCacheDir(), "aktualisierung.apk");
        HttpURLConnection v = (HttpURLConnection) new URL(f.apkAdresse).openConnection();
        v.setInstanceFollowRedirects(true);   // GitHub leitet auf seinen Download-Server um
        v.setConnectTimeout(15_000);
        v.setReadTimeout(30_000);
        v.setRequestProperty("Accept", "application/octet-stream");
        v.setRequestProperty("User-Agent", "BlockBridge/" + installierteVersion(c));
        try {
            int code = v.getResponseCode();
            if (code != 200) {
                throw new IOException(T.s(R.string.u_download_code, code));
            }
            long gesamt = v.getContentLengthLong() > 0 ? v.getContentLengthLong() : f.groesse;
            if (gesamt > HOECHSTENS) {
                throw new IOException(T.s(R.string.u_zu_gross));
            }
            long geschrieben = 0;
            int zuletzt = -2;
            try (InputStream in = v.getInputStream(); OutputStream out = new FileOutputStream(ziel)) {
                byte[] puffer = new byte[64 * 1024];
                int n;
                while ((n = in.read(puffer)) > 0) {
                    if (fs.abgebrochen()) {
                        throw new IOException(T.s(R.string.u_abgebrochen));
                    }
                    out.write(puffer, 0, n);
                    geschrieben += n;
                    if (geschrieben > HOECHSTENS) {
                        throw new IOException(T.s(R.string.u_zu_gross));
                    }
                    int p = gesamt > 0 ? (int) (geschrieben * 100 / gesamt) : -1;
                    if (p != zuletzt) {
                        zuletzt = p;
                        fs.stand(p);
                    }
                }
            }
            if (f.groesse > 0 && geschrieben != f.groesse) {
                throw new IOException(T.s(R.string.u_unvollstaendig));
            }
            return ziel;
        } catch (IOException fehler) {
            //noinspection ResultOfMethodCallIgnored
            ziel.delete();
            throw fehler;
        } finally {
            v.disconnect();
        }
    }

    // ------------------------------------------------------------ Prüfen und Installieren

    /** Prüft, dass die Datei BlockBridge ist, neuer ist und denselben Signaturschlüssel hat. */
    @SuppressWarnings("deprecation")
    static void pruefen(Context c, File apk) throws IOException {
        PackageManager pm = c.getPackageManager();
        int art = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        PackageInfo neu = pm.getPackageArchiveInfo(apk.getPath(), art);
        if (neu == null) {
            throw new IOException(T.s(R.string.u_keine_app));
        }
        if (!c.getPackageName().equals(neu.packageName)) {
            throw new IOException(T.s(R.string.u_nicht_blockbridge));
        }
        PackageInfo alt;
        try {
            alt = pm.getPackageInfo(c.getPackageName(), art);
        } catch (PackageManager.NameNotFoundException unmoeglich) {
            throw new IOException(T.s(R.string.u_installiert_fehlt));
        }
        if (versionsNummer(neu) <= versionsNummer(alt)) {
            throw new IOException(T.s(R.string.u_nicht_neuer));
        }
        Set<String> neueSchluessel = schluessel(neu);
        Set<String> alteSchluessel = schluessel(alt);
        // Kann Android die Signatur der Datei nicht vorab lesen, prüft spätestens die Installation selbst.
        if (!neueSchluessel.isEmpty() && !alteSchluessel.isEmpty()) {
            neueSchluessel.retainAll(alteSchluessel);
            if (neueSchluessel.isEmpty()) {
                throw new IOException(T.s(R.string.u_falscher_schluessel));
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static long versionsNummer(PackageInfo p) {
        return Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode;
    }

    @SuppressWarnings("deprecation")
    private static Set<String> schluessel(PackageInfo p) {
        Signature[] liste = null;
        if (Build.VERSION.SDK_INT >= 28) {
            if (p.signingInfo != null) {
                liste = p.signingInfo.hasMultipleSigners()
                        ? p.signingInfo.getApkContentsSigners()
                        : p.signingInfo.getSigningCertificateHistory();
            }
        } else {
            liste = p.signatures;
        }
        Set<String> r = new HashSet<>();
        if (liste != null) {
            for (Signature s : liste) {
                try {
                    byte[] h = MessageDigest.getInstance("SHA-256").digest(s.toByteArray());
                    StringBuilder b = new StringBuilder();
                    for (byte x : h) {
                        b.append(String.format("%02x", x));
                    }
                    r.add(b.toString());
                } catch (java.security.NoSuchAlgorithmException unmoeglich) {
                    // SHA-256 gibt es auf jedem Android
                }
            }
        }
        return r;
    }

    /** Übergibt die geprüfte APK an Android. Das Ergebnis kommt als Intent an MainActivity. */
    static void installieren(Activity a, File apk) throws IOException {
        PackageInstaller pi = a.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        p.setAppPackageName(a.getPackageName());
        p.setSize(apk.length());
        int nr = pi.createSession(p);
        try (PackageInstaller.Session s = pi.openSession(nr)) {
            try (InputStream in = new FileInputStream(apk);
                 OutputStream out = s.openWrite("blockbridge.apk", 0, apk.length())) {
                byte[] puffer = new byte[64 * 1024];
                int n;
                while ((n = in.read(puffer)) > 0) {
                    out.write(puffer, 0, n);
                }
                s.fsync(out);
            }
            Intent rueck = new Intent(a, MainActivity.class)
                    .setAction(AKTION_ERGEBNIS)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent ergebnis = PendingIntent.getActivity(a, 17, rueck, flags);
            s.commit(ergebnis.getIntentSender());
        } catch (IOException | RuntimeException fehler) {
            try {
                pi.abandonSession(nr);
            } catch (RuntimeException egal) {
                // Sitzung schon weg
            }
            throw fehler instanceof IOException ? (IOException) fehler
                    : new IOException(T.s(R.string.u_abgelehnt, fehler.getMessage()));
        }
    }

    /** Übersetzt das Ergebnis der Installation in einen verständlichen Satz (null = kein Fehler). */
    static String fehlerText(int status, String meldung) {
        switch (status) {
            case PackageInstaller.STATUS_SUCCESS:
            case PackageInstaller.STATUS_PENDING_USER_ACTION:
                return null;
            case PackageInstaller.STATUS_FAILURE_ABORTED:
                return T.s(R.string.i_abgebrochen);
            case PackageInstaller.STATUS_FAILURE_BLOCKED:
                return T.s(R.string.i_blockiert);
            case PackageInstaller.STATUS_FAILURE_CONFLICT:
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
                return T.s(R.string.i_konflikt);
            case PackageInstaller.STATUS_FAILURE_STORAGE:
                return T.s(R.string.i_speicher);
            case PackageInstaller.STATUS_FAILURE_INVALID:
                return T.s(R.string.i_kaputt);
            default:
                return meldung != null ? T.s(R.string.i_gescheitert_grund, meldung) : T.s(R.string.i_gescheitert);
        }
    }
}
