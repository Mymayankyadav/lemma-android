#!/usr/bin/env python3
"""Guard the production JVM bytecode against the API-30 linkage regressions found in A20 review.

This is deliberately a targeted check, not a substitute for Android lint/device execution.
"""
import struct
import sys
from pathlib import Path


def methods(path):
    data = path.read_bytes()
    assert data[:4] == b"\xca\xfe\xba\xbe", path
    position = 8

    def take(size):
        nonlocal position
        value = data[position:position + size]
        position += size
        assert len(value) == size, path
        return value

    def u2():
        return struct.unpack(">H", take(2))[0]

    pool = [None] * u2()
    index = 1
    while index < len(pool):
        tag = take(1)[0]
        if tag == 1:
            pool[index] = take(u2()).decode("utf-8", errors="replace")
        elif tag in (3, 4):
            take(4)
        elif tag in (5, 6):
            take(8)
            index += 1
        elif tag in (7, 8, 16, 19, 20):
            pool[index] = (tag, u2())
        elif tag in (9, 10, 11, 12, 17, 18):
            pool[index] = (tag, u2(), u2())
        elif tag == 15:
            take(3)
        else:
            raise AssertionError(f"Unsupported constant-pool tag {tag}: {path}")
        index += 1
    for item in pool:
        if isinstance(item, tuple) and item[0] in (10, 11):
            owner = pool[pool[item[1]][1]]
            name = pool[pool[item[2]][1]]
            yield owner, name


forbidden = {
    ("java/util/stream/Stream", "toList"),  # API 34, without core-library desugaring
    ("java/util/List", "copyOf"),
    ("java/util/Set", "copyOf"),
    ("java/util/Map", "copyOf"),
    ("java/io/InputStream", "readNBytes"),
    ("java/io/DataInputStream", "readNBytes"),
}
root = Path(sys.argv[1]) / "io/github/mymayankyadav/lemma/browser/siteaccess"
classes = [path for path in root.glob("*.class") if "Test" not in path.name]
assert (root / "SiteAccessCoordinator.class") in classes and (root / "SiteGrantStore.class") in classes
violations = [(str(path), method) for path in classes for method in methods(path) if method in forbidden]
assert not violations, violations
print(f"A20 API-30 bytecode regression guard passed ({len(classes)} production classes)")
