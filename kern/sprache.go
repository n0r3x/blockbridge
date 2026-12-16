package main

import "fmt"

// englisch: Meldungen auf Englisch ausgeben (die App setzt -sprache en, wenn das Handy nicht
// auf Deutsch eingestellt ist). Steuerzeilen für die App (#S, #T, #P, #H, #U, #A, #G, #W) bleiben gleich.
var englisch bool

// t übersetzt einen festen Text, wenn Englisch gewählt ist.
func t(text string) string {
	if englisch {
		if en, ok := englischeTexte[text]; ok {
			return en
		}
	}
	return text
}

// tf übersetzt ein Format und füllt es aus.
func tf(format string, a ...any) string {
	return fmt.Sprintf(t(format), a...)
}
