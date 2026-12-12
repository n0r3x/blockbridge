package de.ps5bruecke;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Fragt Name, Version und Spieler der Server ab, wenn die Brücke NICHT läuft – damit die Liste
 * schon beim Öffnen der App etwas Sinnvolles zeigt. Läuft die Brücke, macht das der Kern selbst.
 */
final class ServerStatus {

    private static volatile boolean laeuft;

    private ServerStatus() {
    }

    static void abfragen(Context kontext) {
        final Context c = kontext.getApplicationContext();
        if (laeuft || BrueckenService.zustand != BrueckenService.GESTOPPT) {
            return;
        }
        final List<Favoriten.Eintrag> alle = Favoriten.laden(c);
        if (alle.isEmpty()) {
            return;
        }
        final File kern = new File(c.getApplicationInfo().nativeLibraryDir, "libblockbridge.so");
        if (!kern.exists()) {
            return;
        }
        laeuft = true;
        new Thread(() -> {
            Process p = null;
            try {
                List<String> befehl = new ArrayList<>();
                befehl.add(kern.getAbsolutePath());
                befehl.add("-nur-status");
                befehl.add("-sprache");
                befehl.add(T.s(R.string.kern_sprache));
                for (Favoriten.Eintrag e : alle) {
                    befehl.add(e.kernArgument());
                }
                ProcessBuilder pb = new ProcessBuilder(befehl);
                pb.directory(c.getFilesDir());
                pb.environment().put("HOME", c.getFilesDir().getAbsolutePath());
                pb.environment().put("TMPDIR", c.getCacheDir().getAbsolutePath());
                pb.redirectErrorStream(true);
                p = pb.start();
                p.getOutputStream().close();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String z;
                    while ((z = r.readLine()) != null) {
                        // Läuft inzwischen die Brücke, gelten deren Meldungen.
                        if (z.startsWith("#S ") && BrueckenService.zustand == BrueckenService.GESTOPPT) {
                            Favoriten.statusZeile(c, z, alle);
                            Protokoll.anstossen();
                        }
                    }
                }
                if (!p.waitFor(20, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                }
            } catch (IOException | InterruptedException | RuntimeException egal) {
                if (p != null) {
                    p.destroyForcibly();
                }
            } finally {
                laeuft = false;
            }
        }, "server-status").start();
    }
}
