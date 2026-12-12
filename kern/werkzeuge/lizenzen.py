#!/usr/bin/env python3
"""Sammelt die Lizenztexte aller Go-Module, die im Kern stecken (laut `go version -m`).
Aufruf: lizenzen.py <kern-binärdatei> <ausgabe.txt>"""
import os, re, subprocess, sys

binaer, ziel = sys.argv[1], sys.argv[2]
aus = subprocess.run(["go", "version", "-m", binaer], capture_output=True, text=True, check=True).stdout
module, letzt = [], None
for z in aus.splitlines():
    t = z.strip().split("\t")
    if t[0] == "dep":
        letzt = [t[1], t[2], None]; module.append(letzt)
    elif t[0] == "=>" and letzt:
        letzt[2] = t[1]

def finde(ordner):
    for n in ("LICENSE", "LICENSE.txt", "LICENSE.md", "COPYING", "LICENCE"):
        p = os.path.join(ordner, n)
        if os.path.isfile(p):
            return p
    return None

def art(text):
    t = text[:600]
    if "MIT License" in t or "Permission is hereby granted, free of charge" in text: return "MIT"
    if "Apache License" in t: return "Apache-2.0"
    if "Redistribution and use in source and binary forms" in text:
        return "BSD-3-Clause" if "Neither the name" in text or "may be used to endorse" in text else "BSD-2-Clause"
    if "ISC" in t: return "ISC"
    return "siehe Text"

teile, liste = [], []
goroot = subprocess.run(["go", "env", "GOROOT"], capture_output=True, text=True).stdout.strip()
# Ohne lokale Ersetzung (Bau aus vendor/) liegen die Quellen samt LICENSE in kern/vendor/<modul>.
vendor = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "vendor")
def ordner_fuer(m, o):
    if o and not o.startswith("./") and os.path.isdir(o):
        return o
    return os.path.join(vendor, m)
quellen = [("Go (Laufzeit und Standardbibliothek)", "", goroot)] + [(m, v, ordner_fuer(m, o)) for m, v, o in module]
for name, ver, ordner in quellen:
    p = finde(ordner) if ordner else None
    if not p:
        teile.append(f"=== {name} {ver}\n(Lizenzdatei nicht gefunden)\n"); liste.append((name, "?")); continue
    text = open(p, encoding="utf-8", errors="replace").read().strip()
    liste.append((name, art(text)))
    teile.append(f"=== {name} {ver}\nLizenz: {art(text)}\n\n{text}\n")
    for extra in ("NOTICE", "NOTICE.txt", "PATENTS"):
        q = os.path.join(ordner, extra)
        if os.path.isfile(q):
            teile.append(f"--- {name}: {extra}\n{open(q, encoding='utf-8', errors='replace').read().strip()}\n")

kopf = ["BlockBridge enthält Software folgender Projekte. Vielen Dank an alle Beteiligten!", ""]
kopf += [f"  {n}  ({a})" for n, a in liste]
kopf += ["", "Die vollständigen Lizenztexte folgen.", ""]
with open(ziel, "w", encoding="utf-8") as f:
    f.write("\n".join(kopf) + "\n" + "\n".join(teile))
print(len(liste), "Module;", {a for _, a in liste})
