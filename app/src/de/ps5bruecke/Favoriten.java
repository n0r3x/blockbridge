package de.ps5bruecke;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Die gespeicherten Server ("Favoriten") und ihr zuletzt gemeldeter Zustand. */
final class Favoriten {

    static final class Eintrag {
        String adresse;
        String name;
        boolean aktiv;

        Eintrag(String adresse, String name, boolean aktiv) {
            this.adresse = adresse;
            this.name = name == null ? "" : name.trim();
            this.aktiv = aktiv;
        }

        /** Für den Kern: "host:port" oder "host:port=Name". */
        String kernArgument() {
            return name.isEmpty() ? adresse : adresse + "=" + name;
        }
    }

    private static final String DATEI = "einstellungen";
    private static final String KEY_LISTE = "favoriten";
    private static final String KEY_ALT = "adresse"; // aus Version 1.0 bis 1.2

    private static final String DATEI_NAMEN = "servernamen";

    /** Letzter Zustand je Adresse, z. B. "3/10 Spieler · 1.26.70" oder "nicht erreichbar". */
    static final Map<String, String> ZUSTAND = new ConcurrentHashMap<>();
    /** Vom Server gemeldeter Name je Adresse (auch gespeichert, damit er gleich beim Öffnen dasteht). */
    static final Map<String, String> SERVERNAME = new ConcurrentHashMap<>();

    private Favoriten() {
    }

    static List<Eintrag> laden(Context c) {
        SharedPreferences p = c.getSharedPreferences(DATEI, Context.MODE_PRIVATE);
        List<Eintrag> liste = new ArrayList<>();
        String text = p.getString(KEY_LISTE, null);
        if (text == null) {
            // Übernahme der einen Adresse aus älteren Versionen.
            String alt = p.getString(KEY_ALT, "").trim();
            if (!alt.isEmpty()) {
                liste.add(new Eintrag(alt, "", true));
                speichern(c, liste);
            }
            return liste;
        }
        for (String zeile : text.split("\n")) {
            String[] t = zeile.split("\t", -1);
            if (t.length >= 3 && !t[1].trim().isEmpty()) {
                liste.add(new Eintrag(t[1].trim(), t[2], "1".equals(t[0])));
            }
        }
        return liste;
    }

    static void speichern(Context c, List<Eintrag> liste) {
        StringBuilder sb = new StringBuilder();
        for (Eintrag e : liste) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(e.aktiv ? '1' : '0').append('\t').append(ohneTrenner(e.adresse))
              .append('\t').append(ohneTrenner(e.name));
        }
        c.getSharedPreferences(DATEI, Context.MODE_PRIVATE).edit().putString(KEY_LISTE, sb.toString()).apply();
    }

    static List<Eintrag> aktive(Context c) {
        List<Eintrag> aktiv = new ArrayList<>();
        for (Eintrag e : laden(c)) {
            if (e.aktiv) {
                aktiv.add(e);
            }
        }
        return aktiv;
    }

    /** Name, den der Server zuletzt gemeldet hat, oder null. */
    static String servername(Context c, String adresse) {
        String n = SERVERNAME.get(adresse);
        if (n == null) {
            n = c.getSharedPreferences(DATEI_NAMEN, Context.MODE_PRIVATE).getString(adresse, null);
            if (n != null) {
                SERVERNAME.put(adresse, n);
            }
        }
        return n;
    }

    /**
     * Wertet eine Statuszeile des Kerns aus:
     * "#S <nr> ok <spieler> <max> <version> <name>" oder "#S <nr> aus <grund>".
     * nr zählt in der Reihenfolge, in der die Server dem Kern übergeben wurden.
     */
    static void statusZeile(Context c, String zeile, List<Eintrag> uebergeben) {
        String[] t = zeile.split(" ", 7);
        try {
            Eintrag e = uebergeben.get(Integer.parseInt(t[1]));
            if ("ok".equals(t[2]) && t.length >= 6) {
                ZUSTAND.put(e.adresse, T.s(R.string.zustand_spieler, t[3], t[4], t[5]));
                if (t.length == 7 && !t[6].trim().isEmpty()) {
                    String name = t[6].trim();
                    if (!name.equals(SERVERNAME.put(e.adresse, name))) {
                        c.getSharedPreferences(DATEI_NAMEN, Context.MODE_PRIVATE).edit()
                                .putString(e.adresse, name).apply();
                    }
                }
            } else {
                ZUSTAND.put(e.adresse, T.s(R.string.zustand_aus));
            }
        } catch (RuntimeException ungueltig) {
            // Zeile ignorieren
        }
    }

    private static String ohneTrenner(String s) {
        return s.replace('\t', ' ').replace('\n', ' ').trim();
    }
}
