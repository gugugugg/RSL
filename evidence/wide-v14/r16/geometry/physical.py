"""Read R16 compile responses and reconstruct support contacts and grid paths from their RSBP blocks.

    python -X utf8 physical.py sample=out.json fib=compile.json --out physical.json
"""
import argparse
from collections import Counter, defaultdict, deque
import json
from pathlib import Path
import sys
from zipfile import ZipFile

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from geometry import decode, locate, pos, require, section_header

DIRECTION = {"west": (-1, 0), "east": (1, 0), "north": (0, -1), "south": (0, 1)}
DUST, RELAY, TORCH = "redstone_wire", "repeater", "redstone_wall_torch"
FLOOR = {DUST, RELAY, "comparator"}
EMPTY = bytes(4096)


def solid(kind):
    return kind and (kind.endswith("_concrete") or kind in ("stone", "redstone_lamp", "sea_lantern"))


class Board:
    def __init__(self, path):
        response = json.loads(path.read_bytes())
        self.sections, self.ports, palette = {}, {}, {}
        with ZipFile(response["blueprint"]) as archive:
            header = json.loads(archive.read("manifest.json"), object_hook=section_header)
            for key, blocks, _, port in header["sections"]:
                require(key not in self.sections, ("duplicate section", key))
                cells = decode(archive.read(blocks), palette) if blocks else {}
                data = bytearray(4096)
                for k, (_, _, index) in cells.items():
                    data[k] = index + 1
                self.sections[key] = data
                if port:
                    for p in json.loads(archive.read(port["file"])):
                        self.ports[p["name"]] = pos(p["pos"])
        self.palette = [(None, {})] + [(n.removeprefix("minecraft:"), dict(fields)) for n, fields in palette]
        self.candidate = header["candidateId"]
        require(self.candidate == response["candidateId"], "candidate mismatch")
        meta = header["metadata"]
        self.logic = meta["logic"]
        self.pending = meta["pendingChecks"]
        model, = meta["logicContracts"]
        timing = [v for v in response["effectiveObligations"] if v["operation"] == "timing"]
        self.models = {v["scope"]: v.get("model") == model for v in timing}
        self.rom, = self.logic["roms"]
        self.x0, self.y0, self.z0 = self.rom["origin"]
        self.conductors = self.terminals = 0

    def at(self, x, y, z):
        key, k = locate(x, y, z)
        return self.palette[self.sections.get(key, EMPTY)[k]]

    def supports(self):
        counts = Counter()
        for key, data in self.sections.items():
            x, y, z = (16*v for v in key)
            for k, index in enumerate(data):
                if not index:
                    continue
                kind, state = self.palette[index]
                if kind not in FLOOR and kind != TORCH:
                    continue
                u, v, w = x + (k & 15), y + (k >> 8), z + (k >> 4 & 15)
                if kind == TORCH:
                    dx, dz = DIRECTION[state["facing"]]
                    base = self.at(u - dx, v, w - dz)[0]
                else:
                    base = self.at(u, v - 1, w)[0]
                require(solid(base), ("unsupported", kind, (u, v, w), state, base))
                counts[kind] += 1
                if u < self.x0 and w >= 0:
                    self.conductors += kind in (DUST, RELAY)
                    self.terminals += kind == TORCH
        reported = {v["block"].removeprefix("minecraft:"): v["count"]
                    for v in self.pending if v["operation"] == "support"}
        require(counts == reported, ("support counts differ", counts, reported))
        return counts


def center(node):
    return node["busX"], node["busY"], node["firstZ"]


class Grid:
    """Start at node centres. Derive each edge from adjacent dust, stairs and directed diodes."""

    def __init__(self, board):
        self.board = board
        self.at = board.at
        logic = board.logic
        self.nodes = {n["id"]: n for n in logic["nodes"]}
        self.targets, self.sinks = {}, defaultdict(set)
        for node in self.nodes.values():
            if node["op"] == "nand":
                self.targets[center(node)] = node["id"]
                for source in node["in"]:
                    self.sinks[source].add(node["id"])
        self.outputs = {board.ports[n["name"]]: n for n in logic["outputs"]}
        self.feedback = {(x+6, y, 0): r for r in logic["registers"] for x, y, _ in [r["storage"]]}
        self.taps = {(board.x0-1, board.y0, board.z0+6*i): n for i, n in enumerate(board.rom["address"])}
        self.used = defaultdict(int)
        self.arrival = defaultdict(int)
        self.address = {}
        self.weakest = 15
        self.total = self.terminals = self.interface = 0
        self.rom_min = 15

    def follow(self, node):
        index, ready = node["id"], node["estimatedReadyGt"]
        power = self.board.logic["minimumInputPower"][node["name"]] if node["op"] == "input" else 15
        queue = deque([(center(node), None, power, 0)])
        sinks = set()
        count, minimum = 0, 15
        while queue:
            p, parent, power, gt = queue.popleft()
            key, k = locate(*p)
            require(not self.used[key] & (1 << k), ("cycle or short", index, p))
            self.used[key] |= 1 << k
            x, y, z = p
            kind, state = self.at(*p)
            require(power > 0, ("power exhausted", index, p))
            minimum = min(minimum, power)
            count += 1
            if kind == RELAY:
                dx, dz = DIRECTION[state["facing"]]
                require(parent == (x+dx, y, z+dz), ("diode facing", index, p, parent))
                gt += 2*int(state["delay"])
                for side in (-1, 1):
                    n, st = self.at(x+side*dz, y, z-side*dx)
                    require(n not in (RELAY, "comparator") or DIRECTION[st["facing"]] != (side*dz, -side*dx),
                            ("locking neighbour", p, n, st))
                dest = (x-dx, y, z-dz)
                if self.at(*dest)[0] == "stone":
                    torch, props = self.at(x-2*dx, y, z-2*dz)
                    require(torch == TORCH and DIRECTION[props["facing"]] == (-dx, -dz), ("inverter", p))
                    to = self.targets[x-3*dx, y, z-3*dz]
                    require(to not in sinks and index in self.nodes[to]["in"], ("unintended sink", p, to))
                    sinks.add(to)
                    self.arrival[to] = max(self.arrival[to], ready + gt + 2)
                else:
                    queue.append((dest, p, 15, gt))
                continue

            constant = parent is None and node["op"] == "constant"
            require(kind == (("stone", "redstone_block")[index] if constant else DUST), ("driver", p, kind))
            if p in self.taps:
                require(self.taps.pop(p) == index and self.at(*parent)[0] == RELAY and power == 15, ("PC pad", p))
                self.address[index] = ready + gt
            if p in self.outputs:
                out = self.outputs.pop(p)
                require(out["node"] == index and ready+gt == out["estimatedValidAfterGt"], ("output pin", p))
            if p in self.feedback:
                reg = self.feedback.pop(p)
                require(reg["inhibit"] == index and ready+gt+2 == reg["estimatedFeedbackGt"], ("feedback", p))

            for dx, dz in DIRECTION.values():
                u, w = x+dx, z+dz
                # Boundary at the ROM diodes and the register-side comparators.
                if u >= self.board.x0 or w < 0:
                    continue
                q = (u, y, w)
                if q == parent:
                    continue
                other, fields = self.at(*q)
                if other == RELAY:
                    facing = DIRECTION[fields["facing"]]
                    if facing == (-dx, -dz):
                        queue.append((q, p, power, gt))
                    else:
                        require(facing != (dx, dz), ("back-feed", index, p, q))
                    continue
                if other != DUST:
                    if solid(other) and not self.at(x, y+1, z)[0]:
                        q = (u, y+1, w)
                    elif not other:
                        q = (u, y-1, w)
                    else:
                        continue
                    if q == parent or self.at(*q)[0] != DUST:
                        continue
                queue.append((q, p, 15 if constant else power-1, gt))
        require(sinks == self.sinks[index], ("terminal set", index, sinks ^ self.sinks[index]))
        self.total += count - int(node["op"] == "constant")
        self.terminals += len(sinks)
        self.weakest = min(self.weakest, minimum)
        if index in self.board.rom["address"] or index in self.board.rom["data"]:
            self.interface += count
            self.rom_min = min(self.rom_min, minimum)

    def check(self):
        reads = {r["old"]: r["readGt"] for r in self.board.logic["registers"]}
        for node in self.nodes.values():
            if node["op"] == "register":
                require(reads.pop(node["id"]) == node["estimatedReadyGt"], ("register read", node["name"]))
            elif node["op"] in ("constant", "input"):
                require(node["estimatedReadyGt"] == 0, ("source time", node["name"]))
            self.follow(node)
        require(not self.outputs and not self.feedback and not self.taps and not reads, "unreached endpoint")
        require(self.total == self.board.conductors and self.terminals == self.board.terminals,
                ("unaccounted grid elements", self.total, self.board.conductors, self.terminals, self.board.terminals))
        for i in self.targets.values():
            require(self.arrival[i] == self.nodes[i]["estimatedReadyGt"], ("NAND timing", i, self.arrival[i]))
        rom = self.board.rom
        times = [self.address[i] for i in rom["address"]]
        estimated = max(times) + rom["accessGt"]
        require(all(self.nodes[i]["estimatedReadyGt"] == estimated for i in rom["data"]), "ROM timing")
        return dict(gridConductors=self.total, gates=len(self.targets), gateInputs=self.terminals,
                    outputs=len(self.board.logic["outputs"]), feedback=len(self.board.logic["registers"]),
                    weakestHigh=self.weakest, romConductors=self.interface, romWeakestHigh=self.rom_min,
                    pcArrivalGt=times, accessGt=rom["accessGt"], estimatedDataReadyGt=estimated)


def inspect(path):
    board = Board(path)
    support = board.supports()
    return dict(candidateId=board.candidate, timingModelMatches=board.models, support=support,
                supportTotal=support.total(), **Grid(board).check())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("candidates", nargs="+", metavar="[LABEL=]COMPILE.JSON")
    parser.add_argument("--out", type=Path)
    args = parser.parse_args()
    summary = {}
    for item in args.candidates:
        label, _, path = item.partition("=")
        require(label not in summary, ("duplicate case", label))
        summary[label] = inspect(Path(path or label))
    text = json.dumps(summary, ensure_ascii=False, indent=2)
    if args.out:
        args.out.write_text(text + "\n", encoding="utf-8")
    else:
        print(text)
