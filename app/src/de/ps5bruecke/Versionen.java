package de.ps5bruecke;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Reine Hilfsfunktionen für Updates (ohne Android-Abhängigkeiten außer org.json,
 * damit sie sich auch am PC testen lassen).
 */
final class Versionen {

    private Versionen() {
    }

    /** Eine veröffentlichte Version auf GitHub. */
    static final class Freigabe {
        String name = "";       // z. B. "1.7" (aus dem Tag "v1.7")
        String apkAdresse = ""; // Download-Adresse der APK
        long groesse;           // Größe der APK in Bytes (0 = unbekannt)
        String seite = "";      // Seite der Version auf GitHub
        String notizen = "";    // Beschreibung der Version (gekürzt)
    }

    /** Liest die Antwort von api.github.com/repos/…/releases/latest. */
    static Freigabe auswerten(String json) throws JSONException {
        JSONObject j = new JSONObject(json);
        Freigabe f = new Freigabe();
        f.name = j.getString("tag_name").trim().replaceFirst("^[vV]", "");
        f.seite = j.optString("html_url", "");
        f.notizen = kuerzen(j.optString("body", ""), 700);
        JSONArray dateien = j.optJSONArray("assets");
        if (dateien != null) {
            for (int i = 0; i < dateien.length(); i++) {
                JSONObject d = dateien.getJSONObject(i);
                String n = d.optString("name", "");
                String adresse = d.optString("browser_download_url", "");
                if (n.toLowerCase(java.util.Locale.ROOT).endsWith(".apk") && adresse.startsWith("https://")) {
                    f.apkAdresse = adresse;
                    f.groesse = d.optLong("size", 0);
                    break;
                }
            }
        }
        return f;
    }

    /**
     * Vergleicht Versionsnamen wie "1.7", "1.7.1", "v1.10" Zahl für Zahl.
     * Ergebnis &gt; 0, wenn a neuer ist als b. Anhänge wie "-beta" werden ignoriert.
     */
    static int vergleiche(String a, String b) {
        int[] x = zahlen(a);
        int[] y = zahlen(b);
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int u = i < x.length ? x[i] : 0;
            int v = i < y.length ? y[i] : 0;
            if (u != v) {
                return u < v ? -1 : 1;
            }
        }
        return 0;
    }

    private static int[] zahlen(String s) {
        String t = s == null ? "" : s.trim().replaceFirst("^[vV]", "");
        int ende = 0;
        while (ende < t.length() && (Character.isDigit(t.charAt(ende)) || t.charAt(ende) == '.')) {
            ende++;
        }
        String[] teile = t.substring(0, ende).split("\\.");
        int[] r = new int[teile.length];
        for (int i = 0; i < teile.length; i++) {
            try {
                r[i] = teile[i].isEmpty() ? 0 : Integer.parseInt(teile[i]);
            } catch (NumberFormatException zuGross) {
                r[i] = Integer.MAX_VALUE;
            }
        }
        return r;
    }

    /** Erlaubt nur "besitzer/repository" mit den bei GitHub zulässigen Zeichen. */
    static boolean quelleGueltig(String quelle) {
        return quelle != null && quelle.matches("[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})/[A-Za-z0-9._-]{1,100}");
    }

    static String kuerzen(String text, int max) {
        // Markdown-Zeichen aus GitHub („## Neu“, „**fett**“) für die Anzeige entfernen
        String t = text.replace("\r", "").replaceAll("(?m)^#+\\s*", "").replace("**", "").trim();
        return t.length() <= max ? t : t.substring(0, max).trim() + " …";
    }
}
