// Prüft das Signalisierungs-Relais: wählt per HTTP-Signalisierung (wie eine Konsole nach einer
// Weiterleitung) die angegebene Adresse an. Aufruf: relaistest http://127.0.0.1:7560
package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"fmt"
	"net/http"
	"os"
	"time"

	"github.com/df-mc/go-nethernet"
	"github.com/df-mc/go-nethernet/endpoint"
)

func main() {
	key, _ := ecdsa.GenerateKey(elliptic.P384(), rand.Reader)
	id, err := nethernet.SelfSignedIdentity(key, "https://authorization.franchise.minecraft-services.net/")
	if err != nil {
		panic(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	// Standard: wie eine Konsole, die selbst erstellte Zertifikate hinnimmt. Mit RELAIS_CA=<datei>
	// streng wie die PS5: nur Zertifikate dieser Stelle, passend zum Namen.
	tc := &tls.Config{InsecureSkipVerify: true}
	if datei := os.Getenv("RELAIS_CA"); datei != "" {
		pem, err := os.ReadFile(datei)
		if err != nil {
			panic(err)
		}
		pool := x509.NewCertPool()
		pool.AppendCertsFromPEM(pem)
		tc = &tls.Config{RootCAs: pool, MaxVersion: tls.VersionTLS12}
	}
	hc := &http.Client{Transport: &http.Transport{TLSClientConfig: tc, Proxy: nil}}
	c, err := nethernet.Dialer{Identity: id}.DialContext(ctx, os.Args[1], endpoint.ClientConfig{HTTPClient: hc}.New())
	if err != nil {
		fmt.Println("RELAISTEST FEHLER:", err)
		os.Exit(1)
	}
	fmt.Println("RELAISTEST OK: verbunden, Latenz", c.Latency())
	_ = c.Close()
}
