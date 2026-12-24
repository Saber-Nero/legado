"""Static compatibility audit for ArkTS API gates and documented minimum API levels."""
from pathlib import Path
import re
root = Path(__file__).resolve().parents[2]
files = list((root / "ohosApp/entry/src/main/ets").rglob("*.ets"))
text = "\n".join(f.read_text() for f in files)
checks = [
    ("HDSComponent.Core", r"deviceInfo\.sdkApiVersion\s*>=\s*23.*canIUse"),
    ("ConnectionProperties migration", r"API 24[^\n]*bearerType"),
    ("DES crypto minimum", r"DES64[^\n]*API 20"),
    ("webview cookie migration", r"fetchCookieSync[^\n]*API 11"),
]
for name, pattern in checks:
    assert re.search(pattern, text), f"missing compatibility note: {name}"
native = (root / "ohosApp/entry/src/main/ets/pages/NativeMain.ets").read_text()
assert "HdsTabs" in native and "canIUse" in native and "sdkApiVersion >= 23" in native
print(f"PASS SDK compatibility audit ({len(files)} ArkTS files)")
