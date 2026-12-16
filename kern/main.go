// BlockBridge-Kern: zeigt Minecraft-Server als LAN-Welten auf der Konsole an und schickt
// die Konsole beim Beitritt per "Transfer" direkt zum echten Server weiter.
//
// Aufruf:  blockbridge [-port 7551] host:port[=Name] [host:port[=Name] ...]
//
// Ausgabe auf stdout, eine Zeile je Ereignis (Deutsch). Zeilen, die mit "#" beginnen,
// sind für die App bestimmt:
//
//	#S <nr> ok <spieler> <max> <version> <name>   Server erreichbar
//	#S <nr> aus <grund>                           Server nicht erreichbar
//	#T <nr> frueh|spaet|fehler                    Ergebnis einer Weiterleitung
//
// Das Programm endet, wenn stdin geschlossen wird.
package main

import (
	"bufio"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"errors"
	"flag"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/df-mc/go-nethernet"
	"github.com/df-mc/go-nethernet/discovery"
	"github.com/df-mc/go-nethernet/endpoint"
	"github.com/go-gl/mathgl/mgl32"
	"github.com/pion/webrtc/v4"
	"github.com/sandertv/gophertunnel/minecraft"
	"github.com/sandertv/gophertunnel/minecraft/protocol"
	"github.com/sandertv/gophertunnel/minecraft/protocol/login"
	"github.com/sandertv/gophertunnel/minecraft/protocol/packet"

	"blockbridge/rtcanpassung"
)

const version = "1.10"

var ausgabe sync.Mutex

// lanZentrale ist die LAN-Suche; das Relais braucht daraus die eigene WLAN-Adresse.
var lanZentrale *lanHub

// fruehVersucht merkt sich, wann eine Konsole früh weitergeschickt wurde.
var fruehVersucht sync.Map

// ausfuehrlich: auch Einzelheiten ins Protokoll schreiben (Schalter in der App).
var ausfuehrlich bool

// detail schreibt eine Einzelheit nur ins ausführliche Protokoll. Fehler meldet BlockBridge
// immer mit allen nötigen Angaben.
func detail(text string) {
	if ausfuehrlich {
		melde(text)
	}
}

func melde(text string) {
	ausgabe.Lock()
	fmt.Println(text)
	ausgabe.Unlock()
}

type favorit struct {
	nr      int
	host    string
	port    uint16
	name    string // vom Nutzer, kann leer sein
	eintrag *lanEintrag

	mu       sync.Mutex
	status   *endpoint.Status
	erreicht *bool
	schema   string  // "http://" oder "https://", was zuletzt ging
	relais   *relais // Signalisierungs-Relais auf dem Handy (nil = direkt weiterschicken)
}

// schemata liefert die Schemata zum Server, das zuletzt erfolgreiche zuerst.
func (f *favorit) schemata() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.schema == "https://" {
		return []string{"https://", "http://"}
	}
	return []string{"http://", "https://"}
}

func (f *favorit) adresse() string {
	return net.JoinHostPort(f.host, strconv.Itoa(int(f.port)))
}

func (f *favorit) anzeigeName() string {
	if f.name != "" {
		return f.name
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.status != nil && strings.TrimSpace(f.status.ServerName) != "" {
		return f.status.ServerName
	}
	return f.host
}

func main() {
	port := flag.Int("port", 7551, "UDP-Port der LAN-Suche (Minecraft: 7551)")
	// Frühe Weiterleitung (vor dem Spielstart) ist aus: Die Konsole nimmt sie nicht an und gerät
	// danach beim Wechsel zum Server in einen Fehler (InitialConnection-115).
	frueh := flag.Duration("frueh", 0, "frühe Weiterleitung vor dem Spielstart versuchen (0 = aus)")
	relaisPort := flag.Int("relais", 7560, "TCP-Port des Signalisierungs-Relais, Favorit n nutzt Port+n (0 = aus)")
	duckName := flag.String("duckdns", "", "DuckDNS-Name für HTTPS (Token in BLOCKBRIDGE_DUCKDNS_TOKEN)")
	daten := flag.String("daten", "", "Ordner für Zertifikat und Schlüssel (Standard: $HOME/blockbridge)")
	duckAPI := flag.String("duckdns-api", "https://www.duckdns.org", "DuckDNS-Schnittstelle (nur für Tests ändern)")
	acmeURL := flag.String("acme", letsEncrypt, "ACME-Verzeichnis (nur für Tests ändern)")
	acmeUnsicher := flag.Bool("acme-unsicher", false, "nur Tests: Zertifikat der ACME-Stelle nicht prüfen")
	dnsServer := flag.String("dns", "", "nur Tests: DNS-Server für Prüfungen (host:port)")
	wlan := flag.String("wlan", "", "WLAN-Adresse des Handys (von der App; sonst geschätzt)")
	flag.BoolVar(&ausfuehrlich, "ausfuehrlich", false, "ausführliches Protokoll (zur Fehlersuche)")
	sprache := flag.String("sprache", "de", "Sprache der Meldungen: de oder en")
	nurStatus := flag.Bool("nur-status", false, "nur einmal den Status der Server abfragen (#S-Zeilen) und beenden")
	spielweg := flag.String("spielweg", wegDirekt, "erster Weg der Spielverbindung: direkt oder handy (über dieses Handy)")
	flag.Parse()
	englisch = *sprache == "en"
	setzeBevorzugtenWeg(*spielweg)
	if ip := net.ParseIP(strings.TrimSpace(*wlan)); ip != nil && ip.To4() != nil {
		wlanAdresse = ip.To4()
	}
	if flag.NArg() == 0 {
		fmt.Fprintln(os.Stderr, "Aufruf: blockbridge host:port[=Name] ...")
		os.Exit(2)
	}

	// Konsolen tragen bei LAN-Beitritten Werte ein, die Gophertunnel sonst ablehnt (z. B. die
	// Netzwerk-ID als Serveradresse). BlockBridge braucht diese Daten nicht.
	login.SkipClientDataValidation = true

	var favoriten []*favorit
	for i, arg := range flag.Args() {
		f, err := leseFavorit(i, arg)
		if err != nil {
			melde(t("Fehler: ") + err.Error())
			os.Exit(2)
		}
		favoriten = append(favoriten, f)
	}
	if *nurStatus {
		statusEinmal(favoriten)
		return
	}

	hub, err := starteLan(*port, melde)
	if err != nil {
		var adr *net.OpError
		if errors.As(err, &adr) {
			melde(tf("Fehler: Port %d ist auf diesem Handy belegt. Eine andere App nutzt ihn gerade – bitte andere Spiele- und LAN-Apps ganz beenden und neu starten.", *port))
		} else {
			melde(t("Fehler beim Start: ") + err.Error())
		}
		os.Exit(3)
	}
	defer hub.schliesse()
	lanZentrale = hub

	if *duckName != "" {
		sub, err := leseDuckDNSName(*duckName)
		token := strings.TrimSpace(os.Getenv("BLOCKBRIDGE_DUCKDNS_TOKEN"))
		switch {
		case err != nil:
			melde(t("HTTPS: ") + err.Error())
			melde("#H fehler Name")
		case token == "":
			melde(t("HTTPS: Der DuckDNS-Token fehlt. Bitte unter „HTTPS für die Konsole“ eintragen."))
			melde("#H fehler Token")
		default:
			ordner := *daten
			if ordner == "" {
				ordner = filepath.Join(os.Getenv("HOME"), "blockbridge")
			}
			httpsNamen = neuerHTTPSName(sub, token, *duckAPI, *acmeURL, ordner, *dnsServer, *acmeUnsicher)
			httpsNamen.starte()
		}
	} else if *relaisPort > 0 {
		melde(t("Hinweis: Ohne DuckDNS-Name kann die Konsole nicht zum Server wechseln (sie verlangt seit 1.26.70 HTTPS). Bitte unter „HTTPS für die Konsole“ einrichten."))
	}

	technik := slog.New(slog.NewTextHandler(technikAusgabe{}, &slog.HandlerOptions{Level: slog.LevelError}))

	// WebRTC-Einstellungen für die Verbindung zur Konsole: nur IPv4 über das WLAN anbieten
	// (kein Mobilfunk, kein IPv6) und die Prüfungen für die Diagnose mitzählen.
	einst := webrtc.SettingEngine{LoggerFactory: iceProtokoll{}}
	einst.SetNetworkTypes([]webrtc.NetworkType{webrtc.NetworkTypeUDP4})
	rtcanpassung.IPFilter(&einst, hub.lanAdresse)
	api := webrtc.NewAPI(webrtc.WithSettingEngine(einst))

	// Serverkennung: nur, wenn das Angebot der Konsole selbst eine enthält (siehe kennungMitsenden).
	kennungSchluessel, err := ecdsa.GenerateKey(elliptic.P384(), rand.Reader)
	if err != nil {
		melde(t("Fehler beim Start: ") + err.Error())
		os.Exit(3)
	}
	kennung := func(context.Context) (*nethernet.Identity, error) {
		if !diag.kennungMitsenden() {
			return nil, nil
		}
		return nethernet.ServerIdentity(kennungSchluessel, "self")
	}

	for _, f := range favoriten {
		if *relaisPort > 0 {
			if r, err := starteRelais(f, *relaisPort+f.nr); err == nil {
				f.relais = r
			} else {
				melde(tf("Hinweis: Relais-Port %d ist belegt, schicke direkt weiter (%s).", *relaisPort+f.nr, kurz(err)))
			}
		}
		f.eintrag = hub.neuerEintrag()
		f.aktualisiereAnzeige()
		cfg := minecraft.ListenConfig{
			AuthenticationDisabled: true, // LAN: die echte Anmeldung macht danach der Server
			AcceptedProtocols:      kulanzProtokolle(),
			AllowUnknownPackets:    true,
			AllowInvalidPackets:    true,
			LoginTimeout:           30 * time.Second,
			ErrorLog:               technik,
		}
		l, err := cfg.ListenNetwork(minecraft.NetherNet{
			Signaling: f.eintrag,
			ListenConfig: nethernet.ListenConfig{
				AllowAnonymous:      true,
				Log:                 technik,
				IssueServerIdentity: kennung,
				API:                 api,
				// Konsolen brauchen über WLAN manchmal länger als die üblichen 5 Sekunden.
				ConnContext: func(parent context.Context, _ *nethernet.Conn) (context.Context, context.CancelFunc) {
					return context.WithTimeout(parent, 20*time.Second)
				},
			},
		}, f.eintrag.NetworkID())
		if err != nil {
			melde(tf("Fehler beim Start für %s: %s", f.adresse(), err.Error()))
			os.Exit(3)
		}
		defer l.Close()
		go nimmAn(l, f, *frueh)
		go fragStatusAb(f)
	}
	melde(tf("BlockBridge %s läuft (Minecraft %s, Protokoll %d). %d Server auf der LAN-Liste.",
		version, protocol.CurrentVersion, protocol.CurrentProtocol, len(favoriten)))

	// Läuft, bis die App stdin schließt.
	_, _ = io.Copy(io.Discard, bufio.NewReader(os.Stdin))
}

func leseFavorit(nr int, arg string) (*favorit, error) {
	adresse, name, _ := strings.Cut(arg, "=")
	adresse = strings.TrimSpace(adresse)
	adresse = strings.TrimPrefix(strings.TrimPrefix(adresse, "https://"), "http://")
	adresse = strings.TrimRight(adresse, "/")
	host, p, err := net.SplitHostPort(adresse)
	if err != nil {
		host, p = adresse, "19132"
	}
	n, err := strconv.ParseUint(p, 10, 16)
	if err != nil || n == 0 || host == "" {
		return nil, fmt.Errorf(t("Adresse %q ist ungültig"), arg)
	}
	return &favorit{nr: nr, host: host, port: uint16(n), name: strings.TrimSpace(name)}, nil
}

// ------------------------------------------------------------ Anzeige in der LAN-Liste

func (f *favorit) aktualisiereAnzeige() {
	f.mu.Lock()
	s := f.status
	f.mu.Unlock()
	d := &discovery.ServerData{
		ServerName:            "BlockBridge",
		Protocol:              protocol.CurrentProtocol,
		Version:               protocol.CurrentVersion,
		LevelName:             f.anzeigeName(),
		MaxPlayerCount:        10,
		AcceptsOnlineAuth:     true,
		AcceptsSelfSignedAuth: true,
		Nonce:                 fmt.Sprintf("%016x%016x", zufall64(), zufall64()),
		ConnectionType:        4,
	}
	if s != nil {
		// Version und Protokoll vom echten Server übernehmen: Der Server wird mit jedem
		// Minecraft-Update aktualisiert, die Konsole zeigt den Eintrag dann passend an.
		if s.Protocol > 0 {
			d.Protocol = int32(s.Protocol)
		}
		if s.Version != "" {
			d.Version = s.Version
		}
		d.PlayerCount = int32(s.PlayerCount)
		if s.MaxPlayerCount > 0 {
			d.MaxPlayerCount = int32(s.MaxPlayerCount)
		}
		d.GameType = int32(s.GameType)
	}
	f.eintrag.setzeAnzeige(d)
}

// ------------------------------------------------------------ Serverstatus

func statusClient() *endpoint.Client {
	unsicher := &http.Client{Timeout: 8 * time.Second, Transport: &http.Transport{
		// Bedrock-Server haben meist kein offizielles Zertifikat; hier geht es nur um den Status.
		TLSClientConfig: &tls.Config{InsecureSkipVerify: true},
	}}
	return endpoint.ClientConfig{HTTPClient: unsicher}.New()
}

// statusAbfragen fragt den Server einmal nach Name, Version und Spielern (erst HTTPS, dann HTTP).
func statusAbfragen(client *endpoint.Client, f *favorit) (s endpoint.Status, schema string, err error) {
	for _, schema = range []string{"https://", "http://"} {
		ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
		s, err = client.Status(ctx, schema+f.adresse())
		cancel()
		if err == nil {
			return s, schema, nil
		}
	}
	return s, "", err
}

// statusZeile ist die Steuerzeile für die App: "#S <nr> ok <spieler> <max> <version> <name>" oder "#S <nr> aus <grund>".
func statusZeile(f *favorit, s endpoint.Status, err error) string {
	if err != nil {
		return fmt.Sprintf("#S %d aus %s", f.nr, kurz(err))
	}
	return fmt.Sprintf("#S %d ok %d %d %s %s", f.nr, s.PlayerCount, s.MaxPlayerCount, s.Version, ohneFarben(s.ServerName))
}

// statusEinmal: für die App, wenn die Brücke nicht läuft – alle Server gleichzeitig abfragen, dann Ende.
func statusEinmal(favoriten []*favorit) {
	client := statusClient()
	var wg sync.WaitGroup
	for _, f := range favoriten {
		wg.Add(1)
		go func(f *favorit) {
			defer wg.Done()
			s, _, err := statusAbfragen(client, f)
			melde(statusZeile(f, s, err))
		}(f)
	}
	wg.Wait()
}

func fragStatusAb(f *favorit) {
	client := statusClient()
	for {
		s, gegangen, err := statusAbfragen(client, f)
		f.mu.Lock()
		vorher := f.erreicht
		ok := err == nil
		f.erreicht = &ok
		alt := f.status
		if ok {
			f.status = &s
			f.schema = gegangen
		}
		f.mu.Unlock()
		if ok {
			if vorher == nil || !*vorher || alt == nil || alt.ServerName != s.ServerName || alt.Version != s.Version {
				melde(tf("Server erreichbar (%s): „%s“ (%s), Version %s, %d/%d Spieler.",
					strings.TrimSuffix(gegangen, "://"), ohneFarben(s.ServerName), f.adresse(), s.Version, s.PlayerCount, s.MaxPlayerCount))
				if s.Protocol > int(protocol.CurrentProtocol) {
					melde(tf("Hinweis: Der Server ist neuer (Protokoll %d) als BlockBridge (%d). BlockBridge versucht es trotzdem.",
						s.Protocol, protocol.CurrentProtocol))
					melde(fmt.Sprintf("#U %d", s.Protocol)) // App sucht sofort nach einem Update
				}
			}
			melde(statusZeile(f, s, nil))
		} else {
			if vorher == nil || *vorher {
				melde(tf("Server %s antwortet nicht (%s). Stimmen Adresse und Port?", f.adresse(), kurz(err)))
			}
			melde(statusZeile(f, s, err))
		}
		f.aktualisiereAnzeige()
		time.Sleep(30 * time.Second)
	}
}

// ------------------------------------------------------------ Beitritt und Weiterleitung

func nimmAn(l *minecraft.Listener, f *favorit, frueh time.Duration) {
	for {
		c, err := l.Accept()
		if err != nil {
			return
		}
		diag.erfolg()
		go weiterleiten(c.(*minecraft.Conn), f, frueh)
	}
}

func weiterleiten(c *minecraft.Conn, f *favorit, frueh time.Duration) {
	defer c.Close()
	wer := c.IdentityData().DisplayName
	if wer == "" {
		wer = t("Die Konsole")
	}
	if id := c.Proto().ID(); id != protocol.CurrentProtocol {
		melde(tf("Hinweis: %s nutzt Protokoll %d, BlockBridge kennt %d. Versuche es trotzdem.", wer, id, protocol.CurrentProtocol))
		if id > protocol.CurrentProtocol {
			melde(fmt.Sprintf("#U %d", id)) // App sucht sofort nach einem Update
		}
	}
	melde(tf("%s tritt „%s“ bei …", wer, ohneFarben(f.anzeigeName())))

	weg := make(chan struct{})
	go func() {
		for {
			if _, err := c.ReadPacket(); err != nil {
				close(weg)
				return
			}
		}
	}()
	transfer := &packet.Transfer{Address: f.host, Port: f.port}
	if f.relais != nil {
		if ip := lanZentrale.eigeneAdresseFuerKonsole(); ip != nil {
			ziel := ip.String()
			if httpsNamen.zertifikat() != nil {
				if err := httpsNamen.aktualisiereAdresse(ip); err != nil {
					melde(t("HTTPS: ") + err.Error())
				}
				ziel = httpsNamen.name
			} else if httpsNamen != nil {
				melde(t("HTTPS: Das Zertifikat ist noch nicht da – die Konsole wird es ablehnen. Bitte warten, bis „Zertifikat erhalten“ im Protokoll steht."))
			}
			transfer = &packet.Transfer{Address: ziel, Port: uint16(f.relais.port)}
			detail(tf("Weiterleitung über das BlockBridge-Relais %s:%d.", ziel, f.relais.port))
		}
	}

	// Kommt dieselbe Konsole kurz nach einer frühen Weiterleitung wieder, hat die frühe
	// Weiterleitung wohl nicht geklappt: Dann gleich nach dem Spielstart weiterschicken.
	schluessel := c.IdentityData().XUID + "|" + wer
	fruehMoeglich := frueh > 0
	if zeit, ok := fruehVersucht.Load(schluessel); fruehMoeglich && ok && time.Since(zeit.(time.Time)) < 90*time.Second {
		fruehMoeglich = false
		detail(t("Zweiter Versuch kurz nach dem ersten: diesmal erst nach dem Spielstart."))
	}

	// Stufe 1: sofort, noch vor dem Spielstart. Braucht nur die Anmelde-Pakete, die sich
	// zwischen Minecraft-Versionen kaum ändern.
	if !fruehMoeglich {
		// direkt zu Stufe 2
	} else if err := c.WritePacket(transfer); err == nil {
		_ = c.Flush()
		select {
		case <-weg:
			fruehVersucht.Store(schluessel, time.Now())
			melde(tf("%s wurde zu %s weitergeschickt.", wer, f.adresse()))
			melde(fmt.Sprintf("#T %d frueh", f.nr))
			return
		case <-time.After(frueh):
		}
	}

	// Stufe 2: erst eine leere Welt starten, dann weiterschicken.
	// StartGame kehrt zurück, sobald die Konsole „gespawnt“ ist (SetLocalPlayerAsInitialised).
	if fruehMoeglich {
		detail(t("Die Konsole reagiert erst nach dem Spielstart, versuche es so …"))
	} else {
		detail(t("Kurze Ladewelt, danach geht es weiter zum Server …"))
	}
	if err := c.StartGameTimeout(leereWelt(), 30*time.Second); err != nil {
		melde(t("Fehler beim Spielstart: ") + kurz(err))
		melde(fmt.Sprintf("#T %d fehler", f.nr))
		return
	}
	// Kurz in der Welt ankommen lassen, dann weiterschicken. Die Verbindung bleibt offen, bis die
	// Konsole selbst trennt: Wer zu früh auflegt, bricht die Weiterleitung ab.
	time.Sleep(time.Second)
	_ = c.WritePacket(transfer)
	_ = c.Flush()
	select {
	case <-weg:
		if f.relais != nil && httpsNamen.zertifikat() != nil {
			melde(tf("%s ist auf dem Weg zum Server …", wer))
		} else {
			melde(tf("%s wurde zu %s weitergeschickt.", wer, f.adresse()))
		}
		melde(fmt.Sprintf("#T %d spaet", f.nr))
	case <-time.After(15 * time.Second):
		melde(t("Die Konsole hat die Weiterleitung nicht angenommen."))
		melde(fmt.Sprintf("#T %d fehler", f.nr))
	}
}

func leereWelt() minecraft.GameData {
	return minecraft.GameData{
		WorldName:       "BlockBridge",
		EntityUniqueID:  1,
		EntityRuntimeID: 1,
		PlayerGameMode:  2, // Abenteuer: nichts kaputt machen
		WorldGameMode:   2,
		BaseGameVersion: "*",
		PlayerPosition:  mgl32.Vec3{0, 100, 0},
		WorldSpawn:      protocol.BlockPos{0, 100, 0},
		Dimension:       0,
		ChunkRadius:     4,
		Time:            6000,
	}
}

// ------------------------------------------------------------ Kulanz bei neuen Minecraft-Versionen

// kulanzProtokoll gibt sich als neuere Protokollnummer aus, spricht aber das aktuelle Protokoll.
// Für die wenigen Pakete beim Anmelden und Weiterschicken reicht das meist.
type kulanzProtokoll struct {
	minecraft.Protocol
	id int32
}

func (k kulanzProtokoll) ID() int32 { return k.id }

func kulanzProtokolle() []minecraft.Protocol {
	l := make([]minecraft.Protocol, 0, 3000)
	for i := int32(1); i <= 3000; i++ {
		l = append(l, kulanzProtokoll{Protocol: minecraft.DefaultProtocol, id: protocol.CurrentProtocol + i})
	}
	return l
}

// ------------------------------------------------------------ Hilfen

type technikAusgabe struct{}

func (technikAusgabe) Write(b []byte) (int, error) {
	text := strings.TrimSpace(string(b))
	if i := strings.Index(text, "msg="); i >= 0 {
		text = text[i+4:]
	}
	melde(t("Technik: ") + kurzText(text, 300))
	if strings.Contains(text, "error handling offer") {
		diag.abschluss(0, " zum fehlgeschlagenen Beitritt")
	}
	return len(b), nil
}

func ohneFarben(s string) string {
	var b strings.Builder
	r := []rune(s)
	for i := 0; i < len(r); i++ {
		if r[i] == '§' && i+1 < len(r) {
			i++
			continue
		}
		b.WriteRune(r[i])
	}
	return strings.TrimSpace(b.String())
}

func kurz(err error) string {
	var ne net.Error
	switch {
	case errors.As(err, &ne) && ne.Timeout():
		return t("keine Antwort")
	case strings.Contains(err.Error(), "connection refused"):
		return t("Verbindung abgelehnt")
	case strings.Contains(err.Error(), "no such host"):
		return t("Adresse nicht gefunden")
	}
	return kurzText(err.Error(), 120)
}

func kurzText(s string, n int) string {
	if len([]rune(s)) <= n {
		return s
	}
	return string([]rune(s)[:n]) + "…"
}
