package de.ps5bruecke;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Hilfen rund um Adressen. (Bis Version 1.2 steckte hier die alte Java-Brücke; die Arbeit macht
 * seit 1.3 der Kern in Go.)
 */
public final class Bruecke {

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

    /** Wird benutzt, wenn bei der Adresse kein Port steht. */
    public static final int STANDARD_SERVER_PORT = 19132;

    private Bruecke() {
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
            throw new IllegalArgumentException(T.s(R.string.a_leer));
        }
        if (text.indexOf(' ') >= 0) {
            throw new IllegalArgumentException(T.s(R.string.a_leerzeichen));
        }
        int doppelpunkt = text.indexOf(':');
        if (doppelpunkt != text.lastIndexOf(':')) {
            throw new IllegalArgumentException(T.s(R.string.a_ipv6));
        }
        String host = text;
        int port = STANDARD_SERVER_PORT;
        if (doppelpunkt >= 0) {
            host = text.substring(0, doppelpunkt);
            String portText = text.substring(doppelpunkt + 1);
            try {
                port = Integer.parseInt(portText);
            } catch (NumberFormatException fehler) {
                throw new IllegalArgumentException(T.s(R.string.a_port_zahl, portText));
            }
        }
        if (host.isEmpty()) {
            throw new IllegalArgumentException(T.s(R.string.a_host_fehlt));
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException(T.s(R.string.a_port_bereich));
        }
        return new Adresse(host, port);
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
