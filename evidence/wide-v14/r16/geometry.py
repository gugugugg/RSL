"""Check pre-installation R16 blueprints, with the first image as the physical reference.

    python -X utf8 geometry.py sample=out.json
    python -X utf8 geometry.py sample=a/out.json fib=b/candidate.rsbp --expect fib=fib.hex --out report.json

Run from this repository. The section decoder and the original U4/U6 board generator
are independent of the Java compiler. Optional .hex files have one word per line.
"""
import argparse
from array import array
from collections import Counter, defaultdict
import json
from pathlib import Path
import sys
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[3]
WIDE = ROOT / "evidence/wide-v14"
sys.dont_write_bytecode = True
sys.path[:0] = [str(WIDE), str(WIDE / "million"), str(ROOT / "六台机器/硬件工具/rom")]
from million.verify import decode, pos
import program_rom as reference


def require(ok, detail):
    if not ok:
        raise ValueError(detail)


def physical(token):
    name, _, fields = token.partition("[")
    defaults = {
        "minecraft:redstone_wire": dict(power="0", north="none", south="none", east="none", west="none"),
        "minecraft:redstone_wall_torch": dict(lit="true"),
        "minecraft:repeater": dict(delay="1", powered="false", locked="false"),
    }
    state = defaults.get(name, {})
    if fields:
        state.update(field.split("=") for field in fields[:-1].split(","))
    return name, state


def locate(x, y, z):
    return (x // 16, y // 16, z // 16), ((y & 15) << 8) | ((z & 15) << 4) | (x & 15)


def show_difference(key, packed, cells, identities):
    before = {v & 4095: v >> 12 for v in array("I", packed)}
    after = {k: cell[2] for k, cell in cells.items()}
    k = min(k for k in before.keys() | after.keys() if before.get(k) != after.get(k))
    x, y, z = key
    xyz = x*16 + (k & 15), y*16 + (k >> 8), z*16 + ((k >> 4) & 15)
    palette = {i: state for state, i in identities.items()}
    raise ValueError(("changed non-slot cell", xyz, palette.get(before.get(k)), palette.get(after.get(k))))


def section_header(obj):
    # Discard the potentially long emission-order lists as each section is decoded.
    if "cellOrder" in obj and "partId" in obj and "origins" in obj:
        require(obj["partId"] == "main" and not obj["entities"] and not obj["blockEntities"], obj["section"])
        return pos(obj["section"]), obj["blocks"], obj["origins"], obj["ports"]
    return obj


def check_read(rom, logic, contract, words):
    """Evaluate the address-only NAND cone for all 256 PCs in parallel, one bit per PC."""
    symbols = {s["name"]: s["words"] for s in logic["origins"]["symbols"]}
    require(symbols["pcState"][0]["nodes"] == rom["address"], "address pins are not PC bits in order")
    require(symbols["instr"][0]["nodes"] == rom["data"], "instruction data pin order")
    require([(w["word"], w["width"], int(w["folded"])) for w in symbols["image"]]
            == [(i, 16, word) for i, word in enumerate(words)], "folded image")
    gates = contract.pop("gates")
    mask = (1 << 256) - 1
    values = {0: 0, 1: mask}
    require([g["name"] for g in gates[:2]] == ["0", "1"], "logic constants")
    for bit, index in enumerate(rom["address"]):
        require(gates[index]["kind"] == "register", ("address", bit))
        values[index] = sum(((a >> bit) & 1) << a for a in range(256))
    for i, gate in enumerate(gates):
        if gate["kind"] == "nand" and gate["a"] in values and gate["b"] in values:
            values[i] = mask ^ (values[gate["a"]] & values[gate["b"]])
    reads = {n["id"]: n for n in logic["nodes"] if n["op"] == "rom.read"}
    require(len(rom["address"]) == len(set(rom["address"])) == 8 and
            len(rom["data"]) == len(reads) == 16 and set(rom["data"]) == reads.keys(), "read bus width")
    x, y, z = rom["origin"]
    for bit, index in enumerate(rom["data"]):
        node = reads[index]
        require(node["in"] == rom["address"] and (node["busX"], node["busY"], node["firstZ"])
                == (x - 1, y, z + 48 + 6 * bit), ("data pin", bit))
        column = sum(((word >> bit) & 1) << a for a, word in enumerate(words))
        require(values.get(index) == column, ("NAND truth table differs from program", bit))


def ports_and_probes(archive, sections, logic, contract, expected_count):
    ports = {}
    probes = defaultdict(dict)

    def probe(x, y, z, state):
        key, k = locate(x, y, z)
        require(k not in probes[key], ("overlapping probes", x, y, z))
        probes[key][k] = state

    wire = physical(reference.WIRE)
    for key, _, _, group in sections:
        if not group:
            continue
        for port in json.loads(archive.read(group["file"])):
            name = port["name"]
            x, y, z = pos(port["pos"])
            require(port["part"] == "main" and locate(x, y, z)[0] == key and name not in ports, ("port", name))
            ports[name] = {k: v for k, v in port.items() if v is not None}
            probe(x, y, z, wire)
            if port["direction"] == "output":
                probe(x, y - 1, z, ("minecraft:redstone_lamp", {"lit": "false"}))
    require(len(ports) == expected_count == 135 and logic["outputLampBelow"], "external pin count / lamps")
    names = {p["direction"]: set() for p in ports.values()}
    for name, port in ports.items():
        names[port["direction"]].add(port["owner"] + "." + name)
    require(names == {"input": set(contract["inputs"]) | {contract["clock"]},
                      "output": set(contract["outputs"])}, "pins differ from logic contract")
    for register in logic["registers"]:
        probe(*register["storage"], ("minecraft:waxed_copper_bulb",
                                    dict(lit=str(register["initial"]).lower(), powered="false")))
    x, y, z = logic["roms"][0]["origin"]
    for i in range(24):
        probe(x - 1, y, z + i * 6, wire)
    return ports, probes


def check_board(archive, sections, logic, probes, identities, baseline):
    rom, = logic["roms"]
    ox, oy, oz = rom["origin"]
    fixed, pins = reference.build([])
    require(len(pins) == 24 and all(pins[f"a{i}" if i < 8 else f"d{i-8}"] == (0, 0, 6*i)
                                    for i in range(24)), "reference pin layout")
    states = {token: physical(token) for token in set(fixed.values())}
    slots = defaultdict(dict)
    for i, location in enumerate(rom["slots"]):
        a, bit = divmod(i, 16)
        p = reference.slot(a, bit, rom["origin"])
        key, k = locate(*p)
        require(tuple(location) == p and k not in slots[key], ("slot", a, bit, location, p))
        slots[key][k] = a, bit

    total_fixed = 0
    actual = [0] * 256
    torch = physical(reference.CODE)
    counts = Counter()
    seen = set()
    first = not baseline
    for key, blocks, origins, _ in sections:
        require(key not in seen, ("duplicate section", key))
        seen.add(key)
        cells = decode(archive.read(blocks), identities) if blocks else {}
        counts.update(cell[0] for cell in cells.values())
        for k, state in probes.pop(key, {}).items():
            require(k in cells and cells[k][:2] == state, ("pin, lamp or storage", key, k, state, cells.get(k)))
        # Only a metadata slot independently confirmed by the original layout can be excluded.
        slot_cells = slots.pop(key, {})
        if slot_cells:
            sources = json.loads(archive.read(origins))
            refs = {c["position"]: c["refs"]["block"] for c in sources["cells"]}
            for k, (a, bit) in slot_cells.items():
                cell = cells.pop(k, None)
                require((cell is not None) == bool(rom["words"][a] & (1 << bit)),
                        ("slot occupancy", a, bit, rom["slots"][a*16 + bit], cell))
                if cell is None:
                    continue
                require(cell[:2] == torch, ("invalid slot occupant", a, bit, cell))
                src = sources["dictionary"][refs[k]]
                path = f'{logic["instance"]}.{rom["name"]}[{a}][{bit}]'
                require(src["reason"] == "logic.rom.slot" and src["path"] == path, ("slot source", a, bit, src))
                actual[a] |= 1 << bit

        dx, dy, dz = key[0]*16 - ox, key[1]*16 - oy, key[2]*16 - oz
        if -15 <= dx <= 60 and -84 <= dy <= 56 and -15 <= dz <= 152:
            for k, cell in cells.items():
                x, y, z = dx + (k & 15), dy + (k >> 8), dz + ((k >> 4) & 15)
                if 0 <= x <= 60 and -69 <= y <= 56 and 0 <= z <= 152:
                    token = fixed.get((x, y, z))
                    require(token and cell[:2] == states[token], ("ROM fixed cell", x, y, z, token, cell))
                    total_fixed += 1

        # Shared identities intern the complete material and sorted state, never a hash.
        # Ordering by local coordinate ignores emission order and palette numbering.
        packed = array("I", (cells[k][2] << 12 | k for k in sorted(cells))).tobytes()
        if first:
            if packed:
                baseline[key] = packed
        elif baseline.get(key, b"") != packed:
            show_difference(key, baseline.get(key, b""), cells, identities)
    require(not probes and not slots and total_fixed == len(fixed), "missing pins, slots or fixed ROM cells")
    if not baseline.keys() <= seen:
        missing = min(baseline.keys() - seen)
        show_difference(missing, baseline[missing], {}, identities)
    for a, word in enumerate(actual):
        require(word == rom["words"][a], ("physical ROM mismatch", a, hex(word), hex(rom["words"][a])))
    return counts, actual, total_fixed


def inspect(path, expected, identities, baseline):
    report = None
    if path.suffix.lower() == ".json":
        report = json.loads(path.read_bytes())
        path = Path(report["blueprint"])
    with ZipFile(path) as archive:
        m = json.loads(archive.read("manifest.json"), object_hook=section_header)
        part, = m["parts"]
        require(m["formatVersion"] == 2 and part["id"] == "main" and
                m["entityCount"] == m["blockEntityCount"] == 0, "expected a single R16 block assembly")
        meta = m["metadata"]
        logic = meta["logic"]
        template, = meta["logicTemplates"]
        require(template == logic, "logic template and blueprint metadata disagree")
        contract, = meta["logicContracts"]
        rom, = logic["roms"]
        require((rom["depth"], rom["width"], rom["slotOrder"], len(rom["slots"]), rom["accessGt"])
                == (256, 16, "address,lsb-first", 4096, reference.SETTLE_GT), "ROM description")
        require(meta["parameters"] == meta["generation"]["parameters"], "generation parameters")
        words = [int(v["value"]) for v in meta["parameters"]["image"] if v["type"] == "Bits<16>"]
        require(len(words) == 256 and words == rom["words"] and all(0 <= w <= 65535 for w in words), "ROM words")
        if expected:
            external = reference.read_hex(expected)
            require(words == external + [0] * (256 - len(external)), ("external image", expected))
        for item in meta["traceData"]["instances"]:
            require(item["parameters"]["image"] == [dict(width=16, value=w) for w in words], "instance image")
        check_read(rom, logic, contract, words)
        require(contract["windowGt"] == logic["timingGt"] and
                all(logic["timingGt"][k] >= v for k, v in logic["estimatedRequiredGt"].items()), "timing")
        ports, probes = ports_and_probes(archive, m["sections"], logic, contract, m["portCount"])
        counts, actual, fixed = check_board(archive, m["sections"], logic, probes, identities, baseline)
        require(counts.total() == m["cellCount"], "block count")
        if report:
            require(all(report[k] == m[k] for k in ("candidateId", "profileId", "designId", "parts")),
                    "compile output identifies a different blueprint")
            require(report["parameters"] == meta["parameters"] and counts == report["counts"]
                    and counts.total() == report["cells"] and len(report["ports"]) == len(ports)
                    and {p["name"]: p for p in report["ports"]} == ports, "compile output and blueprint disagree")
            require(report.get("incremental") == meta.get("incremental"), "incremental report mismatch")

    ones = sum(w.bit_count() for w in actual)
    source = rom["source"]["file"]
    implementation, = meta["implementations"]
    result = dict(archive=str(path), candidateId=m["candidateId"], designId=m["designId"], revision=meta["revision"],
                  source=source, sourceRevision=meta["sourceRevisions"][source], profileId=m["profileId"],
                  test=meta["tests"], compilerBuild=meta["compilerBuild"], sections=len(m["sections"]),
                  cells=counts.total(), nonSlotCells=counts.total()-ones, fixedRomCells=fixed, origin=rom["origin"],
                  checkedSlots=4096, ones=ones, zeroes=4096-ones, romPins=24, contractAddresses=256,
                  accessGt=rom["accessGt"], ports=len(ports), outputLamps=len(contract["outputs"]),
                  storage=len(logic["registers"]), nodes=len(logic["nodes"]), timingGt=logic["timingGt"],
                  estimatedRequiredGt=logic["estimatedRequiredGt"], clockDelayGt=logic["clockDelayGt"],
                  clockSkewGt=logic["clockSkewGt"], warmupGt=logic["warmupGt"],
                  expectedHex=str(expected) if expected else None, imageHex=" ".join(f"{w:04X}" for w in actual))
    if "incremental" in meta:
        inc = meta["incremental"]
        require(meta["parentCandidateId"] == inc["parentCandidateId"], "parent candidate mismatch")
        result["incremental"] = {k: inc[k] for k in ("parentCandidateId", "reusedCells", "rebuiltCells", "grids")}
    # The expanded NAND truth table and folded constants are image-dependent.
    # Everything routed, including individual register and node times, stays fixed.
    logic.pop("origins")
    rom.pop("words")
    for item in (logic, implementation):
        alt, = item["alternatives"]
        require(alt.pop("cells") == counts.total(), "implementation size")
    same = dict(sourceRevision=result["sourceRevision"], profile=m["profileId"], parts=m["parts"],
                compiler=meta["compilerBuild"], entry=meta["entry"], selection=implementation,
                binding=meta["partBindings"], ports=ports, contract=contract,
                times={k: v for k, v in meta["parameters"].items() if k != "image"},
                nonSlotCells=result["nonSlotCells"], **logic)
    return result, actual, same


def verify(args):
    identities, baseline, cases = {}, {}, {}
    expected = dict(pair.split("=", 1) for pair in args.expect)
    for item in args.candidates:
        label, sep, raw = item.partition("=")
        path = Path(raw if sep else item)
        if not sep:
            label = str(path)
        require(label not in cases, ("duplicate case", label))
        external = Path(expected.pop(label)) if label in expected else None
        result, words, same = inspect(path, external, identities, baseline)
        if not cases:
            first, reference_words, stable = label, words, same
        else:
            require(stable.keys() == same.keys(), "metadata fields changed")
            for key in stable:
                require(same[key] == stable[key], (label, "changed fixed metadata", key))
            changes = reference.patch(words, reference_words, result["origin"])
            masks = {i: f"{a ^ b:04X}" for i, (a, b) in enumerate(zip(reference_words, words)) if a != b}
            added = sum(v == reference.CODE for v in changes.values())
            result["differenceFromFirst"] = dict(changedSlots=len(changes), added=added, removed=len(changes)-added,
                                                 changedNonSlotCells=0, xorByAddress=masks)
        cases[label] = result
    require(not expected, ("unknown image labels", list(expected)))
    return dict(reference=first, checked="pre-installation RSBP v2", cases=cases,
                sameNonSlotBlocksAndStates=True if len(cases) > 1 else None,
                sameRoutingTimingAndPins=True if len(cases) > 1 else None)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("candidates", nargs="+", metavar="[LABEL=]OUT.JSON|CANDIDATE.RSBP")
    parser.add_argument("--expect", action="append", default=[], metavar="LABEL=FILE.hex")
    parser.add_argument("--out", type=Path)
    args = parser.parse_intermixed_args()
    text = json.dumps(verify(args), ensure_ascii=False, indent=2)
    if args.out:
        args.out.write_text(text + "\n", encoding="utf-8")
    else:
        print(text)
