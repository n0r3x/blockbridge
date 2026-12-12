package de.ps5bruecke;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Schnellschalter in den Schnelleinstellungen: ein Tipp startet oder stoppt die Brücke, ohne
 * die App zu öffnen. Erlaubt Android den Start aus dem Hintergrund nicht, öffnet sich die App
 * und startet die Brücke dort.
 */
public final class BrueckenKachel extends TileService {

    /** Aktion für MainActivity: Brücke starten (vom Schnellschalter). */
    static final String AKTION_START_VON_KACHEL = "de.ps5bruecke.START_VON_KACHEL";

    /** Nach jeder Zustandsänderung aufrufen, damit die Kachel den richtigen Zustand zeigt. */
    static void auffrischen(Context c) {
        try {
            TileService.requestListeningState(c, new ComponentName(c, BrueckenKachel.class));
        } catch (RuntimeException egal) {
            // Kachel nicht hinzugefügt oder System verweigert – dann eben nicht
        }
    }

    @Override
    public void onStartListening() {
        super.onStartListening();
        zeigen();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (BrueckenService.zustand != BrueckenService.GESTOPPT) {
            // Die App hat einen Vordergrunddienst, da ist ein normaler Start erlaubt.
            startService(new Intent(this, BrueckenService.class).setAction(BrueckenService.AKTION_STOPP));
            zeigen();
            return;
        }
        if (Favoriten.aktive(this).isEmpty() || !darfBenachrichtigen()) {
            appOeffnen(); // dort kann die App erklären bzw. nachfragen
            return;
        }
        try {
            startForegroundService(new Intent(this, BrueckenService.class)
                    .setAction(BrueckenService.AKTION_START)
                    .putExtra(BrueckenService.EXTRA_VORDERGRUND, true));
            zeigen();
        } catch (RuntimeException nichtErlaubt) {
            // z. B. ForegroundServiceStartNotAllowedException: über die App starten
            appOeffnen();
        }
    }

    private boolean darfBenachrichtigen() {
        return Build.VERSION.SDK_INT < 33
                || checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    @SuppressWarnings("deprecation")
    private void appOeffnen() {
        Intent oeffnen = new Intent(this, MainActivity.class)
                .setAction(AKTION_START_VON_KACHEL)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 5, oeffnen,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        } else {
            startActivityAndCollapse(oeffnen);
        }
    }

    private void zeigen() {
        Tile kachel = getQsTile();
        if (kachel == null) {
            return;
        }
        boolean an = BrueckenService.zustand != BrueckenService.GESTOPPT;
        kachel.setState(an ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        kachel.setLabel(getString(R.string.kachel_name));
        if (Build.VERSION.SDK_INT >= 29) {
            kachel.setSubtitle(getString(an ? R.string.kachel_an : R.string.kachel_aus));
        }
        kachel.updateTile();
    }
}
