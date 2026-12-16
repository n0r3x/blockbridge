# BlockBridge

**Eigene Minecraft-Bedrock-Server auf PlayStation und Xbox – über die LAN-Liste.**

Auf Konsolen kann man in Minecraft keine eigenen Server-Adressen eintragen. BlockBridge läuft auf
einem Android-Handy im selben WLAN, zeigt deine Server auf der Konsole unter *Spielen → Welten*
als LAN-Welten an und schickt die Konsole beim Antippen zu deinem Server weiter. Danach wird
BlockBridge nicht mehr gebraucht: Konsole und Server sind direkt verbunden.

**Download:** [neueste Version](https://github.com/n0r3x/blockbridge/releases/latest) – die Datei
`BlockBridge-….apk` auf dem Handy öffnen und installieren. Spätere Updates holt die App selbst.

> **KEIN OFFIZIELLES MINECRAFT-PRODUKT. NICHT VON MOJANG ODER MICROSOFT GENEHMIGT ODER MIT IHNEN VERBUNDEN.**
> NOT AN OFFICIAL MINECRAFT PRODUCT. NOT APPROVED BY OR ASSOCIATED WITH MOJANG OR MICROSOFT.
> Für BlockBridge ist allein der Herausgeber verantwortlich. Minecraft ist eine Marke von Mojang Synergies AB.
> PlayStation und PS5 sind Marken von Sony Interactive Entertainment Inc., Xbox ist eine Marke der Microsoft Corporation.

## Voraussetzungen

- Android-Handy ab Android 8, im selben WLAN wie die Konsole
- ein eigener Bedrock-Server mit aktueller Version (z. B. gemietet), aus dem Internet erreichbar
- ein kostenloser Name bei [DuckDNS](https://www.duckdns.org) (Erklärung unten)
- getestet mit Minecraft 1.26.70 auf einer PS5 Pro. Xbox und PS4 suchen LAN-Welten auf dieselbe
  Weise und sollten genauso funktionieren (ungetestet – Rückmeldungen willkommen).
- **Nintendo Switch: nicht möglich.** Minecraft auf der Switch betritt keine LAN-Welten anderer Geräte.
- PC und Handys brauchen BlockBridge nicht: Dort lassen sich Server direkt unter *Server* hinzufügen.

## Einrichtung

1. APK von der Release-Seite installieren. (Die App spricht Deutsch oder Englisch – je nach Handysprache.)
2. In BlockBridge **„+ Server hinzufügen“**: Adresse und Port deines Servers eintragen.
3. **„🔒 HTTPS für die Konsole“**: Auf duckdns.org anmelden, einen Namen anlegen („add domain“),
   dann Namen und *token* in BlockBridge eintragen.
4. **Starten**. Beim ersten Mal holt BlockBridge ein Zertifikat (1–3 Minuten).
5. Auf der Konsole: *Minecraft → Spielen → Welten*. Deinen Server antippen, kurz die Ladewelt
   abwarten – die Konsole wechselt zum Server.

Praktisch im Alltag:

- **Schnellschalter:** Kachel „BlockBridge“ in den Schnelleinstellungen (oben herunterwischen) –
  ein Tipp startet oder stoppt die Brücke. Ab Android 13 fügt der Knopf in der App sie hinzu.
- **Automatisch beenden:** Ist die Konsole auf dem Server, stoppt BlockBridge von
  selbst – 3 Minuten, nachdem der Server sie angenommen hat, wenn die Konsole nicht zurückkommt
  (Haken in der App, standardmäßig an).
- **Ausweichweg über das Handy:** Klappt die direkte Spielverbindung zwischen Konsole und Server
  nicht (Fehler „Door“, InitialConnection-83), läuft der nächste Versuch über das Handy: Es reicht
  die Spieldaten unverändert durch (sie bleiben zwischen Konsole und Server verschlüsselt). Dann
  muss BlockBridge laufen, solange gespielt wird; danach beendet es sich selbst. Hat der Weg
  geklappt, nimmt BlockBridge ihn ab dann gleich (Haken „Spielverbindung über dieses Handy“).
- **Bildschirm aus:** Einmal „Im Hintergrund erlauben“ antippen, dann läuft die Brücke auch bei
  ausgeschaltetem Bildschirm (Akku-Sparmodus aus für BlockBridge).
- Name, Version und Spielerzahl deiner Server stehen schon beim Öffnen der App da.

### Warum DuckDNS?

Seit Minecraft 1.26.70 melden sich Konsolen nach einer Weiterleitung nur noch verschlüsselt
(HTTPS) beim Server an und akzeptieren dabei nur Zertifikate einer anerkannten Stelle für einen
echten Namen. BlockBridge lässt deinen DuckDNS-Namen auf die WLAN-Adresse des Handys zeigen,
holt sich dafür ein Zertifikat bei Let's Encrypt (automatische Erneuerung) und reicht die
Anmeldung der Konsole an deinen Server weiter.

### Sicherheit und Datenschutz

- Der DuckDNS-Token bleibt im privaten Speicher der App und erscheint nie im Protokoll.
  Wer ihn hat, kann deinen Namen umleiten – geht er verloren, auf duckdns.org neu erzeugen.
- Der Name zeigt auf eine Heimnetz-Adresse (z. B. 192.168.x.x), die aus dem Internet nicht
  erreichbar ist. Zertifikate von Let's Encrypt sind öffentlich gelistet: Wähle keinen echten
  Namen oder Wohnort als DuckDNS-Namen.
- Das Relais auf dem Handy (TCP 7560) ist nur im WLAN erreichbar, nur während BlockBridge läuft,
  und reicht ausschließlich Minecraft-Beitrittsanfragen an deinen Server weiter.
- Beim Ausweichweg nimmt das Handy Spieldaten nur von der Konsole an, die gerade gewechselt ist,
  und schickt sie nur an die Adresse, die dein Server in seiner Antwort genannt hat.
- Die Konsole meldet sich beim Server mit ihrem eigenen Konto an; BlockBridge sieht keine Passwörter.
- **Updates:** Beim Öffnen fragt BlockBridge höchstens alle 6 Stunden bei GitHub (`api.github.com`)
  nach einer neuen Version, außerdem sofort, wenn eine Konsole mit neuerer Minecraft-Version
  beitritt – abschaltbar unter *Info → Updates*. Dabei sieht GitHub die
  IP-Adresse des Handys; sonst wird nichts übertragen. Eine neue Version wird nur installiert, wenn
  sie mit demselben Schlüssel signiert ist wie die installierte, und Android fragt vorher nach.
  Beim ersten Update muss Android einmal *„Aus dieser Quelle zulassen“* erlauben.

## Updates

Neue Versionen erscheinen unter [Releases](https://github.com/n0r3x/blockbridge/releases).
BlockBridge meldet sie selbst (*Info → Updates → Jetzt suchen* sucht sofort). Deine Server,
der DuckDNS-Name und das Zertifikat bleiben beim Update erhalten.

### Nach einem Minecraft-Update

Kleine Minecraft-Updates übersteht BlockBridge meist ohne Änderung. Für größere sorgt der
**Minecraft-Wächter** (`.github/workflows/minecraft-waechter.yml`): Er schaut alle 4 Stunden, ob
die Bibliothek Gophertunnel eine neuere Minecraft-Version kennt. Wenn ja, passt er BlockBridge
an, baut und testet es mit einer Beispiel-Konsole und veröffentlicht die neue Version als
Release. Die Apps melden sie dann von selbst – sofort, sobald eine Konsole mit der neuen
Minecraft-Version beitritt. Klappt die automatische Anpassung nicht, öffnet der Wächter ein Issue.

### Neue Versionen veröffentlichen

Releases baut GitHub selbst (`.github/workflows/release.yml`): Bei jedem Push auf `main` prüft
der Ablauf, ob es für die Version in `app/build.sh` schon ein Release gibt. Wenn nicht, prüft und
testet er BlockBridge, baut die signierte APK und veröffentlicht sie mit dem passenden Abschnitt
aus `CHANGELOG.md`. Für eine neue Version also `VERSION_CODE`/`VERSION_NAME` in `app/build.sh`
und `const version` in `kern/main.go` erhöhen, den Abschnitt in `CHANGELOG.md` schreiben,
hochladen.

Für eigene Abspaltungen (Forks): Wächter und Release-Ablauf brauchen die Repository-Secrets
`BLOCKBRIDGE_SCHLUESSEL` (Signaturschlüssel `.jks` als Base64) und `BLOCKBRIDGE_PASSWORT`.
Ohne sie baut und testet der Wächter nur und meldet das Ergebnis als Issue.

## Fehlersuche

Den Schalter **„Ausführliches Protokoll“** einschalten, erneut versuchen, Protokoll kopieren.

| Meldung | Bedeutung |
|---|---|
| „Noch keine Suche der Konsole angekommen“ | Konsole nicht in *Spielen → Welten* oder nicht im selben WLAN |
| „DuckDNS lehnt ab“ | Name oder Token falsch |
| „Router blockiert den Namen?“ | DNS-Rebind-Schutz im Router: Ausnahme für deinen DuckDNS-Namen eintragen |
| „Relais: Server LEHNT AB …“ | Der Server weist die Anmeldung ab (Grund steht dabei) |
| Konsole: „Door“, InitialConnection-115 | HTTPS-Anmeldung gescheitert – HTTPS eingerichtet und Zertifikat da? |

## Aus dem Quelltext bauen

    export ANDROID_SDK_ROOT=…   # mit build-tools 36.1.0 und platforms/android-36
    export ANDROID_NDK_HOME=…   # aktuelles Android-NDK (getestet mit r30)
    # Go >= 1.26, Java (javac), python3 und zip im PATH
    app/build.sh

Ohne `SCHLUESSEL=/pfad/zum/schluessel.jks` signiert das Skript mit einem Testschlüssel.

- `app/` – Android-App (Java, ohne Gradle)
- `kern/` – Kern in Go (LAN-Suche, Ladewelt, Weiterleitung, Relais, Zertifikat); alle
  Bibliotheken liegen in `kern/vendor/`, der Bau braucht kein Internet.
- `kern/patches/` – kleine Anpassungen an [gophertunnel](https://github.com/Sandertv/gophertunnel)
  und [go-nethernet](https://github.com/df-mc/go-nethernet); `kern/third_party/hole.sh` holt
  und patcht beide, wenn `vendor/` neu erzeugt werden soll (z. B. nach einem Minecraft-Update).
- `kern/testkonsole`, `kern/werkzeuge/` – Testprogramme (Konsole nachspielen, Relais prüfen,
  DuckDNS nachbauen, Lizenzliste erzeugen).

## Kontakt

Herausgeber: n0r3x · E-Mail: eddy1985@duck.com · Fehler und Ideen gern auch als
[Issue](https://github.com/n0r3x/blockbridge/issues).

## Lizenz

BlockBridge steht unter der MIT-Lizenz (siehe `LICENSE`). Die verwendeten Bibliotheken
stehen unter ihren eigenen Lizenzen (MIT, BSD, ISC, Apache 2.0) – vollständig in
`DRITTANBIETER-LIZENZEN.txt` und in der App unter *Info → Lizenzen*.

Dank an die Projekte gophertunnel, go-nethernet und Pion, ohne die BlockBridge nicht möglich wäre.

---

## English summary

BlockBridge is an Android app that lists your own Minecraft Bedrock servers as LAN worlds on a
PlayStation or Xbox (tested on PS5; Nintendo Switch cannot join LAN worlds of other devices) and
transfers the console to the selected server. Since Minecraft 1.26.70, consoles only
accept HTTPS signaling with a publicly trusted certificate after a transfer, so BlockBridge uses
a free DuckDNS name pointing to the phone, obtains a Let's Encrypt certificate (DNS-01) and
relays the console's join request to your server. The app is available in English and German
(it follows the phone language) and has a quick settings tile to start and stop the bridge.

Setup in short: install the APK from the latest release, add your server (address:port), set up
“HTTPS for the console” with a free DuckDNS name and token, tap Start, then on the console open
Minecraft → Play → Worlds and tap your server.

The app checks GitHub releases for updates at
most every 6 hours and immediately when a console runs a newer Minecraft version (can be turned off) and only installs updates signed with the same key. Not an official Minecraft product; not
approved by or associated with Mojang or Microsoft.
