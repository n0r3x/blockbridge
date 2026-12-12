package main

// HTTPS-Name für die Konsole: Seit Minecraft 1.26.70 fragen Konsolen einen Server nach einer
// Weiterleitung nur per HTTPS an und verlangen ein Zertifikat einer anerkannten Stelle. Ein
// solches gibt es nur für echte Domainnamen. BlockBridge nutzt dafür einen kostenlosen
// DuckDNS-Namen des Nutzers:
//
//  1. Der Name zeigt auf die WLAN-Adresse des Handys (DuckDNS-Schnittstelle, Feld ip).
//  2. BlockBridge holt sich bei Let's Encrypt ein Zertifikat für den Namen. Den Nachweis, dass
//     der Name uns gehört, liefert ein TXT-Eintrag (DNS-01), den DuckDNS ebenfalls setzt.
//  3. Das Relais zeigt der Konsole dieses Zertifikat; die Konsole wird an den Namen weitergeschickt.
//
// Der DuckDNS-Token ist ein Geheimnis: Er steht nie im Protokoll.

import (
	"bytes"
	"context"
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/tls"
	"crypto/x509"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"golang.org/x/crypto/acme"
)

const letsEncrypt = "https://acme-v02.api.letsencrypt.org/directory"

type httpsName struct {
	name     string // vollständig, z. B. n0r3x-bb.duckdns.org
	sub      string // Teil vor .duckdns.org
	token    string
	api      string // DuckDNS-Schnittstelle
	acmeURL  string
	daten    string // Ordner für Konto, Schlüssel und Zertifikat
	dns      string // DNS-Server für Prüfungen (leer = automatisch)
	unsicher bool   // nur für Tests: Zertifikat der ACME-Stelle nicht prüfen

	mu       sync.Mutex
	zert     *tls.Certificate
	ablauf   time.Time
	adresse  string // zuletzt bei DuckDNS eingetragene Adresse
	gesperrt bool   // DuckDNS hat Name/Token abgelehnt
}

var httpsNamen *httpsName

// leseDuckDNSName macht aus „n0r3x-bb“, „n0r3x-bb.duckdns.org“ oder einer URL den Teilnamen.
func leseDuckDNSName(s string) (string, error) {
	s = strings.ToLower(strings.TrimSpace(s))
	s = strings.TrimPrefix(strings.TrimPrefix(s, "https://"), "http://")
	s = strings.TrimSuffix(strings.SplitN(s, "/", 2)[0], ".")
	s = strings.TrimSuffix(s, ".duckdns.org")
	if s == "" || strings.ContainsAny(s, ". _:") {
		return "", fmt.Errorf(t("DuckDNS-Name %q ungültig (Beispiel: meinname oder meinname.duckdns.org)"), s)
	}
	return s, nil
}

func neuerHTTPSName(sub, token, api, acmeURL, daten, dns string, unsicher bool) *httpsName {
	n := &httpsName{
		name: sub + ".duckdns.org", sub: sub, token: token, api: strings.TrimSuffix(api, "/"),
		acmeURL: acmeURL, daten: daten, dns: dns, unsicher: unsicher,
	}
	_ = os.MkdirAll(daten, 0o700)
	if z, ablauf, err := n.ladeZertifikat(); err == nil {
		n.zert, n.ablauf = z, ablauf
	}
	return n
}

// zertifikat liefert das gültige Zertifikat oder nil.
func (n *httpsName) zertifikat() *tls.Certificate {
	if n == nil {
		return nil
	}
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.zert == nil || time.Now().After(n.ablauf) {
		return nil
	}
	return n.zert
}

// starte trägt die Adresse ein und sorgt im Hintergrund für ein gültiges Zertifikat.
func (n *httpsName) starte() {
	go func() {
		if ip := eigeneWLANAdresse(); ip != nil {
			if err := n.aktualisiereAdresse(ip); err != nil {
				melde(t("HTTPS: ") + err.Error())
				melde("#H fehler DuckDNS")
			}
		}
		if z := n.zertifikat(); z != nil {
			melde(tf("HTTPS bereit: %s (Zertifikat bis %s).", n.name, n.ablauf.Format("02.01.2006")))
			melde("#H ok " + n.ablauf.Format("02.01.2006"))
		}
		for {
			warte := 12 * time.Hour
			n.mu.Lock()
			gesperrt := n.gesperrt
			braucht := n.zert == nil || time.Until(n.ablauf) < 30*24*time.Hour
			n.mu.Unlock()
			if gesperrt {
				return
			}
			if braucht {
				melde(tf("HTTPS: Hole ein Zertifikat für %s bei Let's Encrypt. Das dauert 1–3 Minuten …", n.name))
				melde("#H holt")
				ctx, cancel := context.WithTimeout(context.Background(), 10*time.Minute)
				err := n.hole(ctx)
				cancel()
				if err != nil {
					melde(tf("HTTPS: Zertifikat konnte nicht geholt werden: %s Neuer Versuch in einer Stunde.", kurzText(err.Error(), 220)))
					if n.zertifikat() != nil {
						melde("#H ok " + n.ablauf.Format("02.01.2006"))
					} else {
						melde("#H fehler Zertifikat")
					}
					warte = time.Hour
				} else {
					melde(tf("HTTPS: Zertifikat für %s erhalten (gültig bis %s). Die Konsole kann jetzt zum Server.", n.name, n.ablauf.Format("02.01.2006")))
					melde("#H ok " + n.ablauf.Format("02.01.2006"))
				}
			}
			time.Sleep(warte)
		}
	}()
}

// aktualisiereAdresse lässt den Namen auf ip zeigen (nur wenn sich etwas geändert hat) und
// prüft, ob das Heimnetz den Namen auflöst.
func (n *httpsName) aktualisiereAdresse(ip net.IP) error {
	if n == nil || ip == nil {
		return nil
	}
	n.mu.Lock()
	if n.gesperrt || n.adresse == ip.String() {
		n.mu.Unlock()
		return nil
	}
	n.mu.Unlock()
	if err := n.duckdns(url.Values{"ip": {ip.String()}}); err != nil {
		return err
	}
	n.mu.Lock()
	n.adresse = ip.String()
	n.mu.Unlock()
	detail(tf("HTTPS: %s zeigt jetzt auf dieses Handy (%s).", n.name, ip))
	go n.pruefeAufloesung(ip)
	return nil
}

// pruefeAufloesung fragt den DNS-Server des Routers, ob er den Namen zur Handy-Adresse auflöst.
// Manche Router blockieren Antworten mit Heimnetz-Adressen (DNS-Rebind-Schutz).
func (n *httpsName) pruefeAufloesung(ip net.IP) {
	server := n.dns
	if server == "" {
		if gw := vermuteRouter(ip); gw != nil {
			server = net.JoinHostPort(gw.String(), "53")
		}
	}
	for versuch := 0; versuch < 4; versuch++ {
		time.Sleep(time.Duration(5+versuch*25) * time.Second)
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		adressen, err := resolver(server).LookupHost(ctx, n.name)
		cancel()
		var dnsFehler *net.DNSError
		if err != nil && server != "" && n.dns == "" && !(errors.As(err, &dnsFehler) && dnsFehler.IsNotFound) {
			// Router beantwortet keine DNS-Anfragen: dann über das Handy prüfen.
			server = ""
			ctx, cancel = context.WithTimeout(context.Background(), 5*time.Second)
			adressen, err = resolver("").LookupHost(ctx, n.name)
			cancel()
		}
		for _, a := range adressen {
			if a == ip.String() {
				detail(t("HTTPS: Der Router löst den Namen richtig auf."))
				return
			}
		}
		if versuch == 3 {
			wo := t("Der Router")
			if server == "" {
				wo = t("Das Handy")
			}
			melde("#H dns")
			if err != nil {
				melde(tf("HTTPS: %s löst %s nicht auf (%s). Falls die Konsole gleich scheitert: Im Router für %s den DNS-Rebind-Schutz abschalten bzw. eine Ausnahme eintragen.", wo, n.name, kurz(err), n.name))
			} else {
				melde(tf("HTTPS: %s löst %s zu %v auf statt zu %s. Möglicherweise DNS-Rebind-Schutz im Router.", wo, n.name, adressen, ip))
			}
		}
	}
}

// duckdns ruft die DuckDNS-Schnittstelle auf. Der Token erscheint nirgends im Protokoll.
func (n *httpsName) duckdns(werte url.Values) error {
	werte.Set("domains", n.sub)
	werte.Set("token", n.token)
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, n.api+"/update?"+werte.Encode(), nil)
	if err != nil {
		return errors.New(t("DuckDNS-Anfrage ungültig"))
	}
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		return errors.New(t("DuckDNS nicht erreichbar: ") + ohneGeheimnis(err.Error(), n.token))
	}
	defer res.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(res.Body, 512))
	if !bytes.HasPrefix(bytes.TrimSpace(body), []byte("OK")) {
		n.mu.Lock()
		n.gesperrt = true
		n.mu.Unlock()
		return errors.New(t("DuckDNS lehnt ab. Stimmen Name und Token? Bitte in BlockBridge unter „HTTPS für die Konsole“ prüfen."))
	}
	return nil
}

func ohneGeheimnis(s, geheim string) string {
	if geheim == "" {
		return s
	}
	return strings.ReplaceAll(s, geheim, "***")
}

// hole beschafft ein Zertifikat per ACME (Let's Encrypt) mit DNS-01-Nachweis über DuckDNS.
func (n *httpsName) hole(ctx context.Context) error {
	konto, err := n.kontoSchluessel()
	if err != nil {
		return fmt.Errorf(t("Kontoschlüssel: %w"), err)
	}
	hc := http.DefaultClient
	if n.unsicher {
		hc = &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{InsecureSkipVerify: true}}}
	}
	c := &acme.Client{Key: konto, DirectoryURL: n.acmeURL, HTTPClient: hc, UserAgent: "BlockBridge/" + version}
	if _, err := c.Register(ctx, &acme.Account{}, acme.AcceptTOS); err != nil && !errors.Is(err, acme.ErrAccountAlreadyExists) {
		return fmt.Errorf(t("Anmeldung bei Let's Encrypt: %w"), err)
	}
	auftrag, err := c.AuthorizeOrder(ctx, acme.DomainIDs(n.name))
	if err != nil {
		return fmt.Errorf(t("Auftrag: %w"), err)
	}
	// Die Auftragsadresse kommt nur bei der Anlage mit (Location-Kopf); später fehlt sie oft.
	auftragURL := auftrag.URI
	for _, zurl := range auftrag.AuthzURLs {
		z, err := c.GetAuthorization(ctx, zurl)
		if err != nil {
			return fmt.Errorf(t("Prüfauftrag: %w"), err)
		}
		if z.Status == acme.StatusValid {
			continue
		}
		var aufgabe *acme.Challenge
		for _, ch := range z.Challenges {
			if ch.Type == "dns-01" {
				aufgabe = ch
			}
		}
		if aufgabe == nil {
			return errors.New(t("Let's Encrypt bietet keinen DNS-Nachweis an"))
		}
		wert, err := c.DNS01ChallengeRecord(aufgabe.Token)
		if err != nil {
			return err
		}
		if err := n.duckdns(url.Values{"txt": {wert}}); err != nil {
			return err
		}
		n.warteAufTXT(ctx, wert)
		if _, err := c.Accept(ctx, aufgabe); err != nil {
			return fmt.Errorf(t("Nachweis: %w"), err)
		}
		_, err = c.WaitAuthorization(ctx, z.URI)
		_ = n.duckdns(url.Values{"txt": {"entfernt"}, "clear": {"true"}})
		if err != nil {
			return fmt.Errorf(t("Nachweis abgelehnt: %w"), err)
		}
	}
	if auftrag, err = c.WaitOrder(ctx, auftragURL); err != nil {
		return fmt.Errorf(t("Auftrag: %w"), err)
	}
	// RSA-Schlüssel: mit RSA-Zertifikaten (Kette bis „ISRG Root X1“) kommen auch ältere Geräte klar.
	schluessel, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		return err
	}
	csr, err := x509.CreateCertificateRequest(rand.Reader, &x509.CertificateRequest{DNSNames: []string{n.name}}, schluessel)
	if err != nil {
		return err
	}
	kette, zurl, err := c.CreateOrderCert(ctx, auftrag.FinalizeURL, csr, true)
	if err != nil {
		// Manche ACME-Stellen schicken beim Abschluss keine Auftragsadresse mit: dann selbst
		// beim bekannten Auftrag nachfragen.
		o, err2 := c.WaitOrder(ctx, auftragURL)
		if err2 != nil || o.Status != acme.StatusValid || o.CertURL == "" {
			return fmt.Errorf(t("Zertifikat ausstellen: %w"), err)
		}
		if kette, err2 = c.FetchCert(ctx, o.CertURL, true); err2 != nil {
			return fmt.Errorf(t("Zertifikat abholen: %w"), err2)
		}
		zurl = o.CertURL
	}
	kette = n.bevorzugteKette(ctx, c, kette, zurl)
	return n.speichere(kette, schluessel)
}

// bevorzugteKette wählt, falls angeboten, die Kette, die bei „ISRG Root X1“ endet: Diese Wurzel
// kennen praktisch alle Geräte.
func (n *httpsName) bevorzugteKette(ctx context.Context, c *acme.Client, standard [][]byte, zurl string) [][]byte {
	if endetBei(standard, "ISRG Root X1") {
		return standard
	}
	alternativen, err := c.ListCertAlternates(ctx, zurl)
	if err != nil {
		return standard
	}
	for _, a := range alternativen {
		if k, err := c.FetchCert(ctx, a, true); err == nil && endetBei(k, "ISRG Root X1") {
			return k
		}
	}
	return standard
}

func endetBei(kette [][]byte, wurzel string) bool {
	if len(kette) == 0 {
		return false
	}
	letztes, err := x509.ParseCertificate(kette[len(kette)-1])
	if err != nil {
		return false
	}
	return letztes.Issuer.CommonName == wurzel || letztes.Subject.CommonName == wurzel
}

// warteAufTXT wartet, bis der TXT-Eintrag bei den DuckDNS-Namensservern sichtbar ist.
func (n *httpsName) warteAufTXT(ctx context.Context, wert string) {
	server := n.dns
	if server == "" {
		if a, err := net.DefaultResolver.LookupHost(ctx, "ns1.duckdns.org"); err == nil && len(a) > 0 {
			server = net.JoinHostPort(a[0], "53")
		}
	}
	ende := time.Now().Add(2 * time.Minute)
	for time.Now().Before(ende) {
		qctx, cancel := context.WithTimeout(ctx, 5*time.Second)
		werte, _ := resolver(server).LookupTXT(qctx, "_acme-challenge."+n.name)
		cancel()
		for _, w := range werte {
			if w == wert {
				if n.dns == "" {
					time.Sleep(15 * time.Second) // alle DuckDNS-Server sollen ihn kennen
				}
				return
			}
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(5 * time.Second):
		}
	}
}

func resolver(server string) *net.Resolver {
	if server == "" {
		return net.DefaultResolver
	}
	return &net.Resolver{PreferGo: true, Dial: func(ctx context.Context, netz, _ string) (net.Conn, error) {
		var d net.Dialer
		return d.DialContext(ctx, netz, server)
	}}
}

func (n *httpsName) kontoSchluessel() (crypto.Signer, error) {
	pfad := filepath.Join(n.daten, "konto.pem")
	if b, err := os.ReadFile(pfad); err == nil {
		if blk, _ := pem.Decode(b); blk != nil {
			if k, err := x509.ParseECPrivateKey(blk.Bytes); err == nil {
				return k, nil
			}
		}
	}
	k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, err
	}
	der, err := x509.MarshalECPrivateKey(k)
	if err != nil {
		return nil, err
	}
	return k, os.WriteFile(pfad, pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: der}), 0o600)
}

func (n *httpsName) speichere(kette [][]byte, schluessel *rsa.PrivateKey) error {
	var zb bytes.Buffer
	for _, der := range kette {
		_ = pem.Encode(&zb, &pem.Block{Type: "CERTIFICATE", Bytes: der})
	}
	kb := pem.EncodeToMemory(&pem.Block{Type: "RSA PRIVATE KEY", Bytes: x509.MarshalPKCS1PrivateKey(schluessel)})
	if err := os.WriteFile(filepath.Join(n.daten, "schluessel.pem"), kb, 0o600); err != nil {
		return err
	}
	if err := os.WriteFile(filepath.Join(n.daten, "zertifikat.pem"), zb.Bytes(), 0o600); err != nil {
		return err
	}
	z, ablauf, err := n.ladeZertifikat()
	if err != nil {
		return err
	}
	n.mu.Lock()
	n.zert, n.ablauf = z, ablauf
	n.mu.Unlock()
	return nil
}

func (n *httpsName) ladeZertifikat() (*tls.Certificate, time.Time, error) {
	z, err := tls.LoadX509KeyPair(filepath.Join(n.daten, "zertifikat.pem"), filepath.Join(n.daten, "schluessel.pem"))
	if err != nil {
		return nil, time.Time{}, err
	}
	blatt, err := x509.ParseCertificate(z.Certificate[0])
	if err != nil {
		return nil, time.Time{}, err
	}
	if blatt.VerifyHostname(n.name) != nil {
		return nil, time.Time{}, errors.New(t("Zertifikat gehört zu einem anderen Namen"))
	}
	z.Leaf = blatt
	return &z, blatt.NotAfter, nil
}

// wlanAdresse ist die WLAN-Adresse, die die App meldet (Schalter -wlan).
var wlanAdresse net.IP

// eigeneWLANAdresse ermittelt die WLAN-Adresse des Handys. Ohne Angabe der App wird sie über
// den Weg ins Internet geschätzt; das kann bei aktivem VPN oder Werbeblocker die Adresse des
// VPN sein (z. B. 10.0.0.2). Beim Weiterleiten zählt ohnehin die Adresse Richtung Konsole.
func eigeneWLANAdresse() net.IP {
	if wlanAdresse != nil {
		return wlanAdresse
	}
	c, err := net.DialUDP("udp4", nil, &net.UDPAddr{IP: net.IPv4(1, 1, 1, 1), Port: 53})
	if err != nil {
		return nil
	}
	defer c.Close()
	if a, ok := c.LocalAddr().(*net.UDPAddr); ok && !a.IP.IsLoopback() {
		return a.IP
	}
	return nil
}

// vermuteRouter nimmt die .1-Adresse im Heimnetz an (z. B. 192.168.2.1), nur für private Netze.
func vermuteRouter(ip net.IP) net.IP {
	v4 := ip.To4()
	if v4 == nil || !v4.IsPrivate() {
		return nil
	}
	return net.IPv4(v4[0], v4[1], v4[2], 1)
}
