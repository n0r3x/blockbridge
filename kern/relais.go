package main

// Signalisierungs-Relais: Statt die Konsole direkt zum Server zu schicken, schickt BlockBridge sie an
// sich selbst (HTTP auf dem Handy). Die Anfragen der Konsole (GET /v1/join, POST /v1/join/{id}) gehen
// unverändert an den Server, die Antworten unverändert zurück. Die Spielverbindung selbst läuft
// danach direkt zwischen Konsole und Server (die Adressen stehen in Angebot und Antwort) – oder,
// wenn das nicht klappt, über dieses Handy (spielweg.go).
//
// Zweck: sichtbar machen, was beim Wechsel zum Server passiert. Die Konsole meldet dort bisher nur
// „InitialConnection-115“ (NetherNetClientSignalingError). Test mit 1.3.4: Die Konsole fragt nur per
// HTTPS an und weicht nicht auf HTTP aus; der Server kann aber nur HTTP. Darum spricht das
// Relais ab 1.3.5 HTTPS (selbst erstelltes Zertifikat) zur Konsole und HTTP zum Server.

import (
	"bufio"
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"sort"
	"strings"
	"sync"
	"time"
)

type relais struct {
	f    *favorit
	port int
}

// starteRelais lauscht auf TCP-Port port (alle Adressen) und reicht an den Server f weiter.
func starteRelais(f *favorit, port int) (*relais, error) {
	ln, err := net.Listen("tcp4", fmt.Sprintf(":%d", port))
	if err != nil {
		return nil, err
	}
	r := &relais{f: f, port: port}
	srv := &http.Server{Handler: r, ReadHeaderTimeout: 10 * time.Second}
	go func() { _ = srv.Serve(neuerTLSErkenner(ln)) }()
	return r, nil
}

var relaisClient = &http.Client{Timeout: 25 * time.Second, Transport: &http.Transport{
	TLSClientConfig: &tls.Config{InsecureSkipVerify: true},
}}

func (r *relais) ServeHTTP(w http.ResponseWriter, req *http.Request) {
	von := req.RemoteAddr
	if h, _, err := net.SplitHostPort(von); err == nil {
		von = h
	}
	pfad := req.URL.Path
	switch {
	case req.Method == http.MethodGet && pfad == "/v1/join":
		detail(tf("Relais: Konsole %s fragt die Serverinfo ab.", von))
		r.weiter(w, req, nil, nil, func(status int, body []byte) {
			if status/100 != 2 {
				melde(tf("Relais: Server antwortet auf die Serverinfo mit Status %d (%s).", status, kurzText(string(body), 160)))
				return
			}
			detail(tf("Relais: Server antwortet mit Status %d (%s).", status, kurzText(string(body), 160)))
		})
	case req.Method == http.MethodPost && strings.HasPrefix(pfad, "/v1/join/"):
		body, _ := io.ReadAll(io.LimitReader(req.Body, 1<<16))
		angebot := tf("Relais: Verbindungsangebot der Konsole: %d Zeichen, Kennung: %s, Adressen: %s.",
			len(body), kennungInfo(string(body)), kandidatenListe(string(body)))
		detail(angebot)
		weg, gescheitert := wegFuer(von)
		switch gescheitert {
		case wegDirekt:
			melde(t("Der direkte Weg zum Server hat eben nicht geklappt – dieser Versuch läuft über dieses Handy."))
		case wegHandy:
			melde(t("Der Weg über dieses Handy hat eben nicht geklappt – dieser Versuch geht direkt zum Server."))
		}
		var sv *spielverbindung
		aendere := func(status int, antwort []byte) []byte {
			if status/100 != 2 || weg != wegHandy {
				return antwort
			}
			detail(tf("Relais: Antwort des Servers: Status %d, %d Zeichen, Kennung: %s, Adressen: %s.",
				status, len(antwort), kennungInfo(string(antwort)), kandidatenListe(string(antwort))))
			var eigene net.IP
			if a, ok := req.Context().Value(http.LocalAddrContextKey).(net.Addr); ok {
				if ta, ok := a.(*net.TCPAddr); ok {
					eigene = ta.IP.To4()
				}
			}
			neu, s, err := handyWegEinrichten(net.ParseIP(von).To4(), eigene, antwort)
			if err != nil {
				melde(tf("Spielweg über das Handy geht nicht (%s) – dieser Versuch geht direkt zum Server.", kurz(err)))
				weg = wegDirekt
				return antwort
			}
			sv = s
			return neu
		}
		r.weiter(w, req, body, aendere, func(status int, antwort []byte) {
			if status/100 != 2 {
				if !ausfuehrlich {
					melde(angebot)
				}
				melde(tf("Relais: Server LEHNT AB – Status %d: %s", status, kurzText(string(antwort), 200)))
				return
			}
			merkeVersuch(von, weg, sv)
			if sv == nil {
				detail(tf("Relais: Antwort des Servers: Status %d, %d Zeichen, Kennung: %s, Adressen: %s.",
					status, len(antwort), kennungInfo(string(antwort)), kandidatenListe(string(antwort))))
			} else {
				detail(tf("Relais: an die Konsole geht stattdessen die Adresse dieses Handys: %s.", kandidatenListe(string(antwort))))
			}
			melde(t("✓ Der Server hat die Konsole angenommen. Viel Spaß!"))
			melde("#A") // für die App: Wechsel geklappt
		})
	default:
		detail(tf("Relais: unerwartete Anfrage %s %s von %s.", req.Method, pfad, von))
		http.NotFound(w, req)
	}
}

// weiter reicht die Anfrage an den Server weiter (erst das Schema, das zuletzt ging). aendere
// (darf nil sein) kann die Antwort umbauen, bevor sie an die Konsole geht; fertig bekommt die
// Antwort so, wie die Konsole sie erhalten hat.
func (r *relais) weiter(w http.ResponseWriter, req *http.Request, body []byte, aendere func(int, []byte) []byte, fertig func(int, []byte)) {
	var letzterFehler error
	for _, schema := range r.f.schemata() {
		ziel := schema + r.f.adresse() + req.URL.RequestURI()
		ctx, cancel := context.WithTimeout(req.Context(), 25*time.Second)
		aus, err := http.NewRequestWithContext(ctx, req.Method, ziel, bytes.NewReader(body))
		if err != nil {
			cancel()
			letzterFehler = err
			continue
		}
		for _, k := range []string{"Content-Type", "Accept", "User-Agent", "Authorization"} {
			if v := req.Header.Get(k); v != "" {
				aus.Header.Set(k, v)
			}
		}
		res, err := relaisClient.Do(aus)
		if err != nil {
			cancel()
			letzterFehler = err
			continue
		}
		antwort, _ := io.ReadAll(io.LimitReader(res.Body, 1<<16))
		_ = res.Body.Close()
		cancel()
		if aendere != nil {
			antwort = aendere(res.StatusCode, antwort)
		}
		for k, v := range res.Header {
			if k == "Content-Length" || k == "Connection" || k == "Transfer-Encoding" {
				continue
			}
			w.Header()[k] = v
		}
		w.WriteHeader(res.StatusCode)
		_, _ = w.Write(antwort)
		fertig(res.StatusCode, antwort)
		return
	}
	melde(tf("Relais: Server nicht erreichbar (%s).", kurz(letzterFehler)))
	http.Error(w, "server unreachable", http.StatusBadGateway)
}

// kennungInfo beschreibt die a=identity-Zeile, ohne persönliche Daten zu zeigen.
func kennungInfo(sdp string) string {
	var wert string
	for _, z := range strings.Split(sdp, "\n") {
		z = strings.TrimSpace(z)
		if strings.HasPrefix(z, "a=identity:") {
			wert = strings.TrimPrefix(z, "a=identity:")
			break
		}
	}
	if wert == "" {
		return t("keine")
	}
	roh, err := base64.StdEncoding.DecodeString(wert)
	if err != nil {
		if roh, err = base64.RawStdEncoding.DecodeString(wert); err != nil {
			return t("ja (nicht lesbar)")
		}
	}
	var umschlag struct {
		Idp struct {
			Domain string `json:"domain"`
		} `json:"idp"`
		Assertion string `json:"assertion"`
	}
	if json.Unmarshal(roh, &umschlag) != nil {
		return t("ja (nicht lesbar)")
	}
	var a struct {
		Token string `json:"token"`
	}
	_ = json.Unmarshal([]byte(umschlag.Assertion), &a)
	teile := strings.Split(a.Token, ".")
	felder, aussteller := "?", "?"
	if len(teile) == 3 {
		if p, err := base64.RawURLEncoding.DecodeString(teile[1]); err == nil {
			var claims map[string]any
			if json.Unmarshal(p, &claims) == nil {
				keys := make([]string, 0, len(claims))
				for k := range claims {
					keys = append(keys, k)
				}
				sort.Strings(keys)
				felder = strings.Join(keys, ",")
				if iss, ok := claims["iss"].(string); ok {
					aussteller = iss
				}
			}
		}
	}
	return fmt.Sprintf("ja (Dienst %s, Aussteller %s, Felder %s)", umschlag.Idp.Domain, aussteller, felder)
}

// kandidatenListe fasst die a=candidate-Zeilen zusammen (Adresse, Protokoll, Typ).
func kandidatenListe(sdp string) string {
	var l []string
	for _, z := range strings.Split(sdp, "\n") {
		z = strings.TrimSpace(z)
		if !strings.HasPrefix(z, "a=candidate:") {
			continue
		}
		f := strings.Fields(strings.TrimPrefix(z, "a="))
		if len(f) >= 8 {
			l = append(l, fmt.Sprintf("%s:%s %s %s", f[4], f[5], strings.ToLower(f[2]), f[7]))
		}
		if len(l) >= 8 {
			break
		}
	}
	if len(l) == 0 {
		return t("keine")
	}
	return strings.Join(l, ", ")
}

// tlsErkenner nimmt Verbindungen an und erkennt am ersten Byte, ob die Konsole HTTPS spricht.
// Dann übernimmt das Relais die Verschlüsselung mit einem selbst erstellten Zertifikat und
// protokolliert, was die Konsole beim Aufbau verlangt und ob sie das Zertifikat annimmt.
type tlsErkenner struct {
	net.Listener
	tlsConf *tls.Config
	bereit  chan net.Conn
	fehler  chan error
	start   sync.Once
}

func neuerTLSErkenner(ln net.Listener) *tlsErkenner {
	t := &tlsErkenner{Listener: ln, bereit: make(chan net.Conn), fehler: make(chan error, 1)}
	var zertMu sync.Mutex
	zerts := map[string]*tls.Certificate{}
	t.tlsConf = &tls.Config{
		NextProtos: []string{"http/1.1"},
		GetCertificate: func(hello *tls.ClientHelloInfo) (*tls.Certificate, error) {
			detail(tf("Relais: HTTPS-Anfrage der Konsole: Name %q, TLS bis %s, ALPN %v, %d Verfahren.",
				hello.ServerName, tlsVersion(hoechste(hello.SupportedVersions)), hello.SupportedProtos, len(hello.CipherSuites)))
			if z := httpsNamen.zertifikat(); z != nil {
				return z, nil
			}
			var ip net.IP
			if a, ok := hello.Conn.LocalAddr().(*net.TCPAddr); ok {
				ip = a.IP
			}
			schluessel := hello.ServerName + "|" + ip.String()
			zertMu.Lock()
			defer zertMu.Unlock()
			if z := zerts[schluessel]; z != nil {
				return z, nil
			}
			z, err := selbstZertifikat(hello.ServerName, ip)
			if err != nil {
				return nil, err
			}
			zerts[schluessel] = z
			return z, nil
		},
	}
	return t
}

func (t *tlsErkenner) Accept() (net.Conn, error) {
	t.start.Do(func() { go t.annehmen() })
	select {
	case c := <-t.bereit:
		return c, nil
	case err := <-t.fehler:
		return nil, err
	}
}

func (t *tlsErkenner) annehmen() {
	for {
		c, err := t.Listener.Accept()
		if err != nil {
			t.fehler <- err
			return
		}
		go t.pruefe(c)
	}
}

func (t *tlsErkenner) pruefe(c net.Conn) {
	br := bufio.NewReader(c)
	_ = c.SetDeadline(time.Now().Add(15 * time.Second))
	b, err := br.Peek(1)
	if err != nil {
		_ = c.Close()
		return
	}
	g := &gepufferteVerbindung{Conn: c, r: br}
	if b[0] != 0x16 {
		_ = c.SetDeadline(time.Time{})
		t.bereit <- g
		return
	}
	tc := tls.Server(g, t.tlsConf)
	if err := tc.Handshake(); err != nil {
		if httpsNamen.zertifikat() != nil {
			melde(tf("Relais: HTTPS-Aufbau gescheitert, obwohl das Let's-Encrypt-Zertifikat bereitlag (%s).", kurzText(err.Error(), 120)))
		} else {
			melde(tf("Relais: HTTPS-Aufbau gescheitert – die Konsole nimmt nur Zertifikate für einen echten Namen an (%s). DuckDNS einrichten.", kurzText(err.Error(), 120)))
		}
		_ = c.Close()
		return
	}
	st := tc.ConnectionState()
	detail(tf("Relais: HTTPS-Verbindung steht (%s, ALPN %q) – die Konsole hat das Zertifikat angenommen.",
		tlsVersion(st.Version), st.NegotiatedProtocol))
	_ = c.SetDeadline(time.Time{})
	t.bereit <- tc
}

type gepufferteVerbindung struct {
	net.Conn
	r *bufio.Reader
}

func (g *gepufferteVerbindung) Read(p []byte) (int, error) { return g.r.Read(p) }

func hoechste(v []uint16) uint16 {
	var m uint16
	for _, x := range v {
		if x > m && x < 0x0400 {
			m = x
		}
	}
	return m
}

func tlsVersion(v uint16) string {
	switch v {
	case tls.VersionTLS10:
		return "TLS 1.0"
	case tls.VersionTLS11:
		return "TLS 1.1"
	case tls.VersionTLS12:
		return "TLS 1.2"
	case tls.VersionTLS13:
		return "TLS 1.3"
	}
	return fmt.Sprintf("0x%04x", v)
}

// selbstZertifikat erstellt ein selbst signiertes Zertifikat für den Namen bzw. die Adresse.
func selbstZertifikat(name string, ip net.IP) (*tls.Certificate, error) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, err
	}
	nr, _ := rand.Int(rand.Reader, big.NewInt(1<<62))
	cn := name
	if cn == "" && ip != nil {
		cn = ip.String()
	}
	if cn == "" {
		cn = "BlockBridge"
	}
	vorlage := &x509.Certificate{
		SerialNumber:          nr,
		Subject:               pkix.Name{CommonName: cn, Organization: []string{"BlockBridge"}},
		NotBefore:             time.Now().Add(-24 * time.Hour),
		NotAfter:              time.Now().Add(365 * 24 * time.Hour),
		KeyUsage:              x509.KeyUsageDigitalSignature,
		ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		BasicConstraintsValid: true,
	}
	if name != "" {
		if nip := net.ParseIP(name); nip != nil {
			vorlage.IPAddresses = append(vorlage.IPAddresses, nip)
		} else {
			vorlage.DNSNames = append(vorlage.DNSNames, name)
		}
	}
	if ip != nil {
		vorlage.IPAddresses = append(vorlage.IPAddresses, ip)
	}
	der, err := x509.CreateCertificate(rand.Reader, vorlage, vorlage, &key.PublicKey, key)
	if err != nil {
		return nil, err
	}
	return &tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key}, nil
}
