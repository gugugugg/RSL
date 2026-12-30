"""Read the four CLI replies, the full W3 blueprint and the H4 logic preview."""
from pathlib import Path
import json
import sys


def load(name):
    return json.loads((Path(sys.argv[1]) / (name + ".json")).read_bytes())


def position(obj):
    return tuple(obj["pos"][axis] for axis in "xyz")


def inspect_bend(blueprint):
    # Reconstruct the dust path from the cells without using the router's walk.
    cells = {position(c): c for c in blueprint["cells"]}
    assert len(cells) == len(blueprint["cells"])
    blocks = {p: c["block"].removeprefix("minecraft:") for p, c in cells.items()}
    for x, z in ((12, -17), (11, -18)):
        for y in range(3, 9):
            assert blocks[x, y, z] == "stone" and cells[x, y, z]["owner"] == "posts"
    for (x, y, z), block in blocks.items():
        if block in ("redstone_wire", "repeater"):
            assert blocks[x, y - 1, z] == "stone"
    delay = 0
    for p, facing in [((12, 4, z), "south") for z in (-12, -13)] + [
            ((x, 6, -20), "east") for x in (7, 6)]:
        assert blocks[p] == "repeater"
        state = cells[p]["state"]
        assert state["facing"] == facing and state["delay"] == "1"
        delay += 2 * int(state["delay"])
    for p in ((12, 4, -11), (5, 6, -20), (12, 4, -14), (8, 6, -20)):
        assert blocks[p] == "redstone_wire"
    path = [(12, 4, -14)]
    dust = {p for p, b in blocks.items() if b == "redstone_wire"}
    dust.difference_update({path[0], (12, 4, -11), (5, 6, -20)})
    while dust:
        x, y, z = path[-1]
        adjacent = [(a, b, c) for a, b, c in dust
                    if abs(a - x) + abs(c - z) == 1 and abs(b - y) <= 1]
        assert len(adjacent) == 1, (path[-1], adjacent)
        a, b, c = adjacent[0]
        if y < b:
            assert (x, y + 1, z) not in cells
        elif b < y:
            assert (a, b + 1, c) not in cells
        path.append(adjacent[0])
        dust.remove(adjacent[0])
    assert path[1] == (12, 4, -15)
    assert path[-2:] == [(9, 6, -20), (8, 6, -20)]
    power = 15 - (len(path) - 1)
    timing = blueprint["metadata"]["layout"]["timing"]
    assert power == timing["land.src"]["power"] > 0
    assert delay == timing["start->finish"]["gt"] <= 12
    return dict(dustPath=path, receiverPower=power, estimatedGt=delay)


def preview(trace):
    rows = [{k: edge[k] for k in ("edgeIndex", "requestedGt", "inputs", "outputs")}
            for edge in trace["edges"]]
    assert [r["edgeIndex"] for r in rows if r["outputs"]["commit"]] == [2, *range(6, 14), 17]
    assert [r["edgeIndex"] for r in rows if r["outputs"]["ack"]] == [2, 6, 17]
    assert [(v["port"], v["portData"]) for v in (r["outputs"] for r in rows)
            if v["portWrite"]] == [(3, 63403), (0, 63403), (0, 63403)]
    summary = {k: trace[k] for k in ("jobId", "revision", "modelId", "test",
               "complete", "match", "mismatch", "unresolved", "unreached", "trialSummary")}
    return dict(**summary, coverage=trace["coverage"]["logic"], edges=rows)


cases = {}
for key in ("full", "short", "collide", "cut"):
    raw = load(key + "-compile")
    cases[key] = {k: raw[k] for k in ("jobId", "revision", "candidateId", "status", "message",
                  "unfinished", "budget", "counts", "cells", "unchecked") if k in raw}
readback = load("read")
assert cases["full"]["candidateId"] == readback["candidateId"]
cases["full"].update(inspect_bend(readback))
print(json.dumps({"W3": cases, "H4": preview(load("h4-preview"))}, indent=2))
