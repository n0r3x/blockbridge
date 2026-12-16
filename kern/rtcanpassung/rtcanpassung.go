// Package rtcanpassung gleicht Unterschiede zwischen den Hauptversionen von pion/webrtc aus.
//
// go-nethernet ist im Dezember 2026 von pion/webrtc v4 auf v5 umgestiegen. Damit der
// Minecraft-Wächter beim nächsten Minecraft-Update nur den Importpfad umstellen muss
// (github.com/pion/webrtc/v4 → v5), nutzt BlockBridge außerhalb dieses Pakets nur Teile, die in
// beiden Versionen gleich sind. Was sich geändert hat, steht hier.
package rtcanpassung

import (
	"net"
	"reflect"

	"github.com/pion/webrtc/v4"
)

// IPFilter setzt den Adressfilter für die eigenen ICE-Kandidaten.
//
// v4: SetIPFilter(func(net.IP) bool). v5: SetIPFilter(IPFilter), wobei IPFilter eine
// func(IPFilterInfo) bool ist und IPFilterInfo die Adresse im Feld IP trägt. Über reflect passt
// derselbe Quelltext zu beiden Versionen.
func IPFilter(e *webrtc.SettingEngine, behalte func(net.IP) bool) {
	methode := reflect.ValueOf(e).MethodByName("SetIPFilter")
	typ := methode.Type().In(0)
	if typ == reflect.TypeOf(behalte) {
		methode.Call([]reflect.Value{reflect.ValueOf(behalte)})
		return
	}
	f := reflect.MakeFunc(typ, func(args []reflect.Value) []reflect.Value {
		info := reflect.Indirect(args[0])
		var ip net.IP
		if info.Kind() == reflect.Struct {
			if feld := info.FieldByName("IP"); feld.IsValid() {
				ip, _ = feld.Interface().(net.IP)
			}
		}
		return []reflect.Value{reflect.ValueOf(behalte(ip)).Convert(typ.Out(0))}
	})
	methode.Call([]reflect.Value{f})
}
