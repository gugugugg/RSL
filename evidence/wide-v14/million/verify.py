"""Independent RSBP v2 section decoder for the U6 million-cell acceptance run."""
from __future__ import annotations

import argparse
from array import array
from collections import Counter
from dataclasses import dataclass
import gzip
import hashlib
from io import BytesIO, TextIOWrapper
import json
from pathlib import Path
from struct import Struct
import uuid
from zipfile import ZipFile

from prepare import (ENTRY, HEADER, ORIGINAL, PROJECT, REPORT, SEMANTICS, SOURCE,
                     read_json, require, rows)


@dataclass
class Material:
    name: str
    full: dict[str, str]
    expression: str
    # For each explicit property, the original token's half-open offsets in the RHS.
    spans: dict[str, tuple[int, int, str]]


def material(token, catalog, shorthand=False):
    name, _, tail = token.partition("[")
    props = catalog[name]
    state = dict(props["defaults"])
    if shorthand:
        expression = "mc." + name.removeprefix("minecraft:")
        return Material(name, state, expression, {"block": (0, len(expression), "assign")})
    expression = 'block("' + name + '"'
    spans = {"block": (6, len(expression), "block")}
    if tail:
        require(tail.endswith("]"), token)
        for pair in tail[:-1].split(","):
            key, value = pair.split("=")
            require(key not in spans and value in props["properties"][key], token)
            state[key] = value
            expression += ", " + key + " = "
            start = len(expression)
            expression += '"' + value + '"'
            spans[key] = start, len(expression), key
    return Material(name, state, expression + ")", spans)


class Reference:
    """One compact row per baseline cell. Positions are independent of archive ordering."""
    def __init__(self, catalog):
        self.catalog, self.palette, self.table = catalog, [], {}
        self.x, self.y, self.z = array("i"), array("i"), array("i")
        self.line, self.start, self.column = array("I"), array("I"), array("I")
        self.ids, self.counts = array("I"), Counter()
        self.changes = 0
        # Scenario.identity("unit", source) uses a Java name-based UUID on the JSON string.
        self.digest = hashlib.md5(usedforsecurity=False)
        self.digest.update(b'"')

    def add_text(self, line):
        self.digest.update(line.replace('"', '\\"').replace("\n", "\\n").encode("ascii"))

    def finish(self):
        self.digest.update(b'"')
        self.unit = "unit-" + str(uuid.UUID(bytes=self.digest.digest(), version=3))
        self.bounds = [f(axis) for f in (min, max) for axis in (self.x, self.y, self.z)]
        self.pending = Counter()
        for name, count in self.counts.items():
            for op in ("support", "behavior"):
                rule = self.catalog[name]["rules"][op]
                if rule == "STATIC" or (op, rule) == ("behavior", "WORLD"):
                    continue
                self.pending[name, op, rule, "UNKNOWN"] += count
        self.unchecked = sorted({k[0] for k in self.pending})

    def add(self, xyz, raw, line_no, line_start, prefix, shorthand=False):
        key = raw, shorthand
        if key not in self.table:
            self.table[key] = len(self.palette)
            self.palette.append(material(raw, self.catalog, shorthand))
        ordinal = self.table[key]
        mat = self.palette[ordinal]
        self.x.append(xyz[0])
        self.y.append(xyz[1])
        self.z.append(xyz[2])
        self.ids.append(ordinal)
        self.line.append(line_no)
        self.start.append(line_start + len(prefix))
        self.column.append(len(prefix) + 1)
        self.counts[mat.name] += 1
        return mat.expression

    def merged(self, stream, index, edit, source):
        self.add_text(HEADER)
        offset = len(HEADER)
        if source:
            require(source.read(offset) == HEADER, "project header")
        for i, row in enumerate(stream):
            x, y, z, raw = row.split()
            xyz = int(x), int(y), int(z)
            if edit and i + 4 == edit["line"]:
                require(list(xyz) == edit["pos"] and raw == edit["before"], edit)
                raw = edit["after"]
                self.changes += 1
            prefix = f"    self[{x}, {y}, {z}] = "
            expression = self.add(xyz, raw, i + 4, offset, prefix)
            text = prefix + expression + "\n"
            if source and source.readline() != text:
                raise ValueError(f"{SOURCE}:{i+4} expected {text.strip()}")
            self.add_text(text)
            offset += len(text)
        self.add_text("}\n")
        if source:
            require(source.read() == "}\n", "project footer")
        self.finish()
        require(self.changes == int(bool(edit)), "edit count")
        require(len(self.ids) == index["cells"] and self.bounds == index["bounds"], self.bounds)
        require(self.unchecked == sorted(set().union(*(p["unchecked"] for p in index["parts"]))), self.unchecked)

    def legacy(self, stream, part):
        path = ORIGINAL / part["project"] / SOURCE
        text = path.read_text(encoding="ascii")
        self.add_text(text)
        starts, lines, pos = [], text.splitlines(keepends=True), 0
        for line in lines:
            starts.append(pos)
            pos += len(line)
        for x, y, z, raw, expr, n in rows(path, part["entry"]):
            require(stream.readline() == f"{x} {y} {z} {raw}\n", (path, n))
            prefix, rhs = lines[n-1].split("] = ")
            expected = self.add((x, y, z), raw, n, starts[n-1], prefix + "] = ", rhs.startswith("mc."))
            require(expected == rhs.rstrip(), (path, n, expr))
        self.finish()
        require(self.bounds == part["bounds"] and len(self.ids) == part["cells"], part["id"])


U16 = Struct(">H")


def decode(payload, identities):
    """Decode Java ArchiveSection palettes, packed shape indices, instances and patches."""
    data = BytesIO(payload)

    def short():
        return U16.unpack(data.read(2))[0]

    def text():
        return data.read(short()).decode("ascii")

    palette = []
    for _ in range(short()):
        name = text()
        size = short()
        fields = {text(): text() for _ in range(size)}
        require(len(fields) == size, "duplicate block property")
        identity = name, tuple(sorted(fields.items()))
        palette.append((name, fields, identities.setdefault(identity, len(identities))))
    bits = (len(palette) - 1).bit_length()
    mask = (1 << bits) - 1
    shapes = []
    for _ in range(short()):
        size = short()
        offsets = [short() for _ in range(size)]
        packed = int.from_bytes(data.read((bits * size + 7) // 8), "little")
        shapes.append((offsets, [(packed >> (i * bits)) & mask for i in range(size)]))
    result = {}
    for _ in range(short()):
        origin = short()
        offsets, base = shapes[short()]
        ids = base.copy()
        for _ in range(short()):
            i, value = short(), short()
            ids[i] = value
        for offset, value in zip(offsets, ids):
            pos = origin + offset
            require(pos < 4096 and pos not in result, ("section position", pos))
            result[pos] = palette[value]
    require(not data.read(1), "extra section bytes")
    return result


def pos(obj):
    return obj["x"], obj["y"], obj["z"]


class Check:
    def __init__(self, reference, legacy=None, identities=None):
        self.ref, self.legacy = reference, legacy
        self.seen = bytearray(len(reference.ids))
        self.order = bytearray(len(reference.ids))
        self.sections = set()
        self.total = self.fields = self.reordered = 0
        self.identities = {} if identities is None else identities
        self.physical = array("I", [0]) * len(reference.ids) if identities is not None else None

    def section(self, section):
        key = pos(section["section"])
        require(section["partId"] == "main" and key not in self.sections, key)
        self.sections.add(key)
        sx, sy, sz = (v * 16 for v in key)
        blocks = decode(self.zip.read(section["blocks"]), self.identities)
        origins = json.loads(self.zip.read(section["origins"]))
        dictionary = origins["dictionary"]
        order = [span["start"] + j for span in section["cellOrder"] for j in range(span["count"])]
        require(len(blocks) == len(origins["cells"]) == len(order), key)
        ref = self.ref
        for origin in origins["cells"]:
            local = origin["position"]
            xyz = sx + (local & 15), sy + (local >> 8), sz + ((local >> 4) & 15)
            name, state, physical = blocks.pop(local)
            refs = origin["refs"]
            require(origin["owner"] == "" and 0 <= origin["ordinal"] < len(order), xyz)
            rank = order[origin["ordinal"]]
            require(0 <= rank < len(self.order) and not self.order[rank], ("ordinal", rank))
            self.order[rank] = 1
            slot = rank if self.legacy else dictionary[refs["block"]]["line"] - 4
            require(0 <= slot < len(self.seen) and not self.seen[slot], ("source slot", slot, xyz))
            self.seen[slot] = 1
            if xyz != (ref.x[slot], ref.y[slot], ref.z[slot]):
                raise ValueError(f"{xyz} does not belong to {SOURCE}:{ref.line[slot]}")
            mat = ref.palette[ref.ids[slot]]
            if name != mat.name or state != mat.full:
                raise ValueError(f"{xyz} expected {mat.name} {mat.full}, got {name} {state}")
            if self.physical is not None:
                self.physical[slot] = physical
            require(refs.keys() == mat.spans.keys(), ("explicit properties", xyz, refs, mat.spans))
            for key, (lo, hi, reason) in mat.spans.items():
                pointer = refs[key]
                require(0 <= pointer < len(dictionary), ("source index", xyz, key))
                src = dictionary[pointer]
                if (src["file"] != SOURCE or src["line"] != ref.line[slot]
                        or src["column"] != ref.column[slot] + lo
                        or src["start"] != ref.start[slot] + lo or src["end"] != ref.start[slot] + hi
                        or src["reason"] != reason or src["path"] != "" or src["chain"] != [""]):
                    raise ValueError(f"source {xyz} {key}: {src} expected {SOURCE}:{ref.line[slot]}:{ref.column[slot]+lo}")
            self.fields += len(refs) - 1
            self.reordered += int(slot != rank)
            self.total += 1

    def hook(self, obj):
        # Release each decoded section before the next one, including its cellOrder spans.
        if "cellOrder" in obj and "origins" in obj and "partId" in obj:
            self.section(obj)
            return None
        return obj

    def verify(self, path, profile_id):
        with ZipFile(path) as self.zip:
            with TextIOWrapper(self.zip.open("manifest.json"), encoding="utf-8") as stream:
                header = json.load(stream, object_hook=self.hook)
        ref = self.ref
        require(header["formatVersion"] == 2 and len(header["sections"]) == len(self.sections), "format/section index")
        require(self.total == header["cellCount"] == len(ref.ids) and all(self.seen) and all(self.order), self.total)
        require(all(header[k] == 0 for k in ("portCount", "entityCount", "blockEntityCount")), "unexpected extra objects")
        part, = header["parts"]
        require(part["id"] == "main" and part["dimension"] == "minecraft:overworld" and pos(part["anchor"]) == (0, 0, 0), part)
        require(list(pos(part["min"]) + pos(part["max"])) == ref.bounds, part)
        meta = header["metadata"]
        revision = self.legacy["semanticRevision"] if self.legacy else SEMANTICS
        require(meta["profileId"] == header["profileId"] == profile_id, "profileId")
        require(meta["semanticRevision"] == header["semanticRevision"] == revision, "semanticRevision")
        require(meta["entry"] == (self.legacy["entry"] if self.legacy else ENTRY), meta["entry"])
        require(meta["sourceRevisions"] == {SOURCE: ref.unit}, ("sourceRevisions", meta.get("sourceRevisions"), ref.unit))
        if self.legacy:
            require(header["candidateId"] == self.legacy["candidateId"], "candidateId")
        require(sorted(meta["unchecked"]) == ref.unchecked, ("unchecked", meta["unchecked"], ref.unchecked))
        pending = Counter()
        for check in meta["pendingChecks"]:
            require(check["part"] == "main", check)
            pending[check["block"], check["operation"], check["rule"], check["status"]] += check["count"]
        require(pending == ref.pending, ("pendingChecks", pending, ref.pending))
        return dict(candidateId=header["candidateId"], parentCandidateId=meta.get("parentCandidateId"),
                    designId=header["designId"], revision=meta["revision"],
                    unit=ref.unit, profileId=profile_id, semanticRevision=revision, cells=self.total,
                    checkedBlockSources=self.total, checkedPropertySources=self.fields, sections=len(self.sections),
                    changedCells=ref.changes, reorderedCells=self.reordered, unchecked=ref.unchecked,
                    pendingCount=pending.total())


def run(args):
    index = read_json(ORIGINAL / "index.json")
    profile = read_json(ORIGINAL / index["profile"])
    catalog, profile_id = profile["catalog"]["blocks"], profile["profileId"]
    with gzip.open(ORIGINAL / index["readback"], "rt", encoding="ascii") as stream:
        if args.original:
            totals = Counter()
            for part in index["parts"]:
                ref = Reference(catalog)
                ref.legacy(stream, part)
                check = Check(ref, dict(part, semanticRevision=index["semanticRevision"]))
                result = check.verify(ORIGINAL / part["blueprint"], profile_id)
                for key in ("cells", "sections", "checkedBlockSources", "checkedPropertySources", "pendingCount"):
                    totals[key] += result[key]
            require(not stream.readline() and totals["cells"] == index["cells"], "original readback")
            return dict(originals=len(index["parts"]), **totals)
        ref = Reference(catalog)
        info = REPORT if REPORT.is_file() else Path(__file__).with_name("input.json")
        edit = read_json(info)["edit"] if args.edited else None
        if args.input:
            with (PROJECT / SOURCE).open("r", encoding="ascii", newline="") as src:
                ref.merged(stream, index, edit, src)
            require((PROJECT / "profile.json").read_bytes() == (ORIGINAL / index["profile"]).read_bytes(), "profile changed")
            return dict(unit=ref.unit, cells=len(ref.ids), changedCells=ref.changes, bounds=ref.bounds,
                        pendingCount=ref.pending.total(), unchecked=ref.unchecked)
        ref.merged(stream, index, edit, None)
    identities = {} if args.cold else None
    primary = Check(ref, identities=identities)
    result = primary.verify(args.archive, profile_id)
    if args.cold:
        control = Check(ref, identities=identities)
        cold = control.verify(args.cold, profile_id)
        require(result["candidateId"] != cold["candidateId"], "same candidate used twice")
        require(not cold["parentCandidateId"], "cold control has a parent")
        # Both slots were located by the actual XYZ and checked against the same source coordinate.
        require(primary.physical == control.physical, "per-coordinate difference from independent full build")
        for key in ("designId", "revision", "unit", "profileId", "semanticRevision", "cells", "sections",
                    "unchecked", "pendingCount", "checkedBlockSources", "checkedPropertySources"):
            require(result[key] == cold[key], (key, result[key], cold[key]))
        result["coldCandidateId"] = cold["candidateId"]
        result["equalToCold"] = len(primary.physical)
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", nargs="?", type=Path)
    parser.add_argument("--cold", type=Path, help="independent full build of the same input")
    parser.add_argument("--edited", action="store_true", help="expect the single edit recorded during preparation")
    parser.add_argument("--input", action="store_true", help="check the prepared source and profile on disk")
    parser.add_argument("--original", action="store_true", help="check all original v1.3 part archives")
    args = parser.parse_args()
    if sum(map(bool, (args.archive, args.input, args.original))) != 1 or (args.cold and not args.archive) or (args.original and args.edited):
        parser.error("choose an archive, --input, or --original")
    print(json.dumps(run(args), ensure_ascii=False, indent=2))
