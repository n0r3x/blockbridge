package main

// LAN-Suche von Minecraft (NetherNet, UDP-Port 7551) für mehrere Einträge gleichzeitig.
//
// Jeder Favorit bekommt eine eigene Netzwerk-ID und erscheint auf der Konsole als eigene
// LAN-Welt. Alle teilen sich einen UDP-Port. Für jeden Eintrag gibt es eine eigene
// Signalisierung (nethernet.Signaling), über die die Konsole ihre Verbindungsdaten schickt.
//
// Paketformat und Verschlüsselung stammen aus df-mc/go-nethernet (Paket discovery).

import (
	"context"
	"crypto/aes"
	"crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"errors"
	"fmt"
	"net"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/df-mc/go-nethernet"
	"github.com/df-mc/go-nethernet/discovery"
)

// Wartezeiten vor jeder Wiederholung eines unbestätigten Pakets, wie Minecraft.
var wiederholen = []time.Duration{100 * time.Millisecond, 200 * time.Millisecond, 400 * time.Millisecond,
	500 * time.Millisecond, 500 * time.Millisecond, 500 * time.Millisecond, 500 * time.Millisecond}

type gegenstelle struct {
	addr    *net.UDPAddr
	version uint64
	zuletzt time.Time
}

type lanHub struct {
	conn   *net.UDPConn
	melde  func(string)
	nonce  uint64
	folge  atomic.Uint64
	ctx    context.Context
	cancel context.CancelCauseFunc

	mu          sync.Mutex
	eintraege   map[uint64]*lanEintrag
	stellen     map[uint64]*gegenstelle
	empfangen   map[string]time.Time
	unbestaetig map[string]bool
	gemeldet    map[string]time.Time
	antworten   map[string]bool   // offene zuverlässige Nachrichten; true = Verbindungsantwort
	lokal       map[string]net.IP // eigene Adresse in Richtung einer Konsole
	konsole     net.IP            // Konsole, die zuletzt beitreten wollte

	anfragen atomic.Int64
}

func starteLan(port int, melde func(string)) (*lanHub, error) {
	c, err := net.ListenUDP("udp4", &net.UDPAddr{Port: port})
	if err != nil {
		return nil, err
	}
	_ = c.SetReadBuffer(1 << 20)
	ctx, cancel := context.WithCancelCause(context.Background())
	h := &lanHub{
		conn: c, melde: melde, nonce: zufall64(), ctx: ctx, cancel: cancel,
		eintraege: map[uint64]*lanEintrag{}, stellen: map[uint64]*gegenstelle{},
		empfangen: map[string]time.Time{}, unbestaetig: map[string]bool{}, gemeldet: map[string]time.Time{},
		antworten: map[string]bool{}, lokal: map[string]net.IP{},
	}
	go h.schleife()
	return h, nil
}

func (h *lanHub) schliesse() {
	h.cancel(net.ErrClosed)
	_ = h.conn.Close()
}

// neuerEintrag legt eine neue LAN-Welt mit eigener Netzwerk-ID an.
func (h *lanHub) neuerEintrag() *lanEintrag {
	e := &lanEintrag{hub: h, id: zufall64(), notifier: map[int]nethernet.Notifier{}}
	h.mu.Lock()
	h.eintraege[e.id] = e
	h.mu.Unlock()
	return e
}

func (h *lanHub) schleife() {
	puffer := make([]byte, 65536)
	for {
		n, addr, err := h.conn.ReadFromUDP(puffer)
		if err != nil {
			if h.ctx.Err() != nil {
				return
			}
			time.Sleep(50 * time.Millisecond)
			continue
		}
		daten := append([]byte(nil), puffer[:n]...)
		h.verarbeite(daten, addr)
	}
}

func (h *lanHub) verarbeite(daten []byte, addr *net.UDPAddr) {
	pk, absender, err := discovery.Unmarshal(daten)
	if err != nil {
		if h.selten("unbekannt " + addr.IP.String()) {
			detail(fmt.Sprintf("Unbekanntes Paket auf Port 7551 von %s (%d Bytes).", addr.IP, len(daten)))
		}
		return
	}
	h.mu.Lock()
	if _, eigen := h.eintraege[absender]; eigen {
		h.mu.Unlock()
		return
	}
	g := h.stellen[absender]
	if g == nil {
		for id, s := range h.stellen {
			if time.Since(s.zuletzt) > 5*time.Minute {
				delete(h.stellen, id)
			}
		}
		g = &gegenstelle{}
		h.stellen[absender] = g
	}
	g.addr, g.zuletzt = addr, time.Now()
	if v, ok := kopfVersion(daten); ok {
		g.version = v
	}
	_, bekannt := h.lokal[addr.IP.String()]
	h.mu.Unlock()
	if !bekannt {
		h.merkeLokal(addr.IP)
	}

	switch p := pk.(type) {
	case *discovery.RequestPacket:
		h.anfragen.Add(1)
		for _, e := range h.alleEintraege() {
			if d := e.daten.Load(); d != nil {
				h.schreibe(discovery.Marshal(&discovery.ResponsePacket{ApplicationData: *d}, e.id), addr)
			}
		}
		h.melde("#P " + addr.IP.String()) // für die App: Die Konsole sucht
		if h.erstmals("anfrage " + addr.IP.String()) {
			h.melde(fmt.Sprintf("Konsole sucht nach LAN-Spielen (%s) – deine Server stehen in ihrer Welten-Liste.", addr.IP))
		} else if h.selten("anfrage " + addr.IP.String()) {
			detail(fmt.Sprintf("Konsole sucht nach LAN-Spielen: %s. Einträge gesendet.", addr.IP))
		}
	case *discovery.MessagePacket:
		h.nachricht(p, absender)
	case *discovery.ReliablePacket:
		e := h.eintrag(p.RecipientID)
		if e == nil {
			return
		}
		// Empfang quittieren, sonst wiederholt die Konsole das Paket.
		h.schreibe(discovery.Marshal(&discovery.AcknowledgementPacket{
			RecipientID: absender, Nonce: p.Nonce, Sequence: p.Sequence}, e.id), addr)
		schluessel := fmt.Sprintf("%d/%d/%d", absender, p.Nonce, p.Sequence)
		h.mu.Lock()
		_, doppelt := h.empfangen[schluessel]
		h.empfangen[schluessel] = time.Now()
		if len(h.empfangen) > 256 {
			for k, t := range h.empfangen {
				if time.Since(t) > 15*time.Second {
					delete(h.empfangen, k)
				}
			}
		}
		h.mu.Unlock()
		if !doppelt {
			m := p.Message
			h.nachricht(&m, absender)
		}
	case *discovery.AcknowledgementPacket:
		k := fmt.Sprintf("%d/%d/%d", p.RecipientID, p.Nonce, p.Sequence)
		h.mu.Lock()
		delete(h.unbestaetig, k)
		antwort, offen := h.antworten[k]
		delete(h.antworten, k)
		h.mu.Unlock()
		if offen {
			diag.bestaetigt()
		}
		if antwort {
			diag.antwortStatus(1)
		}
	}
}

func (h *lanHub) nachricht(m *discovery.MessagePacket, absender uint64) {
	e := h.eintrag(m.RecipientID)
	if e == nil || m.Data == "" || m.Data == "Ping" {
		return
	}
	s := &nethernet.Signal{}
	if err := s.UnmarshalText([]byte(m.Data)); err != nil {
		return
	}
	s.NetworkID = strconv.FormatUint(absender, 10)
	switch s.Type {
	case nethernet.SignalTypeOffer:
		h.mu.Lock()
		if g := h.stellen[absender]; g != nil && g.addr != nil {
			h.konsole = g.addr.IP
		}
		h.mu.Unlock()
		diag.neuesAngebot(s.Data)
	case nethernet.SignalTypeCandidate:
		diag.ps5Kandidat(s.Data)
	case nethernet.SignalTypeError:
		diag.fehler(true, fehlerText(s.Data))
	}
	e.verteile(s)
}

// sende schickt ein Signal von Eintrag e an eine Konsole; neuere Konsolen zuverlässig.
func (h *lanHub) sende(e *lanEintrag, an uint64, text string) error {
	h.mu.Lock()
	g := h.stellen[an]
	var addr *net.UDPAddr
	var version uint64
	if g != nil {
		addr, version = g.addr, g.version
	}
	h.mu.Unlock()
	if addr == nil {
		return fmt.Errorf("Konsole %d unbekannt", an)
	}
	msg := discovery.MessagePacket{RecipientID: an, Data: text}
	istAntwort := strings.HasPrefix(text, nethernet.SignalTypeAnswer+" ")
	if istAntwort {
		diag.antwortGroesse(len(text))
	}
	if version == 0 {
		h.schreibe(discovery.Marshal(&msg, e.id), addr)
		if istAntwort {
			diag.antwortStatus(2)
		}
		return nil
	}
	folge := h.folge.Add(1)
	b := discovery.Marshal(&discovery.ReliablePacket{
		RecipientID: an, Nonce: h.nonce, Sequence: folge, SenderID: e.id, Message: msg}, e.id)
	schluessel := fmt.Sprintf("%d/%d/%d", e.id, h.nonce, folge)
	h.mu.Lock()
	h.unbestaetig[schluessel] = true
	h.antworten[schluessel] = istAntwort
	diag.gesendet()
	h.mu.Unlock()
	h.schreibe(b, addr)
	go func() {
		for _, d := range wiederholen {
			select {
			case <-time.After(d):
			case <-h.ctx.Done():
				return
			}
			h.mu.Lock()
			offen := h.unbestaetig[schluessel]
			h.mu.Unlock()
			if !offen {
				return
			}
			h.schreibe(b, addr)
		}
		h.mu.Lock()
		offen := h.unbestaetig[schluessel]
		delete(h.unbestaetig, schluessel)
		delete(h.antworten, schluessel)
		h.mu.Unlock()
		if offen && istAntwort {
			diag.antwortStatus(-1)
		}
	}()
	return nil
}

func (h *lanHub) schreibe(b []byte, addr *net.UDPAddr) {
	if _, err := h.conn.WriteToUDP(b, addr); err != nil && h.ctx.Err() == nil && h.selten("sendefehler") {
		h.melde("Paket an die Konsole ließ sich nicht senden: " + err.Error())
	}
}

func (h *lanHub) eintrag(id uint64) *lanEintrag {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.eintraege[id]
}

func (h *lanHub) alleEintraege() []*lanEintrag {
	h.mu.Lock()
	defer h.mu.Unlock()
	l := make([]*lanEintrag, 0, len(h.eintraege))
	for _, e := range h.eintraege {
		l = append(l, e)
	}
	return l
}

// erstmals ist nur beim ersten Aufruf je Schlüssel wahr.
func (h *lanHub) erstmals(schluessel string) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	if _, ok := h.gemeldet["erst "+schluessel]; ok {
		return false
	}
	h.gemeldet["erst "+schluessel] = time.Now()
	h.gemeldet[schluessel] = time.Now()
	return true
}

func (h *lanHub) selten(schluessel string) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	if t, ok := h.gemeldet[schluessel]; ok && time.Since(t) < time.Minute {
		return false
	}
	h.gemeldet[schluessel] = time.Now()
	return true
}

// ------------------------------------------------------------ ein Eintrag = eine Signalisierung

type lanEintrag struct {
	hub      *lanHub
	id       uint64
	daten    atomic.Pointer[[]byte]
	mu       sync.Mutex
	notifier map[int]nethernet.Notifier
	zaehler  int
}

var _ nethernet.Signaling = (*lanEintrag)(nil)

// setzeAnzeige legt fest, wie die Welt in der LAN-Liste der Konsole aussieht.
func (e *lanEintrag) setzeAnzeige(d *discovery.ServerData) {
	b, err := d.MarshalBinary()
	if err == nil {
		e.daten.Store(&b)
	}
}

func (e *lanEintrag) Signal(_ context.Context, s *nethernet.Signal) error {
	an, err := strconv.ParseUint(s.NetworkID, 10, 64)
	if err != nil {
		return fmt.Errorf("Netzwerk-ID: %w", err)
	}
	switch s.Type {
	case nethernet.SignalTypeCandidate:
		diag.eigenerKandidat(s.Data)
	case nethernet.SignalTypeError:
		diag.fehler(false, fehlerText(s.Data))
	}
	return e.hub.sende(e, an, s.String())
}

func (e *lanEintrag) Notify(n nethernet.Notifier) func() {
	e.mu.Lock()
	i := e.zaehler
	e.zaehler++
	e.notifier[i] = n
	e.mu.Unlock()
	return sync.OnceFunc(func() {
		e.mu.Lock()
		delete(e.notifier, i)
		e.mu.Unlock()
	})
}

func (e *lanEintrag) verteile(s *nethernet.Signal) {
	e.mu.Lock()
	l := make([]nethernet.Notifier, 0, len(e.notifier))
	for _, n := range e.notifier {
		l = append(l, n)
	}
	e.mu.Unlock()
	for _, n := range l {
		_ = n.NotifySignal(s)
	}
}

func (e *lanEintrag) Context() context.Context { return e.hub.ctx }

func (e *lanEintrag) Credentials(context.Context) (*nethernet.Credentials, error) {
	if e.hub.ctx.Err() != nil {
		return nil, net.ErrClosed
	}
	return nil, nil
}

func (e *lanEintrag) NetworkID() string { return strconv.FormatUint(e.id, 10) }

// PongData wird von Gophertunnel mit eigenen Statusdaten aufgerufen; die Anzeige
// bestimmt BlockBridge aber selbst (setzeAnzeige).
func (e *lanEintrag) PongData([]byte) {}

// ------------------------------------------------------------ Hilfen

var lanSchluessel = func() []byte {
	b := make([]byte, 8)
	binary.LittleEndian.PutUint64(b, 0xdeadbeef)
	s := sha256.Sum256(b)
	return s[:]
}()

// kopfVersion liest das Versionsfeld im Kopf eines Pakets (0 = ältere Konsole, 1 = ab 26.70).
func kopfVersion(b []byte) (uint64, bool) {
	if len(b) < 32+16 || (len(b)-32)%16 != 0 {
		return 0, false
	}
	block, err := aes.NewCipher(lanSchluessel)
	if err != nil {
		return 0, false
	}
	// Die ersten zwei AES-Blöcke reichen: Länge (2), ID (2), Absender (8), Version (8).
	klar := make([]byte, 32)
	block.Decrypt(klar[:16], b[32:48])
	if len(b) >= 64 {
		block.Decrypt(klar[16:], b[48:64])
	} else {
		return 0, false
	}
	return binary.LittleEndian.Uint64(klar[12:20]), true
}

func zufall64() uint64 {
	var b [8]byte
	for {
		if _, err := rand.Read(b[:]); err != nil {
			panic(errors.New("kein Zufall verfügbar"))
		}
		if v := binary.LittleEndian.Uint64(b[:]); v != 0 {
			return v
		}
	}
}

// merkeLokal ermittelt, über welche eigene Adresse die Konsole erreichbar ist (WLAN).
func (h *lanHub) merkeLokal(ip net.IP) {
	var lokal net.IP
	if c, err := net.DialUDP("udp4", nil, &net.UDPAddr{IP: ip, Port: 7551}); err == nil {
		if a, ok := c.LocalAddr().(*net.UDPAddr); ok {
			lokal = a.IP
		}
		_ = c.Close()
	}
	h.mu.Lock()
	h.lokal[ip.String()] = lokal
	h.mu.Unlock()
}

// lanAdresse entscheidet, ob eine eigene Adresse für die Verbindung zur Konsole angeboten wird:
// nur IPv4-Adressen, über die eine Konsole erreichbar ist (WLAN statt Mobilfunk).
func (h *lanHub) lanAdresse(ip net.IP) bool {
	if ip.To4() == nil {
		return false
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	eingeschraenkt := false
	for _, l := range h.lokal {
		if l == nil || l.IsLoopback() {
			continue
		}
		eingeschraenkt = true
		if l.Equal(ip) {
			return true
		}
	}
	return !eingeschraenkt
}

// fehlerText übersetzt die häufigsten Fehlercodes der Verbindungsaushandlung.
func fehlerText(code string) string {
	namen := map[string]string{
		"2": "Zeitüberschreitung", "5": "ICE", "13": "Antwort ungültig", "14": "keine Antwort",
		"15": "Zeitüberschreitung beim Annehmen", "16": "Verbindung ignoriert", "37": "Anmeldung fehlt",
	}
	if n, ok := namen[code]; ok {
		return code + " (" + n + ")"
	}
	return code
}

// eigeneAdresseFuerKonsole liefert die eigene WLAN-Adresse, über die die Konsole, die zuletzt
// beitreten wollte, das Handy erreicht. nil, wenn unbekannt.
func (h *lanHub) eigeneAdresseFuerKonsole() net.IP {
	if h == nil {
		return nil
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.konsole == nil {
		return nil
	}
	l := h.lokal[h.konsole.String()]
	if l == nil || l.IsUnspecified() {
		return nil
	}
	return l
}
