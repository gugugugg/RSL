"""Prepare or edit a single-machine U6 project without compiling it."""
import argparse
from collections import Counter
from functools import cache
import gzip
from itertools import product
import json
from pathlib import Path
import re
import shutil

REPO = Path(__file__).resolve().parents[3]
ORIGINAL = REPO / "六台机器/U6-通用红石计算机/RSL"
WORK = REPO / ".lab/wide14/million"
PROJECT = WORK / "project"
REPORT = WORK / "input.json"
SOURCE = "src/layout.rsl"
SEMANTICS = "rsl-1.0-draft.4"
MODULE = "bench.physical"
ENTRY = MODULE + ".Unified"
HEADER = f"module {MODULE}\n\nmachine Unified {{\n"
GRAY, BLUE = ("minecraft:light_" + color + "_concrete" for color in ("gray", "blue"))


def require(ok, message):
    if not ok:
        raise ValueError(message)


def read_json(file):
    return json.loads(file.read_text(encoding="utf-8"))


@cache
def block(expression):
    if expression.startswith("mc."):
        name = "minecraft:" + expression[3:]
        expression = f'block("{name}")'
    match = re.fullmatch(r'block\("(minecraft:\w+)"((?:, \w+ = "\w+")*)\)', expression)
    require(match, expression)
    name, fields = match.groups()
    explicit = re.findall(r', (\w+) = "(\w+)"', fields)
    require(len(dict(explicit)) == len(explicit), expression)
    suffix = "[" + ",".join(k + "=" + v for k, v in explicit) + "]" if explicit else ""
    return name + suffix, expression


@cache
def axis(text):
    lo, _, hi = text.partition("..=")
    return range(int(lo), int(hi or lo) + 1)


def rows(path, entry):
    module, name = entry.rsplit(".", 1)
    with path.open(encoding="ascii") as src:
        require(src.readline().strip() == f"module {module}", path)
        require(not src.readline().strip() and src.readline().strip() == f"machine {name} {{", path)
        for line_no, line in enumerate(src, 4):
            if line.strip() == "}":
                require(not src.read().strip(), path)
                return
            location, sep, expression = line.strip().partition("] = ")
            require(sep and location.startswith("self["), (path, line_no, line))
            xs, ys, zs = map(axis, location[5:].split(", "))
            raw, rhs = block(expression)
            for y, z, x in product(ys, zs, xs):
                yield x, y, z, raw, rhs, line_no
    raise ValueError(f"missing closing brace in {path}")


def prepare():
    index = read_json(ORIGINAL / "index.json")
    profile = read_json(ORIGINAL / index["profile"])
    catalog = profile["catalog"]["blocks"]
    require({k for k, v in catalog[GRAY].items() if v != catalog[BLUE][k]} == {"item"}, "concrete profile")
    PROJECT.mkdir(parents=True, exist_ok=True)
    target = PROJECT / SOURCE
    if target.exists():
        raise FileExistsError(f"{target} already exists. Use restore to reverse an edit.")
    target.parent.mkdir(exist_ok=True)
    shape, counts, parts, unchecked = {}, Counter(), [], set()
    n = negative = inputs = 0
    edit = None
    with gzip.open(ORIGINAL / index["readback"], "rt", encoding="ascii") as reference, \
            target.with_suffix(".tmp").open("w", encoding="ascii", newline="\n") as out:
        out.write(HEADER)
        for part in index["parts"]:
            source = ORIGINAL / part["project"] / SOURCE
            require(part["profileId"] == profile["profileId"], part["id"])
            unchecked.update(part["unchecked"])
            start, prev_line = n, None
            for x, y, z, raw, rhs, old_line in rows(source, part["entry"]):
                if old_line != prev_line:
                    inputs += 1
                    prev_line = old_line
                want = f"{x} {y} {z} {raw}\n"
                actual = reference.readline()
                if actual != want:
                    raise ValueError(f"{source}:{old_line}, row {n+1}: {want!r} != {actual!r}")
                key = x // 16, y // 16, z // 16
                bit = 1 << ((x & 15) | (z & 15) << 4 | (y & 15) << 8)
                before = shape.get(key, 0)
                if before & bit:
                    raise ValueError(f"duplicate coordinate {(x, y, z)}")
                shape[key] = before | bit
                counts[raw] += 1
                negative += int(x < 0 or y < 0 or z < 0)
                if edit is None and n >= index["cells"] // 2 and raw == GRAY:
                    edit = dict(pos=[x, y, z], line=n+4, offset=out.tell(), before=GRAY, after=BLUE,
                                original=part["project"] + "/" + SOURCE, originalLine=old_line)
                out.write(f"    self[{x}, {y}, {z}] = {rhs}\n")
                n += 1
            require(n - start == part["cells"], part["id"])
            parts.append(dict(id=part["id"], startLine=start+4, endLine=n+3, cells=n-start))
        out.write("}\n")
        require(not reference.readline() and n == index["cells"] and edit, "reference length")
    temp = target.with_suffix(".tmp")
    temp.rename(target)
    lock = read_json(ORIGINAL / index["parts"][0]["project"] / "rsl.lock")
    lock["semanticRevision"] = SEMANTICS
    (PROJECT / "rsl.lock").write_text(json.dumps(lock, indent=2) + "\n", encoding="ascii", newline="\n")
    (PROJECT / "rsl.toml").write_text(f'''[project]
name = "{MODULE}"
version = "0.1.0"
language = "1.0"
semanticRevision = "{SEMANTICS}"
entry = "{ENTRY}"

[target]
minecraft = "{lock["minecraft"]}"
loader = "{lock["loader"]}"
profile = "profile.json"

[dependencies]
''', encoding="ascii", newline="\n")
    shutil.copyfile(ORIGINAL / index["profile"], PROJECT / "profile.json")
    result = dict(entry=ENTRY, source=SOURCE, sourceBytes=target.stat().st_size, semanticRevision=SEMANTICS,
                  profileId=profile["profileId"], originalProjects=len(parts), originalStatements=inputs,
                  cells=n, checkedReferenceRows=n, negativeCoordinates=negative, bounds=index["bounds"],
                  sections=len(shape), largestSection=max(bits.bit_count() for bits in shape.values()),
                  states=len(counts), unchecked=sorted(unchecked), edit=edit)
    REPORT.write_text(json.dumps(dict(result, counts=counts, parts=parts), indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result, ensure_ascii=False, indent=2))


def change(stream, edit, forward):
    prefix = "    self[{}, {}, {}] = ".format(*edit["pos"])
    old, new = ((prefix + f'block("{edit[k]}")\n').encode("ascii") for k in ("before", "after"))
    if not forward:
        old, new = new, old
    stream.seek(edit["offset"])
    require(len(old) == len(new) and stream.readline() == old, "wrong source version at edit")
    stream.seek(edit["offset"])
    stream.write(new)
    stream.seek(edit["offset"])
    require(stream.readline() == new, "edit not persisted")
    print(f'{SOURCE}:{edit["line"]} {old.decode().strip()} -> {new.decode().strip()}')


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["prepare", "edit", "restore"])
    action = parser.parse_args().action
    if action == "prepare":
        prepare()
    else:
        with (PROJECT / SOURCE).open("r+b") as source:
            change(source, read_json(REPORT)["edit"], action == "edit")
