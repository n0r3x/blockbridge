package main

// Spielweg über das Handy (ab 1.10): Ausweichweg, wenn die Konsole den Server nach dem Wechsel
// nicht direkt erreicht (Fehler „Door“, InitialConnection-83 = NetherNetICE: Die Anmeldung über das
// Relais klappt, die Spielverbindung über UDP kommt aber nicht zustande).
//
// Dann ersetzt das Relais in der Antwort des Servers dessen Adresse durch eine Adresse dieses
// Handys und reicht die Spieldaten (UDP) in beide Richtungen unverändert weiter. Anmeldung und
// Inhalt bleiben zwischen Konsole und Server verschlüsselt (DTLS); das Handy sieht nur Pakete.
// Dafür muss BlockBridge laufen, solange gespielt wird.
//
// Welcher Weg: zuerst der bevorzugte (Schalter -spielweg, die App merkt sich, was geklappt hat).
// Kommt dieselbe Konsole kurz nach einem Wechsel wieder, hat der letzte Weg wohl nicht geklappt:
// Dann nimmt der nächste Versuch den anderen Weg.

import (
	"fmt"
	"net"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	wegDirekt = "direkt"
	wegHandy  = "handy"
)

// wiederholungsFenster: Kommt dieselbe Konsole innerhalb dieser Zeit erneut zum Server, gilt der
// letzte Versuch als gescheitert (sonst wäre sie ja auf dem Server und nicht in der LAN-Liste).
const wiederholungsFenster = 3 * time.Minute

var (
	wegMu          sync.Mutex
	bevorzugterWeg = wegDirekt
	versuche       = map[string]versuch{}
)

// versuch merkt sich je Konsole (IP-Adresse) den letzten Wechsel zum Server.
type versuch struct {
	zeit time.Time
	weg  string
	sv   *spielverbindung // nur beim Weg über das Handy
}

// setzeBevorzugtenWeg übernimmt den Schalter -spielweg.
func setzeBevorzugtenWeg(w string) {
	wegMu.Lock()
	defer wegMu.Unlock()
	if w == wegHandy {
		bevorzugterWeg = wegHandy
	} else {
		bevorzugterWeg = wegDirekt
	}
}

// wegFuer wählt den Weg für den Wechsel einer Konsole. gescheitert ist leer, wenn der bevorzugte
// Weg gilt, sonst der Weg, der eben nicht geklappt hat.
func wegFuer(konsole string) (weg, gescheitert string) {
	wegMu.Lock()
	defer wegMu.Unlock()
	v, ok := versuche[konsole]
	if !ok || time.Since(v.zeit) > wiederholungsFenster {
		return bevorzugterWeg, ""
	}
	if v.weg == wegHandy {
		if v.sv != nil && v.sv.geklappt.Load() {
			return wegHandy, "" // lief über das Handy, Spieler kommt nur wieder
		}
		return wegDirekt, wegHandy
	}
	return wegHandy, wegDirekt
}

func merkeVersuch(konsole, weg string, sv *spielverbindung) {
	wegMu.Lock()
	versuche[konsole] = versuch{zeit: time.Now(), weg: weg, sv: sv}
	wegMu.Unlock()
}

// ------------------------------------------------------------ Antwort des Servers umbauen

// kandidat ist eine a=candidate-Zeile der Antwort.
type kandidat struct {
	zeile  int
	felder []string
	adr    *net.UDPAddr
	prio   uint64
}

// serverKandidat sucht die Adresse, über die der Server Spieldaten annimmt: UDP, IPv4, am
// liebsten eine öffentliche Adresse, sonst die mit der höchsten Priorität.
func serverKandidat(zeilen []string) (*kandidat, int) {
	var beste *kandidat
	anzahl := 0
	for i, z := range zeilen {
		z = strings.TrimSpace(z)
		if !strings.HasPrefix(z, "a=candidate:") {
			continue
		}
		anzahl++
		f := strings.Fields(strings.TrimPrefix(z, "a="))
		if len(f) < 8 || !strings.EqualFold(f[2], "udp") || f[1] != "1" {
			continue
		}
		ip := net.ParseIP(f[4]).To4()
		port, err := strconv.Atoi(f[5])
		if ip == nil || err != nil || port <= 0 || port > 65535 {
			continue
		}
		prio, _ := strconv.ParseUint(f[3], 10, 64)
		k := &kandidat{zeile: i, felder: f, adr: &net.UDPAddr{IP: ip, Port: port}, prio: prio}
		if beste == nil || besser(k, beste) {
			beste = k
		}
	}
	return beste, anzahl
}

func besser(a, b *kandidat) bool {
	ao, bo := oeffentlich(a.adr.IP), oeffentlich(b.adr.IP)
	if ao != bo {
		return ao
	}
	return a.prio > b.prio
}

func oeffentlich(ip net.IP) bool {
	return !ip.IsPrivate() && !ip.IsLoopback() && !ip.IsLinkLocalUnicast() && !ip.IsUnspecified()
}

// umgebauteAntwort ersetzt alle Kandidaten durch einen einzigen mit der Adresse des Handys. Die
// übrigen Angaben der Zeile (Priorität, Erweiterungen) bleiben wie beim Server. Die Kennung des
// Servers (a=identity) bezieht sich nur auf die a=fingerprint-Zeilen und bleibt gültig.
func umgebauteAntwort(zeilen []string, k *kandidat, eigene *net.UDPAddr) string {
	neu := make([]string, 0, len(zeilen))
	ersetzt := false
	for _, z := range zeilen {
		if !strings.HasPrefix(strings.TrimSpace(z), "a=candidate:") {
			neu = append(neu, z)
			continue
		}
		if ersetzt {
			continue
		}
		ersetzt = true
		f := append([]string(nil), k.felder...)
		f[4] = eigene.IP.String()
		f[5] = strconv.Itoa(eigene.Port)
		ende := ""
		if strings.HasSuffix(z, "\r") {
			ende = "\r"
		}
		neu = append(neu, "a="+strings.Join(f, " ")+ende)
	}
	return strings.Join(neu, "\n")
}

// handyWegEinrichten startet die Weiterleitung und liefert die umgebaute Antwort.
// eigene ist die Adresse, über die die Konsole das Handy erreicht hat (Relais-Verbindung).
func handyWegEinrichten(konsole net.IP, eigene net.IP, antwort []byte) ([]byte, *spielverbindung, error) {
	if konsole == nil || eigene == nil {
		return nil, nil, fmt.Errorf("%s", t("Adresse von Konsole oder Handy unbekannt"))
	}
	zeilen := strings.Split(string(antwort), "\n")
	k, anzahl := serverKandidat(zeilen)
	if k == nil {
		return nil, nil, fmt.Errorf(t("keine passende Serveradresse in der Antwort (%d Adressen)"), anzahl)
	}
	sv, err := starteSpielverbindung(konsole, eigene, k.adr)
	if err != nil {
		return nil, nil, err
	}
	return []byte(umgebauteAntwort(zeilen, k, sv.eigeneAdresse())), sv, nil
}

// ------------------------------------------------------------ Weiterleitung der Spieldaten

// aktiveSpiele zählt die Spielverbindungen über das Handy (Steuerzeile #G für die App:
// Solange eine läuft, darf sich BlockBridge nicht beenden).
var aktiveSpiele atomic.Int32

type spielverbindung struct {
	konsoleIP net.IP
	server    *net.UDPAddr
	lan       *net.UDPConn // Seite zur Konsole (WLAN-Adresse des Handys)
	netz      *net.UDPConn // Seite zum Server (normaler Weg ins Internet)
	konsole   atomic.Pointer[net.UDPAddr]

	start            time.Time
	paketeK, paketeS atomic.Int64 // von der Konsole, vom Server
	bytesK, bytesS   atomic.Int64
	ersteK, ersteS   atomic.Int64 // Zeit (UnixNano) des ersten Pakets
	letzteK, letzteS atomic.Int64 // Zeit (UnixNano) des letzten Pakets
	geklappt         atomic.Bool
	ende             sync.Once
}

func starteSpielverbindung(konsole, eigene net.IP, server *net.UDPAddr) (*spielverbindung, error) {
	lan, err := net.ListenUDP("udp4", &net.UDPAddr{IP: eigene})
	if err != nil {
		return nil, err
	}
	netz, err := net.ListenUDP("udp4", nil)
	if err != nil {
		_ = lan.Close()
		return nil, err
	}
	sv := &spielverbindung{konsoleIP: konsole, server: server, lan: lan, netz: netz, start: time.Now()}
	melde(fmt.Sprintf("#G %d", aktiveSpiele.Add(1)))
	detail(tf("Spielweg: Konsole %s ↔ Handy %s ↔ Server %s.", konsole, sv.eigeneAdresse(), server))
	go sv.vonKonsole()
	go sv.vomServer()
	go sv.waechter()
	return sv, nil
}

func (sv *spielverbindung) eigeneAdresse() *net.UDPAddr {
	return sv.lan.LocalAddr().(*net.UDPAddr)
}

func (sv *spielverbindung) vonKonsole() {
	puffer := make([]byte, 65536)
	for {
		n, von, err := sv.lan.ReadFromUDP(puffer)
		if err != nil {
			return
		}
		if !von.IP.Equal(sv.konsoleIP) {
			continue // nur die Konsole, die gewechselt ist
		}
		jetzt := time.Now().UnixNano()
		sv.konsole.Store(von)
		if sv.paketeK.Add(1) == 1 {
			sv.ersteK.Store(jetzt)
			detail(tf("Spielweg: erstes Paket der Konsole (%s).", von))
		}
		sv.bytesK.Add(int64(n))
		sv.letzteK.Store(jetzt)
		_, _ = sv.netz.WriteToUDP(puffer[:n], sv.server)
	}
}

func (sv *spielverbindung) vomServer() {
	puffer := make([]byte, 65536)
	for {
		n, von, err := sv.netz.ReadFromUDP(puffer)
		if err != nil {
			return
		}
		if !von.IP.Equal(sv.server.IP) || von.Port != sv.server.Port {
			continue
		}
		jetzt := time.Now().UnixNano()
		if sv.paketeS.Add(1) == 1 {
			sv.ersteS.Store(jetzt)
			detail(tf("Spielweg: erste Antwort des Servers nach %d ms.", (jetzt-sv.ersteK.Load())/int64(time.Millisecond)))
		}
		sv.bytesS.Add(int64(n))
		sv.letzteS.Store(jetzt)
		if ziel := sv.konsole.Load(); ziel != nil {
			_, _ = sv.lan.WriteToUDP(puffer[:n], ziel)
		}
	}
}

// waechter prüft jede Sekunde, ob Daten fließen, und beendet die Weiterleitung, wenn nicht.
func (sv *spielverbindung) waechter() {
	takt := time.NewTicker(time.Second)
	defer takt.Stop()
	for range takt.C {
		jetzt := time.Now()
		k, s := sv.paketeK.Load(), sv.paketeS.Load()
		switch {
		case k == 0 && jetzt.Sub(sv.start) > 20*time.Second:
			melde(t("Spielweg über das Handy: Die Konsole hat keine Spieldaten geschickt, auch nicht ans Handy."))
			sv.schliesse()
			return
		case k > 0 && s == 0 && jetzt.Sub(time.Unix(0, sv.ersteK.Load())) > 15*time.Second:
			melde(tf("Spielweg über das Handy: Die Konsole schickt Daten (%d Pakete), aber der Server antwortet nicht über UDP (%s). Der Spiel-Port des Servers ist von hier aus nicht erreichbar.",
				k, sv.server))
			sv.schliesse()
			return
		}
		// Geklappt, sobald mehr als nur Prüfpakete (STUN, je ~100 Byte) und Verschlüsselungs-
		// aufbau geflossen sind: Dann laufen Anmeldung und Spiel über das Handy.
		if !sv.geklappt.Load() && sv.bytesK.Load() >= 8<<10 && sv.bytesS.Load() >= 16<<10 {
			sv.geklappt.Store(true)
			melde(t("✓ Die Spielverbindung läuft über dieses Handy. BlockBridge bitte laufen lassen, bis du den Server verlässt."))
			setzeBevorzugtenWeg(wegHandy)
			melde("#W handy") // App merkt sich den Weg für den nächsten Start
		}
		letzte := max(sv.letzteK.Load(), sv.letzteS.Load())
		if letzte > 0 && jetzt.Sub(time.Unix(0, letzte)) > 30*time.Second {
			sv.schliesse()
			return
		}
	}
}

func (sv *spielverbindung) schliesse() {
	sv.ende.Do(func() {
		_ = sv.lan.Close()
		_ = sv.netz.Close()
		if sv.geklappt.Load() {
			dauer := time.Since(sv.start).Round(time.Minute)
			if dauer < time.Minute {
				dauer = time.Minute
			}
			mb := float64(sv.bytesK.Load()+sv.bytesS.Load()) / 1e6
			melde(tf("Spielverbindung über dieses Handy beendet (%d Min., %.1f MB).", int(dauer.Minutes()), mb))
		} else {
			detail(tf("Spielweg beendet: %d Pakete von der Konsole, %d vom Server.", sv.paketeK.Load(), sv.paketeS.Load()))
		}
		melde(fmt.Sprintf("#G %d", aktiveSpiele.Add(-1)))
	})
}
