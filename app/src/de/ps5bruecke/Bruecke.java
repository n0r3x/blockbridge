package de.ps5bruecke;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Die eigentliche Brücke. Reines Java ohne Android-Teile, damit sie sich auch
 * am PC testen lässt.
 *
 * So funktioniert sie:
 *   1. Die Konsole ruft im WLAN: "Gibt es hier LAN-Spiele?" (UDP-Port 19132).
 *   2. Die Brücke reicht die Frage an den echten Server weiter und gibt dessen
 *      Antwort zurück, mit sich selbst als Ziel.
 *   3. Tritt die Konsole bei, leitet die Brücke alle Datenpakete zwischen
 *      Konsole und Server unverändert in beide Richtungen weiter.
 */
public final class Bruecke {

    /** Nimmt Meldungen für das Protokoll entgegen. */
    public interface Melder {
        void melde(String text);
    }

    /** Server-Adresse aus Name/IP und Port. */
    public static final class Adresse {
        public final String host;
        public final int port;

        Adresse(String host, int port) {
            this.host = host;
            this.port = port;
        }

        @Override
        public String toString() {
            return host + ":" + port;
        }
    }

    /** Hier sucht Minecraft nach LAN-Spielen (fest vorgegeben). */
    public static final int LAN_PORT = 19132;
    /** Wird benutzt, wenn bei der Adresse kein Port steht. */
    public static final int STANDARD_SERVER_PORT = 19132;

    private static final long LEERLAUF_MS = 60_000;         // so lange bleibt eine stille Verbindung offen
    private static final long DNS_ERNEUERN_MS = 5 * 60_000; // so oft wird die Server-Adresse neu nachgeschlagen
    private static final long WARTUNG_MS = 2_000;
    private static final long SERVER_STUMM_MS = 6_000;      // ab dann gilt der Server als "antwortet nicht"
    private static final long SUCHE_NEU_MELDEN_MS = 60_000;
    private static final int MAX_SITZUNGEN = 64;
    private static final int PUFFER = 4096;                 // RakNet-Pakete sind höchstens ca. 1500 Bytes groß

    // RakNet-Details
    private static final byte[] MAGIC = {
        0x00, (byte) 0xff, (byte) 0xff, 0x00, (byte) 0xfe, (byte) 0xfe, (byte) 0xfe, (byte) 0xfe,
        (byte) 0xfd, (byte) 0xfd, (byte) 0xfd, (byte) 0xfd, 0x12, 0x34, 0x56, 0x78
    };
    private static final int ID_SUCHE = 0x01;        // "Unconnected Ping": Suche nach Spielen
    private static final int ID_SUCHE_OFFEN = 0x02;  // dasselbe, nur für Server mit freien Plätzen
    private static final int ID_BEITRITT = 0x05;     // "Open Connection Request 1": Beitritt beginnt
    private static final int ID_ANTWORT = 0x1c;      // "Unconnected Pong": Antwort des Servers

    private final String host;
    private final int port;
    private final int lanPort;
    private final Melder melder;

    private final Map<InetSocketAddress, Sitzung> sitzungen = new ConcurrentHashMap<>();
    private final Map<InetAddress, Long> suchende = new ConcurrentHashMap<>();

    private volatile boolean laeuft;
    private boolean abgebrochen;
    private volatile InetSocketAddress ziel;
    private boolean hostIstIp;
    private long letzteAufloesung;
    private DatagramSocket lan;
    private Thread wartung;

    private volatile long wartetSeit;       // seit wann eine Suche unbeantwortet ist (0 = nichts offen)
    private volatile boolean serverBekannt; // hat der Server schon einmal geantwortet?
    private volatile boolean stummGemeldet;
    private volatile String letzterServerText = "";

    public Bruecke(String host, int port, int lanPort, Melder melder) {
        this.host = host;
        this.port = port;
        this.lanPort = lanPort;
        this.melder = melder;
    }

    // ------------------------------------------------------------ Start und Stopp

    /**
     * Startet die Brücke. Schlägt die Server-Adresse nach und belegt den LAN-Port.
     * Darf nicht im Hauptthread einer Android-App aufgerufen werden.
     *
     * @throws java.net.UnknownHostException wenn die Adresse nicht gefunden wird
     * @throws java.net.BindException wenn der LAN-Port schon belegt ist
     */
    public synchronized void starte() throws IOException {
        if (laeuft || abgebrochen) {
            return;
        }
        InetAddress adresse = aufloesen();
        hostIstIp = adresse.getHostAddress().equalsIgnoreCase(host);
        ziel = new InetSocketAddress(adresse, port);
        letzteAufloesung = jetzt();

        DatagramSocket s = null;
        for (int versuch = 1; s == null; versuch++) {
            DatagramSocket neu = new DatagramSocket(null);
            try {
                neu.setReuseAddress(false);
                neu.setBroadcast(true);
                try {
                    neu.setReceiveBufferSize(1 << 20);
                } catch (IOException egal) {
                    // nur eine Optimierung
                }
                neu.bind(new InetSocketAddress(lanPort));
                s = neu;
            } catch (IOException fehler) {
                neu.close();
                // Nach einem Stopp kann der Port noch einen Augenblick belegt sein.
                if (versuch >= 5) {
                    throw fehler;
                }
                pause(250);
            }
        }
        lan = s;
        laeuft = true;

        Thread t = new Thread(this::lanSchleife, "bruecke-lan");
        t.setDaemon(true);
        t.start();
        wartung = new Thread(this::wartungsSchleife, "bruecke-wartung");
        wartung.setDaemon(true);
        wartung.start();

        melde("Brücke läuft. Server: " + host + ":" + port
                + (hostIstIp ? "" : " (" + adresse.getHostAddress() + ")"));
        List<String> eigene = lokaleAdressen();
        if (eigene.isEmpty()) {
            melde("Achtung: Kein WLAN gefunden. Handy und Konsole müssen im selben Netzwerk sein.");
        } else {
            melde("Dieses Gerät im Netzwerk: " + String.join(", ", eigene));
        }
        melde("Jetzt auf der Konsole: Minecraft > Spielen > Welten.");
    }

    /** Beendet die Brücke und gibt alle Ports frei. Kann mehrfach aufgerufen werden. */
    public synchronized void stoppe() {
        abgebrochen = true;
        if (!laeuft) {
            return;
        }
        laeuft = false;
        lan.close();
        for (Sitzung s : sitzungen.values()) {
            s.schliessen();
        }
        sitzungen.clear();
        suchende.clear();
        if (wartung != null) {
            wartung.interrupt();
        }
    }

    public boolean laeuft() {
        return laeuft;
    }

    // ------------------------------------------------------------ Pakete von der Konsole

    private void lanSchleife() {
        byte[] puffer = new byte[PUFFER];
        DatagramPacket paket = new DatagramPacket(puffer, puffer.length);
        while (laeuft) {
            try {
                paket.setLength(puffer.length);
                lan.receive(paket);
            } catch (IOException fehler) {
                if (!laeuft) {
                    break;
                }
                pause(50);
                continue;
            }
            try {
                vomGeraet(paket, puffer);
            } catch (RuntimeException fehler) {
                melde("Unerwarteter Fehler: " + fehler);
            }
        }
    }

    private void vomGeraet(DatagramPacket paket, byte[] puffer) {
        int laenge = paket.getLength();
        if (laenge < 1 || paket.getAddress() == null) {
            return;
        }
        InetSocketAddress geraet = new InetSocketAddress(paket.getAddress(), paket.getPort());
        int id = puffer[0] & 0xff;
        boolean suche = (id == ID_SUCHE || id == ID_SUCHE_OFFEN) && magicBei(puffer, 9, laenge);
        boolean beitritt = id == ID_BEITRITT && magicBei(puffer, 1, laenge);

        Sitzung s = sitzungen.get(geraet);
        if (s == null) {
            if (sitzungen.size() >= MAX_SITZUNGEN) {
                return;
            }
            try {
                s = new Sitzung(geraet, ziel);
            } catch (IOException fehler) {
                melde("Keine Verbindung zum Server möglich: " + fehler.getMessage());
                return;
            }
            sitzungen.put(geraet, s);
            s.starte();
        }
        long t = jetzt();
        s.zuletzt = t;

        if (suche) {
            Long zuvor = suchende.put(geraet.getAddress(), t);
            if (zuvor == null || t - zuvor > SUCHE_NEU_MELDEN_MS) {
                melde("Gerät sucht nach LAN-Spielen: " + geraet.getAddress().getHostAddress());
            }
            if (wartetSeit == 0) {
                wartetSeit = t;
            }
        } else if (beitritt && !s.beigetreten) {
            s.beigetreten = true;
            melde(geraet.getAddress().getHostAddress() + " tritt dem Server bei.");
        }
        s.zumServer(puffer, laenge);
    }

    // ------------------------------------------------------------ eine Verbindung Konsole <-> Server

    private final class Sitzung implements Runnable {
        final InetSocketAddress geraet;
        final InetSocketAddress server;
        final DatagramSocket auf;
        volatile long zuletzt;
        volatile boolean beigetreten;
        volatile long hin;
        volatile long zurueck;

        Sitzung(InetSocketAddress geraet, InetSocketAddress server) throws IOException {
            this.geraet = geraet;
            this.server = server;
            DatagramSocket s = new DatagramSocket();
            try {
                s.connect(server);
                s.setSoTimeout(1000);
            } catch (IOException fehler) {
                s.close();
                throw fehler;
            }
            this.auf = s;
            this.zuletzt = jetzt();
        }

        void starte() {
            Thread t = new Thread(this, "bruecke-sitzung");
            t.setDaemon(true);
            t.start();
        }

        void zumServer(byte[] daten, int laenge) {
            try {
                auf.send(new DatagramPacket(daten, laenge, server));
                hin++;
            } catch (IOException fehler) {
                // einzelne verlorene Pakete gleicht Minecraft selbst aus
            }
        }

        @Override
        public void run() {
            byte[] puffer = new byte[PUFFER];
            DatagramPacket paket = new DatagramPacket(puffer, puffer.length);
            while (laeuft && !auf.isClosed()) {
                try {
                    paket.setLength(puffer.length);
                    auf.receive(paket);
                } catch (SocketTimeoutException warten) {
                    continue;
                } catch (IOException fehler) {
                    if (!laeuft || auf.isClosed()) {
                        break;
                    }
                    pause(20);
                    continue;
                }
                int laenge = paket.getLength();
                if (laenge < 1) {
                    continue;
                }
                zuletzt = jetzt();
                byte[] raus = puffer;
                if ((puffer[0] & 0xff) == ID_ANTWORT) {
                    byte[] neu = antwortUmschreiben(puffer, laenge, lanPort);
                    if (neu != null) {
                        raus = neu;
                        laenge = neu.length;
                    }
                    antwortGesehen(neu);
                }
                try {
                    lan.send(new DatagramPacket(raus, laenge, geraet));
                    zurueck++;
                } catch (IOException fehler) {
                    if (!laeuft) {
                        break;
                    }
                }
            }
        }

        void schliessen() {
            auf.close();
        }
    }

    /** @param daten die umgeschriebene Antwort oder null, wenn ihr Format unbekannt war */
    private void antwortGesehen(byte[] daten) {
        wartetSeit = 0;
        String text = daten == null ? "Minecraft-Server" : serverText(daten, daten.length);
        if (!serverBekannt || stummGemeldet || !text.equals(letzterServerText)) {
            boolean wieder = stummGemeldet;
            serverBekannt = true;
            stummGemeldet = false;
            letzterServerText = text;
            melde((wieder ? "Server antwortet wieder: " : "Server antwortet: ") + text);
        }
    }

    // ------------------------------------------------------------ Aufräumen im Hintergrund

    private void wartungsSchleife() {
        while (laeuft) {
            try {
                Thread.sleep(WARTUNG_MS);
            } catch (InterruptedException ende) {
                break;
            }
            if (!laeuft) {
                break;
            }
            long t = jetzt();

            for (Sitzung s : sitzungen.values()) {
                if (t - s.zuletzt > LEERLAUF_MS) {
                    sitzungen.remove(s.geraet, s);
                    s.schliessen();
                    if (s.beigetreten) {
                        melde(s.geraet.getAddress().getHostAddress() + ": Verbindung beendet ("
                                + s.hin + " Pakete hin, " + s.zurueck + " zurück).");
                    }
                }
            }
            for (Map.Entry<InetAddress, Long> e : suchende.entrySet()) {
                if (t - e.getValue() > 2 * SUCHE_NEU_MELDEN_MS) {
                    suchende.remove(e.getKey(), e.getValue());
                }
            }

            long offen = wartetSeit;
            if (offen != 0 && t - offen > SERVER_STUMM_MS && !stummGemeldet) {
                stummGemeldet = true;
                melde("Der Server antwortet nicht. Stimmen Adresse und Port? Läuft der Server?");
            }

            if (!hostIstIp && t - letzteAufloesung > DNS_ERNEUERN_MS) {
                letzteAufloesung = t;
                try {
                    InetAddress neu = aufloesen();
                    if (!neu.equals(ziel.getAddress())) {
                        ziel = new InetSocketAddress(neu, port);
                        melde("Server hat eine neue Adresse: " + neu.getHostAddress());
                    }
                } catch (IOException bleibt) {
                    // alte Adresse weiter benutzen
                }
            }
        }
    }

    // ------------------------------------------------------------ Hilfen

    private InetAddress aufloesen() throws IOException {
        InetAddress[] alle = InetAddress.getAllByName(host);
        for (InetAddress a : alle) {
            if (a instanceof Inet4Address) {
                return a;
            }
        }
        return alle[0];
    }

    private void melde(String text) {
        try {
            melder.melde(text);
        } catch (RuntimeException egal) {
            // das Protokoll darf die Brücke nie anhalten
        }
    }

    private static long jetzt() {
        return System.nanoTime() / 1_000_000L;
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException egal) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean magicBei(byte[] daten, int ab, int laenge) {
        if (laenge < ab + MAGIC.length) {
            return false;
        }
        for (int i = 0; i < MAGIC.length; i++) {
            if (daten[ab + i] != MAGIC[i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * Macht aus "mein.server.de:19132" das Paar (mein.server.de, 19132).
     *
     * @throws IllegalArgumentException mit einer Meldung für den Nutzer, wenn die Eingabe nicht passt
     */
    public static Adresse adresseLesen(String eingabe) {
        String text = eingabe == null ? "" : eingabe.trim();
        int schema = text.indexOf("://");
        if (schema >= 0) {
            text = text.substring(schema + 3);
        }
        while (text.endsWith("/")) {
            text = text.substring(0, text.length() - 1);
        }
        text = text.trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("Bitte die Adresse deines Servers eintragen.");
        }
        if (text.indexOf(' ') >= 0) {
            throw new IllegalArgumentException("Die Adresse darf keine Leerzeichen enthalten.");
        }
        int doppelpunkt = text.indexOf(':');
        if (doppelpunkt != text.lastIndexOf(':')) {
            throw new IllegalArgumentException("IPv6-Adressen werden nicht unterstützt.");
        }
        String host = text;
        int port = STANDARD_SERVER_PORT;
        if (doppelpunkt >= 0) {
            host = text.substring(0, doppelpunkt);
            String portText = text.substring(doppelpunkt + 1);
            try {
                port = Integer.parseInt(portText);
            } catch (NumberFormatException fehler) {
                throw new IllegalArgumentException("Der Port „" + portText + "“ ist keine Zahl.");
            }
        }
        if (host.isEmpty()) {
            throw new IllegalArgumentException("Vor dem Doppelpunkt fehlt die Adresse.");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Der Port muss zwischen 1 und 65535 liegen.");
        }
        return new Adresse(host, port);
    }

    /**
     * Trägt in die Antwort des Servers den Port der Brücke ein. Die Konsole
     * verbindet sich dadurch mit der Brücke statt direkt mit dem Server.
     *
     * Aufbau der Antwort: Kennung (1 Byte), Zeit (8), Server-ID (8), Magic (16),
     * Textlänge (2), Text. Der Text sieht so aus:
     * MCPE;Name;Protokoll;Version;Spieler;Max;Server-ID;Welt;Modus;Modus-Nr;Port4;Port6;...
     *
     * @return das neue Paket oder null, wenn das Paket kein passendes Format hat
     */
    static byte[] antwortUmschreiben(byte[] daten, int laenge, int port) {
        final int kopf = 1 + 8 + 8 + MAGIC.length + 2;
        if (laenge < kopf || (daten[0] & 0xff) != ID_ANTWORT || !magicBei(daten, 17, laenge)) {
            return null;
        }
        int textLaenge = ((daten[33] & 0xff) << 8) | (daten[34] & 0xff);
        if (textLaenge > laenge - kopf) {
            textLaenge = laenge - kopf;
        }
        String text = new String(daten, kopf, textLaenge, StandardCharsets.UTF_8);
        String[] felder = text.split(";", -1);
        if (felder.length < 6 || !(felder[0].equals("MCPE") || felder[0].equals("MCEE"))) {
            return null;
        }
        if (felder.length > 10 && !felder[10].isEmpty()) {
            felder[10] = Integer.toString(port);
        }
        if (felder.length > 11 && !felder[11].isEmpty()) {
            felder[11] = Integer.toString(port);
        }
        byte[] neuerText = String.join(";", felder).getBytes(StandardCharsets.UTF_8);
        if (neuerText.length > 0xffff) {
            return null;
        }
        byte[] neu = new byte[kopf + neuerText.length];
        System.arraycopy(daten, 0, neu, 0, kopf - 2);
        neu[kopf - 2] = (byte) (neuerText.length >> 8);
        neu[kopf - 1] = (byte) neuerText.length;
        System.arraycopy(neuerText, 0, neu, kopf, neuerText.length);
        return neu;
    }

    /** Lesbare Kurzfassung einer Server-Antwort fürs Protokoll. */
    private static String serverText(byte[] daten, int laenge) {
        final int kopf = 1 + 8 + 8 + MAGIC.length + 2;
        String[] felder = new String(daten, kopf, laenge - kopf, StandardCharsets.UTF_8).split(";", -1);
        String name = felder.length > 1 ? felder[1].replaceAll("§.", "").trim() : "";
        StringBuilder sb = new StringBuilder(name.isEmpty() ? "Minecraft-Server" : name);
        if (felder.length > 5) {
            sb.append(" (Version ").append(felder[3]).append(", ")
              .append(felder[4]).append("/").append(felder[5]).append(" Spieler)");
        }
        return sb.toString();
    }

    /** IPv4-Adressen dieses Geräts im WLAN/LAN, z. B. "192.168.178.23". */
    public static List<String> lokaleAdressen() {
        List<String> wlan = new ArrayList<>();
        List<String> sonstige = new ArrayList<>();
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                String name = nif.getName() == null ? "" : nif.getName().toLowerCase();
                if (nif.isLoopback() || !nif.isUp()) {
                    continue;
                }
                for (InetAddress a : Collections.list(nif.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || !a.isSiteLocalAddress()) {
                        continue;
                    }
                    if (name.startsWith("wlan") || name.startsWith("swlan") || name.startsWith("ap")
                            || name.startsWith("eth") || name.startsWith("en")) {
                        wlan.add(a.getHostAddress());
                    } else if (!name.startsWith("tun") && !name.startsWith("rmnet")
                            && !name.startsWith("ccmni") && !name.startsWith("ppp")) {
                        sonstige.add(a.getHostAddress());
                    }
                }
            }
        } catch (Exception egal) {
            // dann eben ohne Anzeige
        }
        return wlan.isEmpty() ? sonstige : wlan;
    }
}
