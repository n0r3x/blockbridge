package de.ps5bruecke;

import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** Sammelt die Meldungen der Brücke, damit die Oberfläche sie anzeigen kann. */
final class Protokoll {

    interface Beobachter {
        void protokollGeaendert();
    }

    private static final int MAX_ZEILEN = 400;
    private static final ArrayDeque<String> ZEILEN = new ArrayDeque<>();
    private static volatile Beobachter beobachter;

    private Protokoll() {
    }

    static void melde(String text) {
        String zeile = new SimpleDateFormat("HH:mm:ss", Locale.GERMANY).format(new Date()) + "  " + text;
        synchronized (ZEILEN) {
            ZEILEN.addLast(zeile);
            while (ZEILEN.size() > MAX_ZEILEN) {
                ZEILEN.removeFirst();
            }
        }
        Log.i("PS5Bruecke", text);
        anstossen();
    }

    /** Sagt der Oberfläche, dass sich etwas geändert hat (auch ohne neue Zeile). */
    static void anstossen() {
        Beobachter b = beobachter;
        if (b != null) {
            b.protokollGeaendert();
        }
    }

    static String text() {
        StringBuilder sb = new StringBuilder();
        synchronized (ZEILEN) {
            for (String z : ZEILEN) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(z);
            }
        }
        return sb.toString();
    }

    static void setzeBeobachter(Beobachter b) {
        beobachter = b;
    }

    /** Meldet einen Beobachter ab, aber nur, wenn inzwischen kein anderer eingetragen ist. */
    static void entferneBeobachter(Beobachter b) {
        if (beobachter == b) {
            beobachter = null;
        }
    }
}
