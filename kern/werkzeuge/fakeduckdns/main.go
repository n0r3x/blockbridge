// Nachbau der DuckDNS-Schnittstelle für Tests: übersetzt /update-Aufrufe in Befehle an
// pebble-challtestsrv (DNS-Testserver). Aufruf: fakeduckdns :8099 http://127.0.0.1:8055 testtoken
package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"log"
	"net/http"
	"os"
)

func main() {
	adr, mgmt, token := os.Args[1], os.Args[2], os.Args[3]
	post := func(pfad string, v any) error {
		b, _ := json.Marshal(v)
		res, err := http.Post(mgmt+pfad, "application/json", bytes.NewReader(b))
		if err != nil {
			return err
		}
		res.Body.Close()
		if res.StatusCode != 200 {
			return fmt.Errorf("%s: %s", pfad, res.Status)
		}
		return nil
	}
	http.HandleFunc("/update", func(w http.ResponseWriter, r *http.Request) {
		q := r.URL.Query()
		if q.Get("token") != token || q.Get("domains") == "" {
			fmt.Fprint(w, "KO")
			log.Println("KO (Token/Name)")
			return
		}
		name := q.Get("domains") + ".duckdns.org."
		var err error
		switch {
		case q.Get("clear") == "true":
			err = post("/clear-txt", map[string]string{"host": "_acme-challenge." + name})
			log.Println("TXT gelöscht")
		case q.Get("txt") != "":
			err = post("/set-txt", map[string]string{"host": "_acme-challenge." + name, "value": q.Get("txt")})
			log.Println("TXT gesetzt:", q.Get("txt"))
		case q.Get("ip") != "":
			err = post("/add-a", map[string]any{"host": name, "addresses": []string{q.Get("ip")}})
			log.Println("A gesetzt:", q.Get("ip"))
		}
		if err != nil {
			fmt.Fprint(w, "KO")
			log.Println("Fehler:", err)
			return
		}
		fmt.Fprint(w, "OK")
	})
	log.Fatal(http.ListenAndServe(adr, nil))
}
