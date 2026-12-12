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

    /** Letzter Zustand je Adresse, z. B. "3/10 Spieler · 1.26.70" oder "nicht erreichbar". */
    static final Map<String, String> ZUSTAND = new ConcurrentHashMap<>();
    /** Vom Server gemeldeter Name je Adresse. */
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

    private static String ohneTrenner(String s) {
        return s.replace('\t', ' ').replace('\n', ' ').trim();
    }
}
