package de.ps5bruecke;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Locale;

/**
 * DuckDNS-Name und -Token für HTTPS. Die Konsole wechselt seit Minecraft 1.26.70 nur per HTTPS zu
 * einem Server und verlangt dafür ein Zertifikat für einen echten Namen. Der Kern holt es
 * damit selbst bei Let's Encrypt. Der Token bleibt im privaten App-Speicher.
 */
final class Https {

    private static final String DATEI = "einstellungen";
    private static final String KEY_NAME = "duckdns_name";
    private static final String KEY_TOKEN = "duckdns_token";
    private static final String KEY_AUSFUEHRLICH = "ausfuehrlich";

    /** Letzter vom Kern gemeldeter Zustand, z. B. "Zertifikat gültig bis 12.03.2027 ✓". */
    static volatile String status = "";

    private Https() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(DATEI, Context.MODE_PRIVATE);
    }

    /** Teilname vor ".duckdns.org", z. B. "n0r3x-bb"; leer, wenn nicht eingerichtet. */
    static String name(Context c) {
        return prefs(c).getString(KEY_NAME, "");
    }

    static String token(Context c) {
        return prefs(c).getString(KEY_TOKEN, "");
    }

    static boolean eingerichtet(Context c) {
        return !name(c).isEmpty() && !token(c).isEmpty();
    }

    static void speichern(Context c, String name, String token) {
        prefs(c).edit().putString(KEY_NAME, name).putString(KEY_TOKEN, token).apply();
    }

    static boolean ausfuehrlich(Context c) {
        return prefs(c).getBoolean(KEY_AUSFUEHRLICH, false);
    }

    static void setzeAusfuehrlich(Context c, boolean an) {
        prefs(c).edit().putBoolean(KEY_AUSFUEHRLICH, an).apply();
    }

    /** Übersetzt eine Kernzeile "#H ok 12.03.2027" | "#H holt" | "#H fehler X" | "#H dns". */
    static void kernStatus(String zeile) {
        String[] t = zeile.split(" ", 3);
        String art = t.length > 1 ? t[1] : "";
        String rest = t.length > 2 ? t[2] : "";
        switch (art) {
            case "ok":
                status = "Zertifikat gültig bis " + rest + " ✓";
                break;
            case "holt":
                status = "Zertifikat wird geholt …";
                break;
            case "dns":
                status = "Router blockiert den Namen? Siehe Protokoll.";
                break;
            case "fehler":
                status = "Fehler (" + rest + ") – siehe Protokoll.";
                break;
            default:
                break;
        }
    }

    static void entfernen(Context c) {
        prefs(c).edit().remove(KEY_NAME).remove(KEY_TOKEN).apply();
        status = "";
    }

    /**
     * Macht aus "meinname", "meinname.duckdns.org" oder "https://meinname.duckdns.org/" den
     * Teilnamen "meinname".
     *
     * @throws IllegalArgumentException mit einer Meldung für den Nutzer
     */
    static String nameLesen(String eingabe) {
        String s = eingabe.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("https://")) {
            s = s.substring(8);
        } else if (s.startsWith("http://")) {
            s = s.substring(7);
        }
        int schraeg = s.indexOf('/');
        if (schraeg >= 0) {
            s = s.substring(0, schraeg);
        }
        if (s.endsWith(".")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.endsWith(".duckdns.org")) {
            s = s.substring(0, s.length() - ".duckdns.org".length());
        }
        if (s.isEmpty() || !s.matches("[a-z0-9-]+")) {
            throw new IllegalArgumentException("Bitte nur den Namen, z. B. meinname oder meinname.duckdns.org");
        }
        return s;
    }

    /** Der Token von duckdns.org sieht aus wie a1b2c3d4-e5f6-7890-abcd-ef1234567890. */
    static String tokenLesen(String eingabe) {
        String t = eingabe.trim().toLowerCase(Locale.ROOT);
        if (!t.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            throw new IllegalArgumentException("Den Token oben auf duckdns.org kopieren (36 Zeichen mit Bindestrichen)");
        }
        return t;
    }
}
