package de.ps5bruecke;

import android.content.Context;

/** Texte aus den Ressourcen (Deutsch oder Englisch je nach Handysprache), auch ohne Activity. */
final class T {

    /** Wird von BlockBridgeApp beim Start gesetzt (Anwendungs-Kontext, kein Speicherleck). */
    static Context app;

    private T() {
    }

    static String s(int id, Object... werte) {
        return werte.length == 0 ? app.getString(id) : app.getString(id, werte);
    }
}
