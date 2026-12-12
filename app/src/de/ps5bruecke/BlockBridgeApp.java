package de.ps5bruecke;

import android.app.Application;

/** Startet vor allem anderen und macht die Texte für alle Teile der App verfügbar. */
public final class BlockBridgeApp extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        T.app = this;
    }
}
