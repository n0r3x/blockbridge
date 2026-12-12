# Änderungen

## 1.7
- Neues Symbol: Das Portal schwebt frei, rundherum abwechselnd Voxel-Köpfe (Figur und Ork).
- Updates über GitHub: BlockBridge sucht alle paar Stunden nach einer neuen Version und sofort,
  wenn eine Konsole mit neuerer Minecraft-Version beitritt (abschaltbar unter *Info → Updates*),
  lädt sie, prüft den Signaturschlüssel und installiert sie nach Rückfrage.
- Minecraft-Wächter: Prüft auf GitHub alle 4 Stunden, ob es eine neue Minecraft-Version gibt,
  passt BlockBridge dann selbst an, testet und veröffentlicht das Update.
- Texte für alle Konsolen („Konsole“ statt „PS5“); Xbox und PS4 sollten ebenfalls funktionieren
  (ungetestet).
- Kontakt auf der Info-Seite.

## 1.6
- Android 16 als Ziel (API 36), Ränder für die randlose Darstellung ab Android 15.
- Neues Symbol ohne fremde Markenzeichen.
- Info-Seite mit Hinweis „kein offizielles Produkt“, Marken und allen Lizenztexten.
- Quelltext offline baubar (`kern/vendor/`), portable Bauskripte.

## 1.5
- Kurzes Protokoll; Einzelheiten nur mit „Ausführliches Protokoll“. HTTPS-Status in der App.

## 1.4 / 1.4.1
- HTTPS für die PS5: eigener DuckDNS-Name, Zertifikat von Let's Encrypt (automatisch).
- WLAN-Adresse kommt von der App (VPN/Werbeblocker störten die Erkennung).

## 1.3.x
- Weiterleitung (Transfer) statt Durchreichen; Relais auf dem Handy für die Anmeldung beim Server.
- Erkenntnis: Die PS5 wechselt seit Minecraft 1.26.70 nur per HTTPS mit gültigem Zertifikat.
- Antwort an die PS5 ohne Serverkennung (passte sonst nicht in ein Netzwerkpaket).

## 1.0 – 1.2
- Erste Versionen (RakNet, dann NetherNet-LAN). Minecraft 26.60 hatte RakNet abgelöst.
