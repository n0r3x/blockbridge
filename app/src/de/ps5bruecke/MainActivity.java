package de.ps5bruecke;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.StatusBarManager;
import android.content.ComponentName;
import android.content.ClipData;
import android.content.ActivityNotFoundException;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.graphics.drawable.Icon;
import android.provider.Settings;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.List;

/** Die Bedienoberfläche: Serverliste, Start/Stopp und das Protokoll. */
public final class MainActivity extends Activity implements Protokoll.Beobachter {

    private static final String EINSTELLUNGEN = "einstellungen";
    private static final String KEY_GEFRAGT = "nach_benachrichtigung_gefragt";
    private static final int ANFRAGE_BENACHRICHTIGUNG = 1;

    private LinearLayout liste;
    private Button hinzufuegen;
    private Button https;
    private TextView httpsStatus;
    private android.widget.CheckBox ausfuehrlich;
    private Button knopf;
    private TextView statusText;
    private TextView protokollText;
    private ScrollView protokollRolle;
    private SharedPreferences einstellungen;
    private String angezeigtesProtokoll = null;
    private String angezeigteListe = null;
    /** Läuft gerade eine Suche nach Updates? */
    private volatile boolean sucheLaeuft = false;
    /** Update, das nach der Erlaubnis „Aus dieser Quelle zulassen“ starten soll. */
    private Versionen.Freigabe wartendesUpdate = null;
    private Button kachelKnopf;
    private Button hintergrundKnopf;
    private CheckBox spielwegHandy;
    private final Handler takt = new Handler(Looper.getMainLooper());
    /** Solange die App sichtbar ist und die Brücke steht: Serverstatus jede Minute auffrischen. */
    private final Runnable statusRunde = new Runnable() {
        @Override
        public void run() {
            ServerStatus.abfragen(MainActivity.this);
            takt.postDelayed(this, 60_000);
        }
    };
    private static final String KEY_KACHEL_DA = "kachel_da";

    @Override
    protected void onCreate(Bundle zustand) {
        super.onCreate(zustand);
        setContentView(R.layout.activity_main);
        einstellungen = getSharedPreferences(EINSTELLUNGEN, MODE_PRIVATE);

        liste = findViewById(R.id.liste);
        hinzufuegen = findViewById(R.id.hinzufuegen);
        https = findViewById(R.id.https);
        httpsStatus = findViewById(R.id.https_status);
        ausfuehrlich = findViewById(R.id.ausfuehrlich);
        ausfuehrlich.setChecked(Https.ausfuehrlich(this));
        ausfuehrlich.setOnCheckedChangeListener((k, an) -> Https.setzeAusfuehrlich(this, an));
        CheckBox autoBeenden = findViewById(R.id.auto_beenden);
        autoBeenden.setChecked(BrueckenService.autoBeenden(this));
        autoBeenden.setOnCheckedChangeListener((k, an) -> BrueckenService.setzeAutoBeenden(this, an));
        spielwegHandy = findViewById(R.id.spielweg_handy);
        spielwegHandy.setChecked(BrueckenService.spielwegHandy(this));
        spielwegHandy.setOnCheckedChangeListener((k, an) -> BrueckenService.setzeSpielwegHandy(this, an));
        kachelKnopf = findViewById(R.id.kachel);
        kachelKnopf.setOnClickListener(v -> kachelAnbieten());
        hintergrundKnopf = findViewById(R.id.hintergrund);
        hintergrundKnopf.setOnClickListener(v -> hintergrundErlauben());
        kachelKnopf.setVisibility(Build.VERSION.SDK_INT >= 33 && !einstellungen.getBoolean(KEY_KACHEL_DA, false)
                ? View.VISIBLE : View.GONE);
        knopf = findViewById(R.id.knopf);
        statusText = findViewById(R.id.status);
        protokollText = findViewById(R.id.protokoll);
        protokollRolle = findViewById(R.id.rolle);
        Button kopieren = findViewById(R.id.kopieren);

        findViewById(R.id.info).setOnClickListener(v -> zeigeInfo());
        randAbstaende();
        hinzufuegen.setOnClickListener(v -> bearbeiten(-1));
        https.setOnClickListener(v -> httpsEinrichten());
        knopf.setOnClickListener(v -> umschalten());
        kopieren.setOnClickListener(v -> protokollKopieren());
        installationsErgebnis(getIntent());
        updateHinweisGeoeffnet(getIntent());
        startVonKachel(getIntent());
    }

    /** Schnellschalter konnte die Brücke nicht selbst starten und hat die App geöffnet. */
    private void startVonKachel(Intent absicht) {
        if (absicht != null && BrueckenKachel.AKTION_START_VON_KACHEL.equals(absicht.getAction())) {
            absicht.setAction(null);
            if (!laeuft()) {
                umschalten();
            }
        }
    }

    /** Erklärt kurz und öffnet dann die Android-Frage „Akku-Optimierung ignorieren?“. */
    private void hintergrundErlauben() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.hintergrund_titel)
                .setMessage(R.string.hintergrund_text)
                .setPositiveButton(R.string.weiter, (d, w) -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:" + getPackageName())));
                    } catch (ActivityNotFoundException | SecurityException fehlt) {
                        appEinstellungenOeffnen();
                    }
                })
                .setNeutralButton(R.string.app_einstellungen, (d, w) -> appEinstellungenOeffnen())
                .setNegativeButton(R.string.abbrechen, null)
                .show();
    }

    private void appEinstellungenOeffnen() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        } catch (ActivityNotFoundException egal) {
            // gibt es auf jedem normalen Android
        }
    }

    /** Ab Android 13: Android fragt, ob der Schnellschalter in die Schnelleinstellungen soll. */
    private void kachelAnbieten() {
        if (Build.VERSION.SDK_INT < 33) {
            return;
        }
        StatusBarManager leiste = getSystemService(StatusBarManager.class);
        leiste.requestAddTileService(new ComponentName(this, BrueckenKachel.class),
                getString(R.string.kachel_name), Icon.createWithResource(this, R.drawable.ic_stat_bruecke),
                getMainExecutor(), ergebnis -> {
                    if (ergebnis == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED
                            || ergebnis == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) {
                        einstellungen.edit().putBoolean(KEY_KACHEL_DA, true).apply();
                        kachelKnopf.setVisibility(View.GONE);
                    }
                });
    }

    @Override
    protected void onNewIntent(Intent absicht) {
        super.onNewIntent(absicht);
        setIntent(absicht);
        installationsErgebnis(absicht);
        updateHinweisGeoeffnet(absicht);
        startVonKachel(absicht);
    }

    /** Benachrichtigung „BlockBridge x ist da“ angetippt: Update gleich anbieten. */
    private void updateHinweisGeoeffnet(Intent absicht) {
        if (absicht != null && Aktualisierung.AKTION_ZEIGEN.equals(absicht.getAction())) {
            absicht.setAction(null);
            nachUpdatesSuchen(false);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        hintergrundKnopf.setVisibility(BrueckenService.imHintergrundErlaubt(this) ? View.GONE : View.VISIBLE);
        // Zurück aus den Einstellungen „Aus dieser Quelle zulassen“?
        if (wartendesUpdate != null && darfInstallieren()) {
            Versionen.Freigabe f = wartendesUpdate;
            wartendesUpdate = null;
            ladenUndInstallieren(f);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        Protokoll.setzeBeobachter(this);
        angezeigteListe = null;
        aktualisiere();
        takt.post(statusRunde);
        if (Aktualisierung.faellig(this)) {
            nachUpdatesSuchen(true);
        }
    }

    @Override
    protected void onStop() {
        takt.removeCallbacks(statusRunde);
        Protokoll.entferneBeobachter(this);
        super.onStop();
    }

    @Override
    public void protokollGeaendert() {
        runOnUiThread(this::aktualisiere);
    }

    private boolean laeuft() {
        return BrueckenService.zustand != BrueckenService.GESTOPPT;
    }

    private void aktualisiere() {
        int z = BrueckenService.zustand;
        knopf.setText(z == BrueckenService.GESTOPPT ? R.string.starten : R.string.stoppen);
        hinzufuegen.setEnabled(z == BrueckenService.GESTOPPT);
        https.setText(Https.eingerichtet(this) ? getString(R.string.https_an, Https.name(this)) : getString(R.string.https_aus));
        String hs = Https.eingerichtet(this) ? Https.status : "";
        httpsStatus.setText(hs);
        httpsStatus.setVisibility(hs.isEmpty() ? View.GONE : View.VISIBLE);
        ausfuehrlich.setEnabled(z == BrueckenService.GESTOPPT);
        // Der Kern kann den Haken setzen (Weg über dieses Handy hat geklappt), daher hier abgleichen.
        boolean handy = BrueckenService.spielwegHandy(this);
        if (spielwegHandy.isChecked() != handy) {
            spielwegHandy.setChecked(handy);
        }
        // Läuft das Spiel über dieses Handy und ist die App offen: Bildschirm anlassen, dann
        // antwortet das WLAN des Handys am schnellsten (Android drosselt es bei Bildschirm aus).
        if (BrueckenService.spieleUeberHandy > 0) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }

        if (z == BrueckenService.LAEUFT) {
            SpannableString s = new SpannableString("●  " + getString(R.string.status_laeuft, BrueckenService.laufendeAdresse));
            s.setSpan(new ForegroundColorSpan(getColor(R.color.gruen)), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            statusText.setText(s);
        } else if (z == BrueckenService.STARTET) {
            statusText.setText(R.string.status_startet);
        } else {
            statusText.setText(R.string.status_gestoppt);
        }

        listeAufbauen();

        String text = Protokoll.text();
        if (!text.equals(angezeigtesProtokoll)) {
            angezeigtesProtokoll = text;
            protokollText.setText(text.isEmpty() ? getString(R.string.protokoll_leer) : text);
            protokollRolle.post(() -> protokollRolle.scrollTo(0, protokollText.getBottom()));
        }
    }

    // ------------------------------------------------------------ Serverliste

    private void listeAufbauen() {
        List<Favoriten.Eintrag> eintraege = Favoriten.laden(this);
        boolean gesperrt = laeuft();
        StringBuilder fingerabdruck = new StringBuilder(gesperrt ? "L" : "S");
        for (Favoriten.Eintrag e : eintraege) {
            fingerabdruck.append('|').append(e.aktiv).append(e.adresse).append(e.name)
                    .append(Favoriten.ZUSTAND.get(e.adresse)).append(Favoriten.SERVERNAME.get(e.adresse));
        }
        if (fingerabdruck.toString().equals(angezeigteListe)) {
            return;
        }
        angezeigteListe = fingerabdruck.toString();
        liste.removeAllViews();
        if (eintraege.isEmpty()) {
            TextView leer = new TextView(this);
            leer.setText(R.string.keine_server);
            leer.setTextColor(farbe(android.R.attr.textColorSecondary));
            leer.setPadding(0, dp(8), 0, dp(8));
            liste.addView(leer);
            return;
        }
        for (int i = 0; i < eintraege.size(); i++) {
            liste.addView(zeile(eintraege, i, gesperrt));
        }
    }

    private View zeile(List<Favoriten.Eintrag> eintraege, int i, boolean gesperrt) {
        Favoriten.Eintrag e = eintraege.get(i);
        LinearLayout reihe = new LinearLayout(this);
        reihe.setOrientation(LinearLayout.HORIZONTAL);
        reihe.setGravity(Gravity.CENTER_VERTICAL);
        reihe.setMinimumHeight(dp(56));

        CheckBox haken = new CheckBox(this);
        haken.setChecked(e.aktiv);
        haken.setEnabled(!gesperrt);
        haken.setContentDescription(getString(R.string.anhaken));
        haken.setOnCheckedChangeListener((v, an) -> {
            List<Favoriten.Eintrag> l = Favoriten.laden(this);
            if (i < l.size()) {
                l.get(i).aktiv = an;
                Favoriten.speichern(this, l);
            }
        });
        reihe.addView(haken, new LinearLayout.LayoutParams(dp(48), dp(48)));

        LinearLayout texte = new LinearLayout(this);
        texte.setOrientation(LinearLayout.VERTICAL);
        texte.setPadding(dp(4), dp(6), dp(4), dp(6));
        TextView titel = new TextView(this);
        String servername = Favoriten.servername(this, e.adresse);
        titel.setText(!e.name.isEmpty() ? e.name : (servername != null ? servername : e.adresse));
        titel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        titel.setTextColor(farbe(android.R.attr.textColorPrimary));
        titel.setSingleLine(true);
        titel.setEllipsize(TextUtils.TruncateAt.END);
        TextView unter = new TextView(this);
        String zustand = Favoriten.ZUSTAND.get(e.adresse);
        unter.setText(zustand == null ? e.adresse : e.adresse + " · " + zustand);
        unter.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        unter.setTextColor(farbe(android.R.attr.textColorSecondary));
        unter.setSingleLine(true);
        unter.setEllipsize(TextUtils.TruncateAt.END);
        texte.addView(titel);
        texte.addView(unter);
        texte.setOnClickListener(v -> {
            if (laeuft()) {
                Toast.makeText(this, R.string.erst_stoppen, Toast.LENGTH_SHORT).show();
            } else {
                bearbeiten(i);
            }
        });
        reihe.addView(texte, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        TextView loeschen = new TextView(this);
        loeschen.setText("✕");
        loeschen.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        loeschen.setGravity(Gravity.CENTER);
        loeschen.setTextColor(farbe(android.R.attr.textColorSecondary));
        loeschen.setContentDescription(getString(R.string.entfernen));
        loeschen.setEnabled(!gesperrt);
        loeschen.setAlpha(gesperrt ? 0.3f : 1f);
        loeschen.setOnClickListener(v -> entfernen(i));
        reihe.addView(loeschen, new LinearLayout.LayoutParams(dp(48), dp(48)));
        return reihe;
    }

    /**
     * Ab Android 15 zeichnet die App bis unter Status- und Navigationsleiste (bei Ziel-API 36
     * nicht abschaltbar). Damit nichts verdeckt wird, bekommt der Inhalt die Leistenhöhen
     * (und ggf. die Tastatur) als zusätzlichen Innenabstand.
     */
    private void randAbstaende() {
        if (Build.VERSION.SDK_INT < 35) {
            return;
        }
        View wurzel = findViewById(R.id.wurzel);
        final int l = wurzel.getPaddingLeft(), o = wurzel.getPaddingTop();
        final int r = wurzel.getPaddingRight(), u = wurzel.getPaddingBottom();
        wurzel.setOnApplyWindowInsetsListener((v, rand) -> {
            android.graphics.Insets i = rand.getInsets(android.view.WindowInsets.Type.systemBars()
                    | android.view.WindowInsets.Type.displayCutout() | android.view.WindowInsets.Type.ime());
            v.setPadding(l + i.left, o + i.top, r + i.right, u + i.bottom);
            return rand;
        });
        wurzel.requestApplyInsets();
    }

    /** Info: Zweck, Herausgeber, Hinweis „kein offizielles Produkt“, Marken, Lizenzen. */
    private void zeigeInfo() {
        String version;
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            version = "";
        }
        String kontakt = getString(R.string.kontakt).trim();
        String text = getString(R.string.info_text, getString(R.string.herausgeber),
                kontakt.isEmpty() ? "" : getString(R.string.kontakt_zeile, kontakt));
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.info_titel, version))
                .setMessage(text)
                .setPositiveButton(R.string.schliessen, null)
                .setNeutralButton(R.string.lizenzen, (d, w) -> zeigeLizenzen());
        if (Aktualisierung.moeglich(this)) {
            b.setNegativeButton(R.string.updates, (d, w) -> zeigeUpdates());
        }
        b.show();
    }

    // ------------------------------------------------------------ Updates über GitHub

    private void zeigeUpdates() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(24), dp(12), dp(24), 0);
        TextView text = new TextView(this);
        text.setText(getString(R.string.update_info, Aktualisierung.installierteVersion(this),
                Aktualisierung.quelle(this)));
        text.setTextColor(farbe(android.R.attr.textColorPrimary));
        CheckBox auto = new CheckBox(this);
        auto.setText(R.string.update_auto);
        auto.setChecked(Aktualisierung.automatisch(this));
        auto.setOnCheckedChangeListener((k, an) -> Aktualisierung.setzeAutomatisch(this, an));
        auto.setPadding(auto.getPaddingLeft(), dp(8), 0, dp(8));
        form.addView(text);
        form.addView(auto);
        new AlertDialog.Builder(this)
                .setTitle(R.string.updates)
                .setView(form)
                .setPositiveButton(R.string.update_jetzt, (d, w) -> nachUpdatesSuchen(false))
                .setNegativeButton(R.string.schliessen, null)
                .show();
    }

    private boolean sichtbar() {
        return !isFinishing() && !isDestroyed();
    }

    /** Fragt GitHub nach einer neueren Version. still = beim Öffnen, ohne Meldung wenn nichts Neues. */
    private void nachUpdatesSuchen(boolean still) {
        if (sucheLaeuft || !Aktualisierung.moeglich(this)) {
            return;
        }
        sucheLaeuft = true;
        if (!still) {
            Toast.makeText(this, R.string.update_suche, Toast.LENGTH_SHORT).show();
        }
        final Context app = getApplicationContext();
        new Thread(() -> {
            try {
                Versionen.Freigabe f = Aktualisierung.neuere(app);
                runOnUiThread(() -> {
                    if (!sichtbar()) {
                        return;
                    }
                    if (f != null) {
                        updateAnbieten(f);
                    } else if (!still) {
                        new AlertDialog.Builder(this)
                                .setTitle(R.string.updates)
                                .setMessage(getString(R.string.update_aktuell, Aktualisierung.installierteVersion(this)))
                                .setPositiveButton(R.string.schliessen, null)
                                .show();
                    }
                });
            } catch (IOException fehler) {
                if (!still) {
                    runOnUiThread(() -> updateFehler(fehler.getMessage()));
                }
            } finally {
                sucheLaeuft = false;
            }
        }, "update-suche").start();
    }

    private void updateAnbieten(Versionen.Freigabe f) {
        String notizen = f.notizen.isEmpty() ? "" : "\n\n" + f.notizen;
        String text = getString(R.string.update_neu_text, Aktualisierung.installierteVersion(this), notizen);
        if (laeuft()) {
            text += "\n\n" + getString(R.string.update_laeuft_hinweis);
        }
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.update_neu_titel, f.name))
                .setMessage(text)
                .setPositiveButton(R.string.update_installieren, (d, w) -> updateStarten(f))
                .setNegativeButton(R.string.update_spaeter, null);
        if (f.seite.startsWith("https://github.com/")) {
            b.setNeutralButton(R.string.update_seite, (d, w) -> {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(f.seite)));
                } catch (ActivityNotFoundException keinBrowser) {
                    Toast.makeText(this, f.seite, Toast.LENGTH_LONG).show();
                }
            });
        }
        b.show();
    }

    private boolean darfInstallieren() {
        return getPackageManager().canRequestPackageInstalls();
    }

    private void updateStarten(Versionen.Freigabe f) {
        if (darfInstallieren()) {
            ladenUndInstallieren(f);
            return;
        }
        // Einmalig: Android muss BlockBridge das Installieren von Apps erlauben.
        new AlertDialog.Builder(this)
                .setTitle(R.string.update_erlauben_titel)
                .setMessage(R.string.update_erlauben_text)
                .setPositiveButton(R.string.weiter, (d, w) -> {
                    wartendesUpdate = f;
                    try {
                        startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + getPackageName())));
                    } catch (ActivityNotFoundException fehlt) {
                        wartendesUpdate = null;
                        updateFehler(getString(R.string.u_einstellung_fehlt));
                    }
                })
                .setNegativeButton(R.string.abbrechen, null)
                .show();
    }

    private void ladenUndInstallieren(Versionen.Freigabe f) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(24), dp(16), dp(24), dp(8));
        TextView text = new TextView(this);
        text.setText(getString(R.string.update_laedt, f.name));
        text.setTextColor(farbe(android.R.attr.textColorPrimary));
        ProgressBar balken = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        balken.setMax(100);
        balken.setIndeterminate(true);
        form.addView(text);
        form.addView(balken, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32)));
        final boolean[] abbrechen = {false};
        AlertDialog fenster = new AlertDialog.Builder(this)
                .setTitle(R.string.updates)
                .setView(form)
                .setCancelable(false)
                .setNegativeButton(R.string.abbrechen, (d, w) -> abbrechen[0] = true)
                .show();
        final Context app = getApplicationContext();
        new Thread(() -> {
            try {
                File apk = Aktualisierung.laden(app, f, new Aktualisierung.Fortschritt() {
                    @Override
                    public void stand(int prozent) {
                        runOnUiThread(() -> {
                            balken.setIndeterminate(prozent < 0);
                            if (prozent >= 0) {
                                balken.setProgress(prozent);
                            }
                        });
                    }

                    @Override
                    public boolean abgebrochen() {
                        return abbrechen[0];
                    }
                });
                Aktualisierung.pruefen(app, apk);
                if (abbrechen[0]) {
                    return;
                }
                // Brücke sauber beenden, bevor Android die App austauscht.
                if (laeuft()) {
                    stopService(new Intent(app, BrueckenService.class));
                }
                Aktualisierung.installieren(this, apk);
                runOnUiThread(() -> {
                    if (sichtbar()) {
                        fenster.dismiss();
                    }
                });
            } catch (IOException fehler) {
                runOnUiThread(() -> {
                    if (sichtbar()) {
                        fenster.dismiss();
                        if (!abbrechen[0]) {
                            updateFehler(fehler.getMessage());
                        }
                    }
                });
            }
        }, "update-laden").start();
    }

    /** Antwort von Android auf die Installation (über den PendingIntent aus Aktualisierung). */
    @SuppressWarnings("deprecation")
    private void installationsErgebnis(Intent absicht) {
        if (absicht == null || !Aktualisierung.AKTION_ERGEBNIS.equals(absicht.getAction())) {
            return;
        }
        absicht.setAction(null);   // nicht noch einmal auswerten (z. B. nach Drehen)
        int status = absicht.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent bestaetigen = Build.VERSION.SDK_INT >= 33
                    ? absicht.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class)
                    : (Intent) absicht.getParcelableExtra(Intent.EXTRA_INTENT);
            if (bestaetigen != null) {
                try {
                    startActivity(bestaetigen);
                } catch (ActivityNotFoundException | SecurityException fehler) {
                    updateFehler(getString(R.string.u_rueckfrage_fehlt));
                }
            }
            return;
        }
        String text = Aktualisierung.fehlerText(status, absicht.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
        if (text != null) {
            updateFehler(text);
        }
    }

    private void updateFehler(String text) {
        if (!sichtbar()) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.update_fehler_titel)
                .setMessage(text)
                .setPositiveButton(R.string.schliessen, null)
                .show();
    }

    private void zeigeLizenzen() {
        StringBuilder sb = new StringBuilder();
        try (java.io.InputStream in = getAssets().open("lizenzen.txt");
             java.io.BufferedReader br = new java.io.BufferedReader(
                     new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8))) {
            String z;
            while ((z = br.readLine()) != null) {
                sb.append(z).append('\n');
            }
        } catch (java.io.IOException e) {
            sb.append(getString(R.string.lizenzen_fehlen));
        }
        TextView t = new TextView(this);
        t.setText(sb);
        t.setTextSize(11);
        t.setTypeface(android.graphics.Typeface.MONOSPACE);
        t.setTextIsSelectable(true);
        t.setPadding(dp(16), dp(8), dp(16), dp(8));
        ScrollView rolle = new ScrollView(this);
        rolle.addView(t);
        new AlertDialog.Builder(this)
                .setTitle(R.string.lizenzen)
                .setView(rolle)
                .setPositiveButton(R.string.schliessen, null)
                .show();
    }

    /** Dialog für DuckDNS-Name und Token (HTTPS für die Konsole). */
    private void httpsEinrichten() {
        if (laeuft()) {
            Toast.makeText(this, R.string.erst_stoppen, Toast.LENGTH_SHORT).show();
            return;
        }
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(8), dp(20), 0);
        TextView erklaerung = new TextView(this);
        erklaerung.setText(R.string.https_erklaerung);
        erklaerung.setAutoLinkMask(android.text.util.Linkify.WEB_URLS);
        erklaerung.setLinksClickable(true);
        erklaerung.setPadding(0, 0, 0, dp(8));
        EditText name = new EditText(this);
        name.setHint(R.string.https_name_hinweis);
        name.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        name.setSingleLine(true);
        name.setText(Https.name(this));
        EditText token = new EditText(this);
        token.setHint(R.string.https_token_hinweis);
        token.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        token.setSingleLine(true);
        token.setText(Https.token(this));
        TextView ueberName = new TextView(this);
        ueberName.setText(R.string.https_name);
        TextView ueberToken = new TextView(this);
        ueberToken.setText(R.string.https_token);
        ueberToken.setPadding(0, dp(8), 0, 0);
        form.addView(erklaerung);
        form.addView(ueberName);
        form.addView(name);
        form.addView(ueberToken);
        form.addView(token);
        ScrollView rolle = new ScrollView(this);
        rolle.addView(form);

        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(R.string.https_titel)
                .setView(rolle)
                .setPositiveButton(R.string.speichern, null)
                .setNegativeButton(R.string.abbrechen, null);
        if (Https.eingerichtet(this)) {
            b.setNeutralButton(R.string.https_entfernen, (x, y) -> {
                Https.entfernen(this);
                aktualisiere();
            });
        }
        AlertDialog d = b.create();
        d.setOnShowListener(x -> {
            erklaerung.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                String n;
                String t;
                try {
                    n = Https.nameLesen(name.getText().toString());
                } catch (IllegalArgumentException fehler) {
                    name.setError(fehler.getMessage());
                    return;
                }
                try {
                    t = Https.tokenLesen(token.getText().toString());
                } catch (IllegalArgumentException fehler) {
                    token.setError(fehler.getMessage());
                    return;
                }
                Https.speichern(this, n, t);
                d.dismiss();
                Toast.makeText(this, R.string.https_gespeichert, Toast.LENGTH_LONG).show();
                aktualisiere();
            });
        });
        d.show();
    }

    /** Dialog zum Hinzufügen (nr = -1) oder Ändern eines Servers. */
    private void bearbeiten(int nr) {
        List<Favoriten.Eintrag> l = Favoriten.laden(this);
        Favoriten.Eintrag alt = nr >= 0 && nr < l.size() ? l.get(nr) : null;

        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(8), dp(20), 0);
        EditText adresse = new EditText(this);
        adresse.setHint(R.string.adresse_hinweis);
        adresse.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        adresse.setSingleLine(true);
        EditText name = new EditText(this);
        name.setHint(R.string.name_hinweis);
        name.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        name.setSingleLine(true);
        if (alt != null) {
            adresse.setText(alt.adresse);
            name.setText(alt.name);
        }
        TextView ueberAdresse = new TextView(this);
        ueberAdresse.setText(R.string.server_adresse);
        TextView ueberName = new TextView(this);
        ueberName.setText(R.string.anzeigename);
        ueberName.setPadding(0, dp(8), 0, 0);
        form.addView(ueberAdresse);
        form.addView(adresse);
        form.addView(ueberName);
        form.addView(name);

        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle(alt == null ? R.string.titel_neu : R.string.titel_aendern)
                .setView(form)
                .setPositiveButton(R.string.speichern, null)
                .setNegativeButton(R.string.abbrechen, null)
                .create();
        d.setOnShowListener(x -> d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String text = adresse.getText().toString().trim();
            try {
                Bruecke.adresseLesen(text);
            } catch (IllegalArgumentException fehler) {
                adresse.setError(fehler.getMessage());
                return;
            }
            List<Favoriten.Eintrag> neu = Favoriten.laden(this);
            if (alt != null && nr < neu.size()) {
                neu.get(nr).adresse = text;
                neu.get(nr).name = name.getText().toString().trim();
            } else {
                neu.add(new Favoriten.Eintrag(text, name.getText().toString(), true));
            }
            Favoriten.speichern(this, neu);
            d.dismiss();
            angezeigteListe = null;
            aktualisiere();
            ServerStatus.abfragen(this);
        }));
        d.show();
    }

    private void entfernen(int nr) {
        List<Favoriten.Eintrag> l = Favoriten.laden(this);
        if (nr >= l.size()) {
            return;
        }
        Favoriten.Eintrag e = l.get(nr);
        new AlertDialog.Builder(this)
                .setMessage(getString(R.string.entfernen_frage, e.name.isEmpty() ? e.adresse : e.name))
                .setPositiveButton(R.string.entfernen, (d, w) -> {
                    List<Favoriten.Eintrag> neu = Favoriten.laden(this);
                    if (nr < neu.size()) {
                        neu.remove(nr);
                        Favoriten.speichern(this, neu);
                    }
                    angezeigteListe = null;
                    aktualisiere();
                })
                .setNegativeButton(R.string.abbrechen, null)
                .show();
    }

    // ------------------------------------------------------------ Start und Stopp

    private void umschalten() {
        if (laeuft()) {
            stopService(new Intent(this, BrueckenService.class));
            return;
        }
        if (Favoriten.aktive(this).isEmpty()) {
            Toast.makeText(this, Favoriten.laden(this).isEmpty() ? R.string.keine_server : R.string.keiner_angehakt,
                    Toast.LENGTH_LONG).show();
            return;
        }
        // Ab Android 13 fragt Android, ob die App Benachrichtigungen zeigen darf.
        // BlockBridge läuft auch ohne, deshalb wird nur einmal gefragt.
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !einstellungen.getBoolean(KEY_GEFRAGT, false)) {
            einstellungen.edit().putBoolean(KEY_GEFRAGT, true).apply();
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, ANFRAGE_BENACHRICHTIGUNG);
            return;
        }
        starteDienst();
    }

    @Override
    public void onRequestPermissionsResult(int anfrage, String[] rechte, int[] ergebnisse) {
        super.onRequestPermissionsResult(anfrage, rechte, ergebnisse);
        if (anfrage == ANFRAGE_BENACHRICHTIGUNG && !laeuft()) {
            starteDienst();
        }
    }

    private void starteDienst() {
        try {
            startService(new Intent(this, BrueckenService.class).setAction(BrueckenService.AKTION_START));
        } catch (RuntimeException fehler) {
            Protokoll.melde(getString(R.string.m_start_fehler, fehler.getClass().getSimpleName()));
        }
    }

    private void protokollKopieren() {
        ClipboardManager ablage = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        ablage.setPrimaryClip(ClipData.newPlainText(getString(R.string.protokoll), Protokoll.text()));
        if (Build.VERSION.SDK_INT < 33) {
            Toast.makeText(this, R.string.kopiert, Toast.LENGTH_SHORT).show();
        }
    }

    // ------------------------------------------------------------ Hilfen

    private int dp(int wert) {
        return Math.round(wert * getResources().getDisplayMetrics().density);
    }

    private int farbe(int attribut) {
        TypedValue t = new TypedValue();
        getTheme().resolveAttribute(attribut, t, true);
        return t.resourceId != 0 ? getColor(t.resourceId) : t.data;
    }
}
