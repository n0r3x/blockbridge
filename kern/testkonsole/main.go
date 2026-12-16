// Testkonsole: spielt die PS5 nach. Sucht per LAN (Port 7551) nach einer Welt, tritt ihr über
// NetherNet bei (Gophertunnel, Anmeldung ohne Xbox wie im LAN) und wartet auf die Weiterleitung.
//
// Aufruf: testkonsole -ziel 127.0.0.1:7551 -welt "Name" [-spaet] [-protokoll N]
//
//	-spaet      die frühe Weiterleitung ignorieren (wie eine Konsole, die erst nach dem Spielstart reagiert)
//	-protokoll  mit einer anderen (z. B. neueren) Protokollnummer anmelden
package main

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"flag"
	"fmt"
	"github.com/pion/webrtc/v4"
	"log/slog"
	"net"
	"os"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"github.com/df-mc/go-nethernet/discovery"
	"github.com/sandertv/gophertunnel/minecraft"
	"github.com/sandertv/gophertunnel/minecraft/protocol"
	"github.com/sandertv/gophertunnel/minecraft/protocol/packet"

	"blockbridge/rtcanpassung"
)

type andereNummer struct {
	minecraft.Protocol
	id int32
}

func (a andereNummer) ID() int32 { return a.id }

func main() {
	ziel := flag.String("ziel", "255.255.255.255:7551", "wohin die LAN-Suche geht")
	welt := flag.String("welt", "", "Name der Welt in der LAN-Liste")
	spaet := flag.Bool("spaet", false, "frühe Weiterleitung ignorieren")
	nummer := flag.Int("protokoll", 0, "Protokollnummer (0 = aktuelle)")
	ohneAdressen := flag.Bool("ohneadressen", false, "keine eigenen ICE-Adressen anbieten (Fehlschlag testen)")
	wiePS5 := flag.Bool("ps5", false, "wie die PS5 im LAN: Angebot ohne Kennung, Antwort ohne Kennung erlaubt")
	flag.Parse()
	slog.SetDefault(slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: slog.LevelError})))

	adr, err := net.ResolveUDPAddr("udp4", *ziel)
	if err != nil {
		panic(err)
	}
	d, err := discovery.ListenConfig{BroadcastAddress: adr}.Listen("0.0.0.0:0")
	if err != nil {
		panic(err)
	}
	defer d.Close()

	var id uint64
	var gefunden discovery.ServerData
	ende := time.Now().Add(15 * time.Second)
	for id == 0 && time.Now().Before(ende) {
		for nid, b := range d.Responses() {
			var s discovery.ServerData
			if s.UnmarshalBinary(b) == nil && s.LevelName == *welt {
				id, gefunden = nid, s
			}
		}
		time.Sleep(200 * time.Millisecond)
	}
	if id == 0 {
		fmt.Println("KONSOLE FEHLER: Welt nicht gefunden")
		for nid, b := range d.Responses() {
			var s discovery.ServerData
			_ = s.UnmarshalBinary(b)
			fmt.Printf("  gesehen: %d %q / %q\n", nid, s.LevelName, s.ServerName)
		}
		os.Exit(1)
	}
	fmt.Printf("KONSOLE gefunden: %q / %q, Version %s, Protokoll %d, %d/%d Spieler\n",
		gefunden.LevelName, gefunden.ServerName, gefunden.Version, gefunden.Protocol, gefunden.PlayerCount, gefunden.MaxPlayerCount)

	var mu sync.Mutex
	var angemeldet atomic.Bool
	var transfers []packet.Transfer
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()
	start := time.Now()

	dialer := minecraft.Dialer{
		PacketFunc: func(h packet.Header, payload []byte, src, dst net.Addr) {
			if h.PacketID != packet.IDTransfer {
				return
			}
			var t packet.Transfer
			t.Marshal(protocol.NewReader(bytes.NewBuffer(append([]byte(nil), payload...)), 0, false))
			mu.Lock()
			transfers = append(transfers, t)
			n := len(transfers)
			mu.Unlock()
			fmt.Printf("KONSOLE Weiterleitung %d empfangen nach %.1f s: %s:%d\n", n, time.Since(start).Seconds(), t.Address, t.Port)
			if !*spaet && !angemeldet.Load() {
				cancel() // wie Minecraft: Verbindung verlassen und zum neuen Server gehen
			}
		},
	}
	if *nummer != 0 {
		dialer.Protocol = andereNummer{Protocol: minecraft.DefaultProtocol, id: int32(*nummer)}
		fmt.Printf("KONSOLE melde mich mit Protokoll %d an\n", *nummer)
	}
	netz := minecraft.NetherNet{Signaling: d}
	if *ohneAdressen {
		var e webrtc.SettingEngine
		rtcanpassung.IPFilter(&e, func(net.IP) bool { return false })
		netz.Dialer.API = webrtc.NewAPI(webrtc.WithSettingEngine(e))
	}
	var netzwerk minecraft.Network = netz
	if *wiePS5 {
		netz.Dialer.AllowIdentitylessServer = true
		netzwerk = ps5Netz{netz}
	}
	conn, err := dialer.DialContextNetwork(ctx, netzwerk, strconv.FormatUint(id, 10))
	if err != nil {
		mu.Lock()
		n := len(transfers)
		mu.Unlock()
		if n > 0 && !*spaet {
			fmt.Println("KONSOLE OK (früh weitergeschickt)")
			return
		}
		fmt.Println("KONSOLE FEHLER beim Beitritt:", err)
		os.Exit(2)
	}
	angemeldet.Store(true)
	fmt.Printf("KONSOLE angemeldet nach %.1f s, Spielstart …\n", time.Since(start).Seconds())
	if err := conn.DoSpawnContext(ctx); err != nil {
		fmt.Println("KONSOLE FEHLER beim Spielstart:", err)
		os.Exit(3)
	}
	fmt.Printf("KONSOLE in der Welt nach %.1f s\n", time.Since(start).Seconds())
	for {
		pk, err := conn.ReadPacket()
		if err != nil {
			fmt.Println("KONSOLE FEHLER: Verbindung zu, ohne späte Weiterleitung:", err)
			os.Exit(4)
		}
		if t, ok := pk.(*packet.Transfer); ok {
			mu.Lock()
			n := len(transfers)
			mu.Unlock()
			fmt.Printf("KONSOLE späte Weiterleitung gelesen: %s:%d (insgesamt %d)\n", t.Address, t.Port, n)
			if n >= 2 || !*spaet {
				_ = conn.Close()
				fmt.Println("KONSOLE OK (nach dem Spielstart weitergeschickt)")
				return
			}
		}
	}
}

// ps5Netz wählt wie die PS5 im LAN: ohne Kennung (a=identity) im Angebot.
type ps5Netz struct{ minecraft.NetherNet }

func (n ps5Netz) DialContextIdentity(ctx context.Context, address string, _ string, _ *ecdsa.PrivateKey) (net.Conn, error) {
	return n.DialContext(ctx, address)
}
