// Prüft den Spielweg über das Handy (ab 1.10) ohne Konsole und ohne echten Server.
//
// Der Testserver (HTTP-Signalisierung wie ein Bedrock-Server, schickt jedes Paket als Echo zurück)
// bietet nur Adressen auf 127.0.0.1 an, der Testclient (spielt die Konsole) nur seine
// Netzwerkadresse. Trennt eine Sperre beide Netze, können Spieldaten nur über die Weiterleitung
// von BlockBridge fließen – wie zu Hause, wenn die Konsole den Server nicht direkt erreicht.
//
//	spielwegtest server 127.0.0.1:29100
//	spielwegtest client http://<eigene Adresse>:7571 [pakete]
package main

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"os"
	"strconv"
	"time"

	"github.com/df-mc/go-nethernet"
	"github.com/df-mc/go-nethernet/endpoint"
	"github.com/pion/webrtc/v4"

	"blockbridge/rtcanpassung"
)

func main() {
	slog.SetDefault(slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: slog.LevelError})))
	if len(os.Args) < 3 {
		fmt.Fprintln(os.Stderr, "Aufruf: spielwegtest server <tcp-adresse> | client <url> [pakete]")
		os.Exit(2)
	}
	switch os.Args[1] {
	case "server":
		server(os.Args[2])
	case "client":
		pakete := 200
		if len(os.Args) > 3 {
			pakete, _ = strconv.Atoi(os.Args[3])
		}
		client(os.Args[2], pakete)
	}
}

func api(behalte func(net.IP) bool, mitLoopback bool) *webrtc.API {
	var e webrtc.SettingEngine
	e.SetNetworkTypes([]webrtc.NetworkType{webrtc.NetworkTypeUDP4})
	e.SetIncludeLoopbackCandidate(mitLoopback)
	rtcanpassung.IPFilter(&e, behalte)
	return webrtc.NewAPI(webrtc.WithSettingEngine(e))
}

func server(adresse string) {
	h, err := endpoint.HandlerConfig{}.Serve(adresse)
	if err != nil {
		panic(err)
	}
	h.Status(endpoint.Status{ServerName: "Spielweg-Test", Protocol: 2259, Version: "1.26.71",
		LevelName: "Test", MaxPlayerCount: 10})
	l, err := nethernet.ListenConfig{AllowAnonymous: true, API: api(net.IP.IsLoopback, true)}.Listen(h)
	if err != nil {
		panic(err)
	}
	fmt.Println("SERVER BEREIT", adresse)
	for {
		c, err := l.Accept()
		if err != nil {
			if !errors.Is(err, net.ErrClosed) {
				fmt.Println("SERVER accept:", err)
			}
			return
		}
		fmt.Println("SERVER VERBUNDEN von", c.RemoteAddr())
		go func(c *nethernet.Conn) {
			defer c.Close()
			n := 0
			for {
				b, err := c.ReadPacket()
				if err != nil {
					fmt.Println("SERVER Verbindung zu Ende nach", n, "Paketen")
					return
				}
				n++
				if _, err := c.Write(append([]byte("echo:"), b...)); err != nil {
					return
				}
			}
		}(c.(*nethernet.Conn))
	}
}

func client(url string, pakete int) {
	key, _ := ecdsa.GenerateKey(elliptic.P384(), rand.Reader)
	id, err := nethernet.SelfSignedIdentity(key, "https://authorization.franchise.minecraft-services.net/")
	if err != nil {
		panic(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 25*time.Second)
	defer cancel()
	// Wie die Konsole über HTTPS, aber ohne Zertifikatsprüfung (das Relais nutzt im Test ein eigenes).
	hc := &http.Client{Transport: &http.Transport{Proxy: nil, TLSClientConfig: &tls.Config{InsecureSkipVerify: true}}}
	start := time.Now()
	c, err := nethernet.Dialer{Identity: id, API: api(func(ip net.IP) bool { return !ip.IsLoopback() }, false)}.
		DialContext(ctx, url, endpoint.ClientConfig{HTTPClient: hc}.New())
	if err != nil {
		fmt.Printf("SPIELWEGTEST FEHLER nach %s: %v\n", time.Since(start).Round(time.Millisecond), err)
		os.Exit(1)
	}
	defer c.Close()
	fmt.Printf("verbunden nach %s\n", time.Since(start).Round(time.Millisecond))
	time.AfterFunc(60*time.Second, func() {
		fmt.Println("SPIELWEGTEST FEHLER: keine Echos mehr (Zeitüberschreitung)")
		os.Exit(1)
	})
	nutz := bytes.Repeat([]byte("x"), 900)
	ok := 0
	for i := 0; i < pakete; i++ {
		inhalt := append([]byte(fmt.Sprintf("%05d", i)), nutz...)
		if _, err := c.Write(inhalt); err != nil {
			fmt.Println("SPIELWEGTEST FEHLER beim Senden:", err)
			os.Exit(1)
		}
		b, err := c.ReadPacket()
		if err != nil {
			fmt.Println("SPIELWEGTEST FEHLER beim Lesen:", err)
			os.Exit(1)
		}
		if bytes.Equal(b, append([]byte("echo:"), inhalt...)) {
			ok++
		}
	}
	fmt.Printf("SPIELWEGTEST OK: %d/%d Echos, Latenz %s\n", ok, pakete, c.Latency())
}
