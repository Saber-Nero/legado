"""Compare signed HAPs built with the same ABI, build mode and signing configuration."""
from collections import defaultdict
from hashlib import sha256
from pathlib import Path
from sys import argv
from zipfile import ZipFile


def inspect(path):
    totals = defaultdict(lambda: [0, 0, 0])
    copies = defaultdict(list)
    with ZipFile(path) as hap:
        for entry in hap.infolist():
            if entry.is_dir():
                continue
            name = entry.filename
            group = name if name.endswith(".so") else name.partition("/")[0]
            if "/" not in name:
                group = "metadata"
            row = totals[group]
            row[0] += 1
            row[1] += entry.file_size
            row[2] += entry.compress_size
            if entry.file_size:
                digest = sha256()
                with hap.open(entry) as stream:
                    for chunk in iter(lambda: stream.read(256 * 1024), b""):
                        digest.update(chunk)
                copies[digest.digest()].append(name)
    print(path, "bytes", path.stat().st_size)
    print("files    unpacked     packed  group")
    for group, (count, raw, packed) in sorted(totals.items(), key=lambda item: -item[1][2]):
        print(f"{count:5} {raw:11} {packed:10}  {group}")
    print("container/signature bytes", path.stat().st_size - sum(row[2] for row in totals.values()))
    duplicates = [names for names in copies.values() if len(names) > 1]
    print("nonempty duplicate groups", len(duplicates))
    for names in duplicates:
        print("  ", " = ".join(names))


default = Path(__file__).resolve().parents[1] / "entry/build/default/outputs/default/entry-default-signed.hap"
for file in argv[1:] or [default]:
    inspect(Path(file))
