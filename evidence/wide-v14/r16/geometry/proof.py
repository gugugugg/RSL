"""Check four R16 images and a second build of the Fibonacci program in one read-only pass.

    python -X utf8 proof.py SAMPLE HANDSHAKE FIB BLIND INCREMENTAL --out result.json
"""
import argparse
from collections import Counter
import json
from pathlib import Path
import sys

sys.dont_write_bytecode = True
from physical import inspect
from geometry import ROOT, reference, require, verify

HERE = Path(__file__).resolve().parent
LABELS = ("sample", "handshake", "fib", "blind", "incremental")


def full_rom():
    """Count both decoder branches and the return path through a fully populated board."""
    board, _ = reference.build([65535] * 256)
    low, high = Counter(), Counter()

    def relays(path):
        return sum(board[p].startswith("minecraft:repeater") for p in path)

    for a in range(256):
        for bit in range(16):
            u, v, z = reference.slot(a, bit)
            require(board[u, v, z] == reference.CODE, ("unpopulated slot", a, bit))
            x, y = u - 1, v + 3
            level = y // 8
            # Code torch, data lane, page tap, vertical turns, panel diode.
            back = 1 + relays((t, y-4, z) for t in range(12, u+1)) + abs(level)
            back += relays([(7, y, z), (0, 0, z)])
            line = relays((x, y-2, t) for t in range(45, z+1))
            for i in range(4):
                tap = i*6 + (1 if (a >> i) & 1 else 4)
                require(board[x, -5, tap] == reference.TAP, ("row decoder", a, i))
                bus = relays((t, -4, tap-1) for t in range(10, x+1))
                row = relays((x, -6, t) for t in range(tap, 38))
                # Input diode, selected rail, match torch, row turns and z=43 diode.
                low[2*(3 + bus + row + abs(level+1) + 1 + line + back)] += 1
            for i in range(4, 8):
                tap = i*6 - (1 if (a >> i) & 1 else 4)
                require(board[11, y-1, tap] == reference.NORTH_TAP, ("page decoder", a, i))
                page = relays((11, y-2, t) for t in range(tap, 43))
                bus = relays((t, y, 44) for t in range(11, x+1))
                # Input diode, selected rail, match torch, page and word torches.
                high[2*(5 + abs(level) + page + bus + line + back)] += 1
    require(max(low) <= reference.SETTLE_GT and max(high) <= reference.SETTLE_GT, "ROM budget exceeded")
    return dict(paths=low.total()+high.total(), lowMaxGt=max(low), highMaxGt=max(high),
                budgetGt=reference.SETTLE_GT, marginGt=reference.SETTLE_GT-max(max(low), max(high)))


def summarize(layout, boards):
    cases = layout["cases"]
    images = json.loads((HERE / "expected.json").read_bytes())
    expected = {k: [int(w, 16) for w in v.split()] for k, v in images.items()}
    expected["fib"] = expected["incremental"] = reference.read_hex(ROOT / "六台机器/硬件工具/programs/fib.hex")
    stable = {}
    checked = {}
    words = {}
    for name in LABELS:
        case, board = cases[name], boards[name]
        require(case["candidateId"] == board["candidateId"], ("different candidates", name))
        words[name] = [int(w, 16) for w in case["imageHex"].split()]
        require(words[name] == expected[name] + [0]*(256-len(expected[name])), ("incorrect program", name))
        require(board["timingModelMatches"] == dict(PUBLIC=True, IMPLEMENTATION=True, ACCEPTANCE=True),
                ("missing or mismatched timing binding", name))
        shared = {k: v for k, v in board.items() if k not in ("support", "supportTotal", "candidateId")}
        require(not stable or shared == stable, ("different physical timing or routing", name))
        stable = shared
        item = {k: case[k] for k in ("candidateId", "designId", "cells", "ones", "zeroes")}
        item["supportContacts"] = board["supportTotal"]
        item["changedFromSample"] = case.get("differenceFromFirst", {}).get("changedSlots", 0)
        if "incremental" in case:
            parent = next(k for k in checked if checked[k]["candidateId"] == case["incremental"]["parentCandidateId"])
            add = sum((b & ~a).bit_count() for a, b in zip(words[parent], words[name]))
            remove = sum((a & ~b).bit_count() for a, b in zip(words[parent], words[name]))
            item.update(parent=parent, added=add, removed=remove, changedFromParent=add+remove,
                        cellsReused=case["incremental"]["reusedCells"])
        checked[name] = item
    require(checked["incremental"].get("parent") == "handshake", "expected handshake as incremental parent")
    require("incremental" not in cases["fib"] and words["incremental"] == words["fib"], "cold comparison")
    first = cases["sample"]
    common = {k: first[k] for k in ("compilerBuild", "profileId", "source", "sourceRevision", "origin", "ports",
                                   "fixedRomCells", "nonSlotCells", "checkedSlots", "contractAddresses", "romPins",
                                   "clockDelayGt", "clockSkewGt", "warmupGt", "timingGt", "estimatedRequiredGt")}
    return dict(scope=layout["checked"], sameNonSlotBlocksAndStates=layout["sameNonSlotBlocksAndStates"],
                sameRoutingTimingAndPins=layout["sameRoutingTimingAndPins"], common=common,
                grid=stable, fullROM=full_rom(), cases=checked,
                identicalFibCells=cases["fib"]["cells"])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    for label in LABELS:
        parser.add_argument(label, type=Path)
    parser.add_argument("--out", type=Path)
    args = parser.parse_args()
    files = {label: getattr(args, label) for label in LABELS}
    layout = verify(argparse.Namespace(candidates=[f"{k}={v}" for k, v in files.items()], expect=[]))
    boards = {name: inspect(path) for name, path in files.items()}
    text = json.dumps(summarize(layout, boards), ensure_ascii=False, indent=2)
    if args.out:
        args.out.write_text(text + "\n", encoding="utf-8")
    else:
        print(text)
