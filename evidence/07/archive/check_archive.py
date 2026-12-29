"""Independent stdlib-only reader for the TwinDelay fixture, run with an isolated Python 3.11+."""
import io
import json
from pathlib import Path
import platform
import struct
import sys
import tomllib
from zipfile import ZipFile


def section(payload):
    buf = io.BytesIO(payload)

    def u16():
        return struct.unpack(">H", buf.read(2))[0]

    def text():
        # The material identifiers and property names/values of this fixture are ASCII.
        return buf.read(u16()).decode("ascii")

    palette = []
    for _ in range(u16()):
        name = text()
        palette.append((name, {text(): text() for _ in range(u16())}))
    bits = (len(palette) - 1).bit_length()
    shapes = []
    for _ in range(u16()):
        offsets = [u16() for _ in range(u16())]
        stream = int.from_bytes(buf.read((bits * len(offsets) + 7) // 8), "little")
        values = [(stream >> (i * bits)) & ((1 << bits) - 1) for i in range(len(offsets))]
        shapes.append((offsets, values))
    cells = {}
    for _ in range(u16()):
        corner = u16()
        offsets, values = shapes[u16()]
        values = values.copy()
        for _ in range(u16()):
            index, replacement = u16(), u16()
            values[index] = replacement
        for offset, index in zip(offsets, values, strict=True):
            cells[corner + offset] = palette[index]
    assert buf.read() == b""
    return cells


def read(path, expected):
    with ZipFile(path) as bundle:
        assert bundle.testzip() is None
        metadata = json.loads(bundle.read("bundle.json"))
        project = tomllib.loads(bundle.read("rsl.toml").decode())
        assert project["project"]["entry"] == metadata["entry"]
        lock = json.loads(bundle.read("rsl.lock"))
        for dep in lock["packages"].values():
            folder = ".rsl/packages/{source}/{id}/{version}".format(**dep)
            package = tomllib.loads(bundle.read(folder + "/rsl.toml").decode())["package"]
            assert (package["name"], package["version"]) == (dep["id"], dep["version"])
        assert json.loads(bundle.read(metadata["spec"]))["specId"] == metadata["specId"]
        assert json.loads(bundle.read(metadata["profile"]))["profileId"] == metadata["profileId"]
        raw = bundle.read(metadata["blueprint"])
    assert b"PK\x06\x06" in raw
    with ZipFile(io.BytesIO(raw)) as candidate:
        assert candidate.testzip() is None
        manifest = json.loads(candidate.read("manifest.json"))
        for key in ("candidateId", "designId", "profileId"):
            assert metadata[key] == manifest[key]
        assert manifest["candidateId"] == expected["candidateId"]
        restored = [None] * manifest["cellCount"]
        for entry in manifest["sections"]:
            index = json.loads(candidate.read(entry["origins"]))
            shapes = section(candidate.read(entry["blocks"]))
            for item in index["cells"]:
                packed = item["position"]
                local = (packed & 15, (packed >> 8) & 15, (packed >> 4) & 15)
                pos = {a: 16 * entry["section"][a] + v for a, v in zip("xyz", local)}
                block, state = shapes[packed]
                sources = {k: index["dictionary"][v] for k, v in item["refs"].items()}
                restored[item["ordinal"]] = dict(part=entry["partId"], pos=pos, owner=item["owner"],
                                                  block=block, state=state, sources=sources)
        assert restored == expected["cells"]
    return {"runtime": platform.python_implementation(), "version": platform.python_version(),
            "isolated": bool(sys.flags.isolated), "venv": sys.prefix != sys.base_prefix,
            "candidateId": metadata["candidateId"], "specId": metadata["specId"],
            "verifiedCellsIncludingStateOwnerAndSources": len(restored), "status": "PASS"}


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("Use a Python interpreter with assertions enabled")
    ref = json.loads(Path(sys.argv[2]).read_text(encoding="utf-8"))
    print(json.dumps(read(Path(sys.argv[1]), ref), indent=2))
