package main

// Verbindungsdiagnose: hält fest, was beim Verbindungsaufbau zwischen Konsole und Handy
// passiert (Adressen, Bestätigungen, Prüfpakete), und schreibt danach eine kurze
// Zusammenfassung ins Protokoll. Damit lässt sich ein Fehlschlag aus der Ferne eingrenzen.

import (
	"fmt"
	"net"
	"os"
	"strings"
	"sync"
	"time"

	"github.com/pion/logging"
)

type diagnose struct {
	mu         sync.Mutex
	runde      int
	aktiv      bool
	gemeldet   bool
	start      time.Time
	ps5        []string
	eigene     []string
	antwort    int // 0 = offen, 1 = bestätigt, -1 = nicht bestätigt, 2 = ohne Bestätigung gesendet
	pingsRaus  int
	anfragen   int
	antworten  int
	verworfen  int
	verwGrund  string
	zustaende  []string
	fehlerPS5  string
	fehlerEig  string
	angebotLen int
	mitKennung bool // Angebot der Konsole enthält eine Kennung (a=identity) → Antwort auch mit
	antwortLen int
	gesendetN  int
	bestaetN   int
}

var diag = &diagnose{}

func (d *diagnose) neuesAngebot(sdp string) {
	d.mu.Lock()
	d.runde++
	runde := d.runde
	d.aktiv, d.gemeldet, d.start, d.angebotLen = true, false, time.Now(), len(sdp)
	d.ps5, d.eigene, d.zustaende = nil, nil, nil
	d.antwort, d.pingsRaus, d.anfragen, d.antworten, d.verworfen = 0, 0, 0, 0, 0
	d.verwGrund, d.fehlerPS5, d.fehlerEig = "", "", ""
	d.mitKennung = strings.Contains(sdp, "a=identity:")
	d.antwortLen, d.gesendetN, d.bestaetN = 0, 0, 0
	for _, z := range strings.Split(sdp, "\n") {
		z = strings.TrimSpace(z)
		if strings.HasPrefix(z, "a=candidate:") {
			d.ps5 = append(d.ps5, kandidatKurz(strings.TrimPrefix(z, "a=")))
		}
	}
	d.mu.Unlock()
	detail(t("Die Konsole möchte beitreten. Baue die Verbindung zur Konsole auf …"))
	go func() {
		time.Sleep(30 * time.Second)
		d.abschluss(runde, "")
	}()
}

func (d *diagnose) ps5Kandidat(s string) {
	d.mu.Lock()
	if d.aktiv && len(d.ps5) < 12 {
		d.ps5 = append(d.ps5, kandidatKurz(s))
	}
	d.mu.Unlock()
}

func (d *diagnose) eigenerKandidat(s string) {
	d.mu.Lock()
	if d.aktiv && len(d.eigene) < 12 {
		d.eigene = append(d.eigene, kandidatKurz(s))
	}
	d.mu.Unlock()
}

func (d *diagnose) antwortStatus(v int) {
	d.mu.Lock()
	if d.aktiv && d.antwort != 1 {
		d.antwort = v
	}
	d.mu.Unlock()
}

func (d *diagnose) fehler(vonPS5 bool, code string) {
	d.mu.Lock()
	if d.aktiv {
		if vonPS5 {
			d.fehlerPS5 = code
		} else {
			d.fehlerEig = code
		}
	}
	d.mu.Unlock()
}

// erfolg meldet eine gelungene Verbindung knapp.
func (d *diagnose) erfolg() {
	d.mu.Lock()
	if !d.aktiv || d.gemeldet {
		d.mu.Unlock()
		return
	}
	if os.Getenv("BLOCKBRIDGE_DIAGNOSE") != "" {
		d.mu.Unlock()
		d.abschluss(0, " (Testmodus)")
		return
	}
	d.gemeldet = true
	dauer := time.Since(d.start)
	d.mu.Unlock()
	detail(tf("Verbindung zur Konsole steht (nach %.1f s).", dauer.Seconds()))
}

// abschluss schreibt die Zusammenfassung, einmal je Beitrittsversuch. runde 0 = aktuelle.
func (d *diagnose) abschluss(runde int, anlass string) {
	d.mu.Lock()
	if !d.aktiv || d.gemeldet || (runde != 0 && runde != d.runde) {
		d.mu.Unlock()
		return
	}
	d.gemeldet = true
	var b strings.Builder
	fmt.Fprintf(&b, t("Diagnose%s:\n"), anlass)
	art := fmt.Sprintf("%d Zeichen, %s Serverkennung", d.antwortLen, map[bool]string{true: "mit", false: "ohne"}[d.mitKennung])
	switch d.antwort {
	case 1:
		fmt.Fprintf(&b, t("• Konsole hat die Verbindungsantwort erhalten (%s).\n"), art)
	case -1:
		fmt.Fprintf(&b, t("• Konsole hat die Verbindungsantwort NICHT bestätigt (%s).\n"), art)
	case 2:
		fmt.Fprintf(&b, t("• Verbindungsantwort gesendet (%s, ältere Konsole ohne Bestätigung).\n"), art)
	default:
		b.WriteString(t("• Verbindungsantwort noch nicht gesendet.\n"))
	}
	if d.gesendetN > 0 {
		fmt.Fprintf(&b, t("• Nachrichten an die Konsole: %d gesendet, %d bestätigt\n"), d.gesendetN, d.bestaetN)
	}
	fmt.Fprintf(&b, t("• Konsolen-Adressen: %s\n"), liste(d.ps5))
	fmt.Fprintf(&b, t("• Handy-Adressen: %s\n"), liste(d.eigene))
	fmt.Fprintf(&b, t("• Prüfpakete: %d an die Konsole, %d Antworten, %d Anfragen von der Konsole"), d.pingsRaus, d.antworten, d.anfragen)
	if d.verworfen > 0 {
		fmt.Fprintf(&b, t(", %d verworfen (%s)"), d.verworfen, d.verwGrund)
	}
	if len(d.zustaende) > 0 {
		fmt.Fprintf(&b, t("\n• Verlauf: %s"), strings.Join(d.zustaende, " → "))
	}
	if d.fehlerPS5 != "" {
		fmt.Fprintf(&b, t("\n• Konsole meldet Fehler %s"), d.fehlerPS5)
	}
	if d.fehlerEig != "" {
		fmt.Fprintf(&b, t("\n• BlockBridge meldet der Konsole Fehler %s"), d.fehlerEig)
	}
	fmt.Fprintf(&b, t("\n• Angebot der Konsole: %d Zeichen"), d.angebotLen)
	d.mu.Unlock()
	melde(b.String())
}

func liste(l []string) string {
	if len(l) == 0 {
		return t("keine")
	}
	return strings.Join(l, ", ")
}

// kandidatKurz macht aus "candidate:1 1 udp 2122260223 192.168.2.109 54321 typ host ..." den
// Text "192.168.2.109:54321 udp host". Öffentliche Adressen werden nicht ausgeschrieben.
func kandidatKurz(s string) string {
	f := strings.Fields(strings.TrimPrefix(strings.TrimSpace(s), "a="))
	if len(f) < 8 {
		return "?"
	}
	adr, port, proto, typ := f[4], f[5], strings.ToLower(f[2]), f[7]
	ip := net.ParseIP(adr)
	switch {
	case strings.HasSuffix(adr, ".local"):
		adr = "mDNS-Name"
	case ip == nil:
		adr = "Name"
	case ip.To4() == nil:
		if ip.IsLinkLocalUnicast() {
			adr = t("IPv6-lokal")
		} else {
			adr = "IPv6"
		}
	case !ip.IsPrivate() && !ip.IsLoopback() && !ip.IsLinkLocalUnicast():
		adr = t("öffentlich")
	}
	return fmt.Sprintf("%s:%s %s %s", adr, port, proto, typ)
}

// ------------------------------------------------------------ Mitschnitt der ICE-Prüfungen

// iceProtokoll zählt die Meldungen der ICE-Bibliothek (pion) für die Diagnose.
type iceProtokoll struct{}

func (iceProtokoll) NewLogger(scope string) logging.LeveledLogger {
	if scope == "ice" {
		return iceZaehler{}
	}
	return stumm{}
}

type iceZaehler struct{}

func (iceZaehler) zeile(text string) {
	d := diag
	d.mu.Lock()
	defer d.mu.Unlock()
	if !d.aktiv || d.gemeldet {
		return
	}
	switch {
	case strings.HasPrefix(text, "Ping STUN"):
		d.pingsRaus++
	case strings.HasPrefix(text, "Inbound STUN (Request)"):
		d.anfragen++
	case strings.HasPrefix(text, "Inbound STUN (SuccessResponse)"):
		d.antworten++
	case strings.HasPrefix(text, "Discard"):
		d.verworfen++
		if d.verwGrund == "" {
			d.verwGrund = kurzText(text, 90)
		}
	case strings.HasPrefix(text, "Setting new connection state: "):
		z := strings.TrimPrefix(text, "Setting new connection state: ")
		if n := len(d.zustaende); n == 0 || d.zustaende[n-1] != z {
			d.zustaende = append(d.zustaende, z)
		}
	}
}

func (z iceZaehler) Trace(m string)            { z.zeile(m) }
func (z iceZaehler) Tracef(f string, a ...any) { z.zeile(fmt.Sprintf(f, a...)) }
func (z iceZaehler) Debug(m string)            { z.zeile(m) }
func (z iceZaehler) Debugf(f string, a ...any) { z.zeile(fmt.Sprintf(f, a...)) }
func (z iceZaehler) Info(m string)             { z.zeile(m) }
func (z iceZaehler) Infof(f string, a ...any)  { z.zeile(fmt.Sprintf(f, a...)) }
func (z iceZaehler) Warn(m string)             { z.zeile(m) }
func (z iceZaehler) Warnf(f string, a ...any)  { z.zeile(fmt.Sprintf(f, a...)) }
func (z iceZaehler) Error(m string)            { z.zeile(m) }
func (z iceZaehler) Errorf(f string, a ...any) { z.zeile(fmt.Sprintf(f, a...)) }

type stumm struct{}

func (stumm) Trace(string)          {}
func (stumm) Tracef(string, ...any) {}
func (stumm) Debug(string)          {}
func (stumm) Debugf(string, ...any) {}
func (stumm) Info(string)           {}
func (stumm) Infof(string, ...any)  {}
func (stumm) Warn(string)           {}
func (stumm) Warnf(string, ...any)  {}
func (stumm) Error(string)          {}
func (stumm) Errorf(string, ...any) {}

// kennungMitsenden: Die Antwort trägt nur dann eine Serverkennung, wenn auch das Angebot der
// Konsole eine hatte. LAN-Angebote der Konsole kommen ohne; eine Antwort mit Kennung ist dann
// rund dreimal so groß und wurde von der Konsole nicht angenommen.
func (d *diagnose) kennungMitsenden() bool {
	d.mu.Lock()
	defer d.mu.Unlock()
	return d.mitKennung
}

func (d *diagnose) antwortGroesse(n int) {
	d.mu.Lock()
	if d.aktiv {
		d.antwortLen = n
	}
	d.mu.Unlock()
}

func (d *diagnose) gesendet() {
	d.mu.Lock()
	if d.aktiv {
		d.gesendetN++
	}
	d.mu.Unlock()
}

func (d *diagnose) bestaetigt() {
	d.mu.Lock()
	if d.aktiv {
		d.bestaetN++
	}
	d.mu.Unlock()
}
