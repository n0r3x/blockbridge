"""Erzeugt die Startbildschirm-Ebenen (adaptives Symbol) aus dem 1024er-Symbol.

python3 symbol/ebenen.py symbol/BlockBridge-Symbol-1024.png app/res
"""
import sys
from PIL import Image, ImageFilter

QUELLE, RES = sys.argv[1], sys.argv[2]
DICHTEN = {'mdpi': 108, 'hdpi': 162, 'xhdpi': 216, 'xxhdpi': 324, 'xxxhdpi': 432}

bild = Image.open(QUELLE).convert('RGB')
kachel = bild.crop((114, 114, 910, 910))          # Kachel ohne äußeren Rand
for name, s in DICHTEN.items():
    k = round(s * 84 / 108)                       # Vordergrund: 84 von 108 dp
    vorne = Image.new('RGBA', (s, s), (0, 0, 0, 0))
    vorne.paste(kachel.resize((k, k), Image.LANCZOS), ((s - k) // 2, (s - k) // 2))
    vorne.save(f'{RES}/mipmap-{name}/ic_launcher_foreground.webp', quality=92, method=6)
    hinten = kachel.resize((s, s), Image.LANCZOS).filter(ImageFilter.GaussianBlur(s / 18))
    hinten.save(f'{RES}/mipmap-{name}/ic_launcher_background.webp', quality=90, method=6)
    print(name, s)
