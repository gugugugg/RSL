"""Compare an R16 logic preview with the independently measured contacts and lamps of one native trial.

python -X utf8 observe.py COMPILE.json PREVIEW.json TRIAL_DIRECTORY --out SUMMARY.json
"""
import argparse
import bisect
import gzip
import io
import json
from pathlib import Path
import re
import zipfile


def require(condition, message):
    if not condition:
        raise ValueError(message)


class Stream:
    """Parse containers incrementally. Only a single sample, event or selected field is decoded at once."""
    decoder = json.JSONDecoder()
    special = re.compile(r'["\\]')

    def __init__(self, file):
        self.file, self.buf, self.pos = file, "", 0

    def more(self):
        chunk = self.file.read(512 * 1024)
        require(chunk, "truncated JSON record")
        self.buf = self.buf[self.pos:] + chunk
        self.pos = 0

    def peek(self):
        while True:
            if self.pos == len(self.buf):
                self.more()
            ch = self.buf[self.pos]
            if ch not in " \t\r\n":
                return ch
            self.pos += 1

    def take(self, ch):
        require(self.peek() == ch, "expected JSON " + ch)
        self.pos += 1

    def value(self):
        self.peek()
        while True:
            try:
                item, end = self.decoder.raw_decode(self.buf, self.pos)
                if end < len(self.buf):
                    self.pos = end
                    return item
            except json.JSONDecodeError as exc:
                if exc.pos < len(self.buf) - 12 and not exc.msg.startswith("Unterminated string"):
                    raise
            self.more()

    def fields(self):
        self.take("{")
        if self.peek() != "}":
            while True:
                key = self.value()
                self.take(":")
                yield key
                if self.peek() == "}":
                    break
                self.take(",")
        self.take("}")

    def indices(self):
        self.take("[")
        if self.peek() != "]":
            index = 0
            while True:
                yield index
                if self.peek() == "]":
                    break
                self.take(",")
                index += 1
        self.take("]")

    def rows(self):
        for index in self.indices():
            yield index, self.value()

    def skip(self):
        ch = self.peek()
        if ch == "{":
            for _ in self.fields():
                self.skip()
        elif ch == "[":
            for _ in self.indices():
                if self.peek() in ('"', '['):
                    self.skip()
                else:
                    self.value()
        elif ch == '"':
            self.take('"')
            while True:
                token = self.special.search(self.buf, self.pos)
                if token is None:
                    self.pos = len(self.buf)
                    self.more()
                else:
                    self.pos = token.end()
                    if token[0] == '"':
                        return
                    if self.pos == len(self.buf):
                        self.more()
                    self.pos += 1
        else:
            self.value()

    def select(self, fields):
        data = {}
        for key in self.fields():
            if key in fields:
                data[key] = self.value()
            else:
                self.skip()
        return data


def pick(path, *fields):
    with path.open(encoding="utf-8-sig") as src:
        return Stream(src).select(fields)


def same(left, right, fields, label):
    for name in fields:
        require(name in left and name in right and left[name] == right[name], f"{label} mismatch: {name}")


def xyz(point):
    return tuple(point[k] for k in ("x", "y", "z"))


def machine(transform, pos):
    if not transform:
        return tuple(pos)
    axes = [xyz(transform[k+"Axis"]) for k in "xyz"]
    return tuple(offset + sum(coord * axes[j][i] for j, coord in enumerate(pos))
                 for i, offset in enumerate(xyz(transform["offset"])))


def archive(path, compiled):
    """Join the selected implementation's physical storage positions and public register outputs."""
    info, regs, names, outputs, placements = {}, [], {}, [], []
    with zipfile.ZipFile(path) as z, z.open("manifest.json") as f, io.TextIOWrapper(f, encoding="utf-8-sig") as reader:
        stream = Stream(reader)
        for key in stream.fields():
            if key in ("candidateId", "designId", "profileId", "semanticRevision", "cellCount", "portCount"):
                info[key] = stream.value()
            elif key == "metadata":
                for field in stream.fields():
                    if field == "logicTemplates":
                        for index in stream.indices():
                            require(index == 0, "expected a single R16 implementation")
                            for name in stream.fields():
                                if name == "nodes":
                                    for _, node in stream.rows():
                                        if node["op"] == "register":
                                            names[node["id"]] = node["name"]
                                elif name == "outputs":
                                    outputs = stream.value()
                                elif name == "registers":
                                    regs = stream.value()
                                elif name in ("instance", "clock", "timingGt", "outputLampBelow"):
                                    info[name] = stream.value()
                                else:
                                    stream.skip()
                    elif field == "instancePlacements":
                        placements = stream.value()
                    else:
                        stream.skip()
            else:
                stream.skip()
    same(compiled, info, ("candidateId", "designId", "profileId", "semanticRevision"), "blueprint")
    require(info["cellCount"] == compiled["cells"] and info["portCount"] == len(compiled["ports"]), "archive counts")
    placement = next((p for p in placements if p["instance"] == info["instance"]), None)
    require(not info["instance"] or placement is not None, "missing processor placement")
    part = placement["part"] if placement else "main"
    transform = placement.get("transform") if placement else None
    locations = {(part, machine(transform, reg["storage"])): names[reg["old"]] for reg in regs}
    direct = {output["name"]: names[output["node"]] for output in outputs if output["node"] in names}
    require(regs and len(regs) == len(locations) == len(set(locations.values())), "ambiguous register storage")
    info["initial"] = {names[reg["old"]]: reg["initial"] for reg in regs}
    return info, locations, direct


def tick(gt, phase):
    return gt * 2 + {"pre": 0, "tick": 0, "post": 1, "action": 1}[phase]


def stamp(t):
    return {"gt": t // 2, "phase": "post" if t % 2 else "pre"}


def level(value):
    return value > 0 if type(value) is int and 0 <= value <= 15 else None


def groups(pins):
    fields = {}
    for pin in pins:
        lane = re.fullmatch(r"(.+)\[(\d+)]", pin)
        if lane:
            fields.setdefault(lane[1], {})[int(lane[2])] = pin
        else:
            fields[pin] = pin
    for name, lanes in fields.items():
        if isinstance(lanes, dict):
            require(set(lanes) == set(range(len(lanes))), "incomplete bus " + name)
    return fields


def pack(fields, bits):
    result = {}
    for name, lanes in fields.items():
        if isinstance(lanes, str):
            result[name] = bits.get(lanes)
        elif any(bits.get(lane) is None for lane in lanes.values()):
            result[name] = None
        else:
            result[name] = sum(int(bits[lane]) << index for index, lane in lanes.items())
    return result


def physical(row, names, prefix=""):
    return {pin: level(row.get(prefix + pin)) for pin in names}


def subset(data, keys):
    return {key: data[key] for key in keys if key in data}


def delta(expected, actual):
    return {key: {"expected": value, "observed": actual.get(key)}
            for key, value in expected.items() if actual.get(key) is not None and actual[key] != value}


class Trial:
    def __init__(self, compiled, preview, info, registers, direct):
        self.compiled, self.preview, self.info = compiled, preview, info
        self.registers, self.direct = registers, direct
        self.inpins = [p["name"] for p in compiled["ports"] if p["direction"] == "input"]
        self.outpins = [p["name"] for p in compiled["ports"] if p["direction"] == "output"]
        self.ins, self.outs = groups(self.inpins), groups(self.outpins)
        self.regs = groups(registers.values())
        self.prefix = info["instance"] + "." if info["instance"] else ""
        self.clock = next(p["name"] for p in compiled["ports"] if p["type"] == "Clock")
        self.meta, self.raw, self.ports = {}, {}, {}
        self.rises, self.falls, self.samples, self.lights = [], [], {}, {}
        self.storage, self.flips, self.lamp_locations = {}, [], []
        self.counts = {}
        self.issues, self.differences = [], []
        self.checks = {}
        self.readbacks = {}
        self.edges = preview["edges"]
        self.wanted = set()
        self.timings = info["timingGt"]
        self.intervals = []
        self.level_changes, self.clock_samples = [], []
        self.last_levels = self.last_clock = self.last_sample = self.last_seq = None
        self.problems = set()
        for check in preview["checkpoints"]:
            edge = check["edgeIndex"]
            self.checks.setdefault(edge, []).append(check)
        for n, edge in enumerate(self.edges):
            require(edge["edgeIndex"] == n and edge["port"] == self.clock and edge["value"] is True,
                    "unexpected preview edge order")
            require(set(edge["inputs"]) == set(self.ins) and set(edge["outputs"]) == set(self.outs), "public pin grouping")
            times = {tick(c["requestedGt"], c["phase"]) for c in self.checks[n]}
            require(len(times) == 1, f"edge {n}: expected one common read boundary")
            self.wanted.update(times)
            self.wanted.add(tick(edge["requestedGt"], "post"))
            self.intervals.append(next(iter(times)))
        require(self.edges and len(self.edges) == len(self.checks), "missing preview edges or checks")
        self.wanted.add(tick(preview["trialSummary"][0]["durationGt"], "post"))

    def missing(self, name, detail=None):
        if name not in self.problems:
            self.problems.add(name)
            self.issues.append({"scope": name, "first": detail})

    def mismatch(self, name, index, detail):
        if detail:
            self.differences.append({"scope": name, "edgeIndex": index, "difference": detail})

    def read_ports(self, data):
        self.ports = data
        require(set(data) == set(self.inpins + self.outpins), "observed port names")
        for contact in self.compiled["ports"]:
            observed = data[contact["name"]]
            same(contact, observed, ("part", "direction", "type"), "observed contact " + contact["name"])
            require(contact["pos"] == observed["local"], "contact position mismatch " + contact["name"])

    def read_storage(self, data):
        for row in data:
            key = row["part"], xyz(row["local"])
            name = self.registers.get(key)
            if not name:
                continue
            phase = self.storage.setdefault(row["phase"], {})
            require(name not in phase, "duplicate storage observation " + name)
            phase[name] = row

    def sample(self, row):
        t = tick(row["gt"], row["phase"])
        if self.last_sample is not None and t != self.last_sample + 1:
            self.missing("public sample sequence", stamp(self.last_sample))
        self.last_sample = t
        public = row["values"]
        internal = row.get("contacts", {})
        clk = level(public.get(self.clock))
        if clk is None:
            self.missing("public clock", stamp(t))
        elif clk != self.last_clock:
            self.clock_samples.append(dict(stamp(t), high=clk))
        self.last_clock = clk
        data = tuple(public.get(pin) for pin in self.inpins if pin != self.clock)
        if data != self.last_levels:
            self.last_levels = data
            self.level_changes.append((t, data))
        if t in self.wanted:
            self.samples[t] = dict(stamp(t), inputs=pack(self.ins, physical(public, self.inpins)),
                                   inputStrengths=subset(public, self.inpins), drivers=subset(row.get("drivers", {}), self.inpins),
                                   receiverInputs=pack(self.ins, physical(internal, self.inpins, self.prefix)),
                                   outputs=pack(self.outs, physical(public, self.outpins)),
                                   receiverOutputs=pack(self.outs, physical(internal, self.outpins, self.prefix)),
                                   outputBits=physical(public, self.outpins))

    def event(self, index, row):
        if self.last_seq is not None and row["seq"] != self.last_seq + 1:
            self.missing("public event sequence", row["seq"])
        self.last_seq = row["seq"]
        if row.get("stage") != "timeline" or row["gt"] < 0 or row["kind"] == "drive":
            return
        before, after = level(row.get("before")), level(row.get("after"))
        if before is None or after is None or before == after:
            return
        if "copper_bulb" in row.get("block", "") and row["kind"] == "state":
            self.flips.append((tick(row["gt"], row["phase"]), row.get("seq"), row["part"],
                               xyz(row["world"]), before, after))
        pin = self.ports[self.clock]
        if row.get("world") != pin["world"] or row.get("part") != pin["part"]:
            return
        info = subset(row, ("gt", "phase", "kind", "seq", "nativeTime", "actionIndex", "actionSeq", "world", "before", "after"))
        info["eventIndex"] = index
        for field in ("beforeValues", "afterValues"):
            info[field] = subset(row.get(field, {}), self.inpins)
        info["inputs"] = pack(self.ins, physical(info["afterValues"], self.inpins))
        info["receiverInputs"] = pack(self.ins, physical(row.get("afterValues", {}), self.inpins, self.prefix))
        if "outputLamps" in row:
            info["outputLamps"] = row["outputLamps"]
        (self.rises if after else self.falls).append(info)

    def lamps(self, stream):
        wanted = sorted(self.wanted)
        end = -1
        for key in stream.fields():
            if key == "positions":
                self.lamp_locations = stream.value()
            elif key == "format":
                require(stream.value() == "rsl.outputLamps/1", "unknown lamp encoding")
            elif key == "samples":
                for index, row in stream.rows():
                    start = tick(row["fromGt"], row["fromPhase"])
                    stop = tick(row["throughGt"], row["throughPhase"])
                    if stop < start or start != end + 1:
                        self.missing("lamp sample sequence", stamp(start))
                    end = stop
                    lo = bisect.bisect_left(wanted, start)
                    hi = bisect.bisect_right(wanted, stop)
                    for t in wanted[lo:hi]:
                        self.lights[t] = (index, row["lit"])
                    self.counts["lampIntervals"] = index + 1
            else:
                stream.skip()
        if end < wanted[-1]:
            self.missing("end of lamp timeline", stamp(end))

    def trial(self, stream):
        for field in stream.fields():
            if field in ("id", "warmup", "duration", "nativeT0", "complete", "skipped", "inputVersion"):
                self.meta[field] = stream.value()
            elif field in ("events", "samples"):
                for index, row in stream.rows():
                    if field == "events":
                        self.event(index, row)
                    else:
                        self.sample(row)
                    self.counts[field] = index + 1
            elif field == "outputLamps":
                self.lamps(stream)
            elif field == "driveReadbacks":
                for index, row in stream.rows():
                    self.counts["driveReadbacks"] = index + 1
                    number = row.get("actionIndex")
                    if number is None or number in self.readbacks:
                        self.missing("missing or duplicated drive index", number)
                    else:
                        self.readbacks[number] = subset(row, ("actionIndex", "actionSeq", "order", "status", "gt",
                                                            "effectiveGt", "port", "requested", "driver", "contact"))
                    if row.get("status") != "APPLIED":
                        self.missing("drive readback", subset(row, ("gt", "status", "port", "order")))
            else:
                stream.skip()

    def parse(self, stream):
        for field in stream.fields():
            if field in ("candidateId", "designId", "specId", "runId", "profileId", "semanticRevision",
                         "planId", "minecraft", "dimension", "advancedGt", "eventCounts"):
                self.raw[field] = stream.value()
            elif field == "ports":
                self.read_ports(stream.value())
            elif field == "logicTrace":
                for key in stream.fields():
                    if key == "storage":
                        self.read_storage(stream.value())
                    elif key == "eventScope":
                        self.raw[key] = stream.value()
                    else:
                        stream.skip()
            elif field == "trials":
                for index in stream.indices():
                    require(index == 0, "select one native trial, not a trial group")
                    self.trial(stream)
            else:
                stream.skip()
        same(self.compiled, self.raw, ("candidateId", "designId", "profileId", "specId", "semanticRevision"), "native run")
        plan = self.preview["trialSummary"][0]
        require((self.meta["id"], self.meta["warmup"], self.meta["duration"]) ==
                (plan["trial"], plan["warmupGt"], plan["durationGt"]), "native trial identity, warmup or duration")
        if not self.meta.get("complete") or self.meta.get("skipped"):
            self.missing("native trial incomplete", self.meta)
        if self.counts.get("events") != self.raw.get("eventCounts", {}).get(self.meta["id"]):
            self.missing("public event count", self.counts.get("events"))
        if self.last_sample != tick(self.meta["duration"], "post"):
            self.missing("incomplete timeline", self.last_sample)
        if len(self.readbacks) != len(self.preview["drives"]):
            self.missing("drive readback count", len(self.readbacks))
        for drive in self.preview["drives"]:
            row = self.readbacks.get(drive["actionIndex"])
            if not row:
                self.missing("missing readback", drive["actionIndex"])
            else:
                require((row.get("gt"), row.get("port"), row.get("requested")) ==
                        (drive["requestedGt"], drive["port"], drive["strength"]), "different native drive schedule")

    def lamp_index(self):
        locations = {(p["part"], xyz(p["world"])): n for n, p in enumerate(self.lamp_locations)}
        require(len(locations) == len(self.lamp_locations), "duplicate output lamp coordinates")
        index = {}
        for name in self.outpins:
            pin = self.ports[name]
            x, y, z = xyz(pin["world"])
            i = locations.get((pin["part"], (x, y-1, z)))
            if i is None:
                self.missing("missing lamp below output", name)
                continue
            lamp = self.lamp_locations[i]
            lx, ly, lz = xyz(pin["local"])
            require(xyz(lamp["local"]) == (lx, ly-1, lz), "conflicting lamp coordinates for " + name)
            index[name] = i
        return index

    def lit(self, value, index):
        return {pin: {"0": False, "1": True}.get(value[i]) if i < len(value) else None for pin, i in index.items()}

    def register_views(self):
        initial = self.storage.get("timelineStart", {})
        world = {(row["part"], xyz(row["world"])): name for name, row in initial.items()}
        current = {name: row.get("observedLit") for name, row in initial.items()}
        if len(world) != len(self.registers) or any(type(v) is not bool for v in current.values()):
            self.missing("initial copper bulbs", {"expected": len(self.registers), "observed": len(world)})
        self.mismatch("initial register bits", None, delta(self.info["initial"], current))
        views = {"timelineStart": pack(self.regs, current),
                 "mapping": {name: subset(row, ("part", "local", "world")) for name, row in initial.items()}}
        installed = self.storage.get("installed", self.storage.get("reopened", {}))
        if installed:
            views["installed"] = pack(self.regs, {k: row.get("observedLit") for k, row in installed.items()})
        changes, bad = [], set()
        for t, seq, part, pos, before, after in self.flips:
            name = world.get((part, pos))
            if name is None:
                self.missing("unmapped copper bulb", {"seq": seq, "world": pos})
                continue
            changes.append((t, seq, name, before, after))
        cursor, by_time, recent = 0, {}, []
        for boundary in sorted(self.wanted):
            while cursor < len(changes) and changes[cursor][0] <= boundary:
                t, seq, name, before, after = changes[cursor]
                cursor += 1
                if current.get(name) != before:
                    self.missing("copper bulb event sequence", {"name": name, "seq": seq})
                    bad.add(name)
                current[name] = after if name not in bad else None
                recent.append({"seq": seq, "gt": t//2, "name": name, "lit": current[name]})
            by_time[boundary] = dict(state=pack(self.regs, current),
                                     direct={pin: current.get(name) for pin, name in self.direct.items()})
        views["changes"] = recent
        views["bitTransitions"] = len(changes)
        views["observedBits"] = len(world)
        views["expectedBits"] = len(self.registers)
        views["directOutputBits"] = len(self.direct)
        return views, by_time

    def readout(self, t, index, registers):
        sample = self.samples.get(t)
        if not sample:
            self.missing("missing public boundary", stamp(t))
            return dict(stamp(t), outputs={}, physicalLights={}, registerState=registers[t]["state"])
        lamp_row, lit = self.lights.get(t, (None, ""))
        bits = self.lit(lit, index)
        if len(lit) != len(self.lamp_locations) or lamp_row is None or any(v is None for v in bits.values()):
            self.missing("unobserved output lamp", stamp(t))
        lights = pack(self.outs, bits)
        if any(v is None for v in sample["outputs"].values()):
            self.missing("unobserved public contact", stamp(t))
        if any(v is None for v in sample["receiverOutputs"].values()):
            self.missing("unobserved implementation contact", stamp(t))
        return dict(stamp(t), outputs=sample["outputs"], receiverOutputs=sample["receiverOutputs"],
                    physicalLights=lights, lampSampleIndex=lamp_row, registerState=registers[t]["state"])

    def input_window(self, gt, row):
        low = tick(gt - self.timings["setup"], "post")
        high = tick(gt + self.timings["hold"], "pre")
        start = bisect.bisect_right(self.level_changes, low, key=lambda v: v[0]) - 1
        stop = bisect.bisect_right(self.level_changes, high, key=lambda v: v[0])
        if start < 0 or self.last_sample is None or self.last_sample < high or "public sample sequence" in self.problems:
            self.missing("input window", gt)
            return None
        pins = [pin for pin in self.inpins if pin != self.clock]
        if any(row.get(pin) is None for pin in pins):
            self.missing("input edge snapshot", gt)
            return None
        for t, data in self.level_changes[start:stop]:
            if any(level(v) is None for v in data):
                self.missing("missing input level", stamp(t))
                return None
            if any(level(v) != level(row.get(pin)) for pin, v in zip(pins, data)):
                return False
        return True

    def result(self):
        lamp_index = self.lamp_index()
        storage, registers = self.register_views()
        rows, writes, stores, commits, acknowledgements = [], [], [], [], []
        expected = [drive for drive in self.preview["drives"] if drive["port"] == self.clock and drive["stage"] == "timeline"]
        for high, observed in ((True, self.rises), (False, self.falls)):
            times = [drive["requestedGt"] for drive in expected if drive["value"] is high]
            actual_times = [row["gt"] for row in observed]
            if times != actual_times:
                self.mismatch("clock rises" if high else "clock falls", None, {"requested": times, "observed": actual_times})
        rises = {}
        for arrival in self.rises:
            gt = arrival["gt"]
            if gt in rises:
                self.missing("ambiguous clock rise", gt)
            rises[gt] = arrival
        for i, event in enumerate(self.edges):
            gt, check = event["requestedGt"], self.intervals[i]
            actual = rises.get(gt)
            sample = self.samples.get(tick(gt, "post"), {})
            if not actual:
                self.missing("clock rise at requested boundary", gt)
            levels = actual["afterValues"] if actual else {}
            ingress = actual["inputs"] if actual else {}
            if actual and actual.get("actionIndex") != event["actionIndex"]:
                self.missing("unbound clock action", actual["seq"])
            if actual:
                self.mismatch("receiver at actual rise", i, delta(event["inputs"], actual["receiverInputs"]))
            stable = self.input_window(gt, levels)
            if stable is False:
                self.mismatch("setup or hold input change", i, {"gt": gt})
            for label, value in [("actual inputs", ingress), ("sampled inputs", sample.get("inputs", {})),
                                 ("implementation inputs", sample.get("receiverInputs", {}))]:
                if any(value.get(key) is None for key in event["inputs"]):
                    self.missing(label, gt)
                self.mismatch(label, i, delta(event["inputs"], value))
            measured = self.readout(check, lamp_index, registers)
            observed = measured["outputs"]
            for label in ("outputs", "receiverOutputs", "physicalLights"):
                self.mismatch(label, i, delta(event["outputs"], measured.get(label, {})))
            direct = registers[check]["direct"]
            self.mismatch("copper vs public output", i,
                          delta({k: v for k, v in direct.items() if v is not None},
                                self.samples.get(check, {}).get("outputBits", {})))
            checked = 0
            for point in self.checks[i]:
                name = point["object"].removeprefix("dut.")
                if name in observed and observed[name] is not None:
                    self.mismatch("H3 checkpoint", i, delta({name: point["ideal"]}, observed))
                    checked += 1
                else:
                    self.missing("checkpoint " + point["object"], stamp(check))
            entry = {"edgeIndex": i, "requestedGt": gt, "actionIndex": event["actionIndex"],
                     "requestedInputs": event["inputs"], "arrival": actual, "inputWindowStable": stable,
                     "clockReadback": self.readbacks.get(event["actionIndex"]),
                     "publicInputs": sample.get("inputs"), "receiverInputs": sample.get("receiverInputs"),
                     "sampleStrengths": sample.get("inputStrengths"), "driverStrengths": sample.get("drivers"),
                     "read": measured, "checkpoints": checked, "previewOutputs": event["outputs"]}
            if actual and actual.get("outputLamps") is not None:
                entry["lightsAtArrival"] = pack(self.outs, self.lit(actual["outputLamps"], lamp_index))
            rows.append(entry)
            # Count enabled writes at successive observed clock boundaries even when the payload repeats.
            if not actual:
                continue
            base = {"edgeIndex": i, "clockEvent": actual["seq"], "clockGt": gt,
                    "readGt": measured["gt"], "readPhase": measured["phase"]}
            if observed.get("ack") is True:
                acknowledgements.append(dict(base, dataIn=ingress.get("dataIn")))
            if observed.get("commit") is True:
                commits.append(dict(base, pc=observed.get("commitPc"), word=observed.get("commitWord")))
            for flag, address, value, dest in (("portWrite", "port", "portData", writes),
                                               ("memWrite", "memAddr", "memData", stores)):
                if observed.get(flag) is True:
                    if observed.get("commit") is not True or observed.get(address) is None or observed.get(value) is None:
                        self.missing("unconfirmed "+flag, i)
                    else:
                        write = dict(base, **{address: observed[address], "value": observed[value]})
                        if flag == "memWrite":
                            word = f"ram[{observed[address]}]"
                            write["storedWord"] = measured["registerState"].get(word)
                            self.mismatch("memory after write", i, delta({word: observed[value]}, measured["registerState"]))
                        dest.append(write)
        final = self.readout(tick(self.meta["duration"], "post"), lamp_index, registers)
        if self.edges:
            for label in ("outputs", "physicalLights"):
                self.mismatch("end "+label, None, delta(self.edges[-1]["outputs"], final[label]))
        storage["final"] = final["registerState"]
        return dict(observations=self.raw, trial=self.meta, counts=dict(self.counts, expectedEdges=len(self.edges),
                    actualRises=len(self.rises), actualFalls=len(self.falls), outputLamps=len(lamp_index),
                    checked=sum(row["checkpoints"] for row in rows), commits=len(commits),
                    portWrites=len(writes), memoryWrites=len(stores), acknowledgements=len(acknowledgements)),
                    clock=dict(sampleTransitions=self.clock_samples, rises=self.rises, falls=self.falls),
                    driveReadbacks=list(self.readbacks.values()),
                    outputLampIndex=lamp_index, outputLampPositions=self.lamp_locations,
                    storage=storage, edges=rows, commits=commits,
                    portWrites=writes, memoryWrites=stores, acknowledgements=acknowledgements,
                    final=final, mismatches=self.differences, missing=self.issues,
                    comparison="MISMATCH" if self.differences else "INCOMPLETE" if self.issues else "MATCH")


def compare(compile_file, preview_file, directory):
    compiled = pick(compile_file, "status", "candidateId", "designId", "profileId", "semanticRevision", "compilerBuild",
                    "revision", "specId", "entry", "parameters", "ports", "cells", "blueprint")
    preview = pick(preview_file, "kind", "complete", "designId", "revision", "semanticRevision", "profileId",
                   "test", "modelId", "compilerBuild", "parameters", "testParameters", "trialSummary", "edges",
                   "checkpoints", "drives", "match", "mismatch", "unresolved", "unreached")
    require(compiled["status"] == "STATIC_OK" and preview["kind"] == "logic" and preview["complete"], "incomplete H3 evidence")
    require(len(preview["trialSummary"]) == 1 and not any(preview[k] for k in ("mismatch", "unresolved", "unreached")),
            "a complete, matching H3 reference for a single trial is required")
    same(compiled, preview, ("designId", "profileId", "semanticRevision", "compilerBuild", "parameters"), "H3 reference")
    scenario = pick(directory/"scenario.json", "specId", "name", "target", "dependencies", "trials")
    same(compiled, scenario, ("specId",), "frozen spec")
    require(preview["test"] == scenario["name"] and compiled["entry"] == scenario["target"], "frozen test target")
    same(preview, scenario["dependencies"], ("testParameters", "profileId", "semanticRevision"), "test parameters")
    same({"fixedParameters": compiled["parameters"]}, scenario["dependencies"], ("fixedParameters",), "frozen parameters")
    plan, = scenario["trials"]
    require(len(plan["actions"]) == len(preview["drives"]) and len(plan["checks"]) == len(preview["checkpoints"]),
            "frozen plan has different actions or checks")
    for i, (action, drive) in enumerate(zip(plan["actions"], preview["drives"])):
        require((i, action["kind"], action["gt"], action["port"], action["data"]["value"]) ==
                (drive["actionIndex"], "drive", drive["requestedGt"], drive["port"], drive["strength"]),
                f"different frozen drive {i}")
    for i, (check, point) in enumerate(zip(plan["checks"], preview["checkpoints"])):
        require((i, check["gt"], check["mode"]) == (point["planCheckIndex"], point["requestedGt"], point["mode"]),
                f"different frozen checkpoint {i}")
    del scenario, plan
    blueprint = directory/"candidate.rsbp"
    if not blueprint.exists():
        blueprint = Path(compiled["blueprint"])
    info, registers, direct = archive(blueprint, compiled)
    trial = Trial(compiled, preview, info, registers, direct)
    raw = directory/"observations.json"
    if not raw.exists():
        raw = directory/"observations.json.gz"
    with (gzip.open if raw.suffix == ".gz" else open)(raw, "rt", encoding="utf-8-sig") as src:
        trial.parse(Stream(src))
    receipt = pick(directory/"reservation.json", "runId", "candidateId", "specId", "planId", "role", "member", "attempt")
    same(trial.raw, receipt, ("runId", "candidateId", "specId", "planId"), "reservation")
    report = None
    if (directory/"report.json").exists():
        report = pick(directory/"report.json", "runId", "candidateId", "designId", "profileId", "planId", "specId",
                      "test", "status", "assertionStatus", "assertions", "measurementOnly", "complete", "advancedGt", "candidateRevision",
                      "semanticRevision", "role", "member", "attempt")
        same(trial.raw, report, ("runId", "candidateId", "designId", "profileId", "specId", "planId", "semanticRevision"), "report")
        same(preview, report, ("test",), "report test")
        if "candidateRevision" in report:
            require(compiled["revision"] == report["candidateRevision"], "report candidate revision")
    result = trial.result()
    result.update(format="rsl.r16.observed/1", nativeReport=report, nativeBinding=receipt,
                  reference=dict(test=preview["test"], testParameters=preview["testParameters"], modelId=preview["modelId"],
                                 previewRevision=preview["revision"], candidateRevision=compiled["revision"],
                                 sameRevision=preview["revision"] == compiled["revision"], designId=compiled["designId"],
                                 compilerBuild=compiled["compilerBuild"], semanticRevision=compiled["semanticRevision"],
                                 timingGt=info["timingGt"]),
                  files=dict(compile=str(compile_file), preview=str(preview_file), directory=str(directory), raw=raw.name))
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("compile", type=Path)
    parser.add_argument("preview", type=Path)
    parser.add_argument("trial", type=Path)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    result = compare(args.compile, args.preview, args.trial)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    with args.out.open("w", encoding="utf-8") as f:
        json.dump(result, f, ensure_ascii=False, indent=2)
        f.write("\n")
    print(result["comparison"], result["counts"], "native:", (result["nativeReport"] or {}).get("status"))
    if result["mismatches"] or result["missing"]:
        print("first difference:", result["mismatches"][:1], "first gap:", result["missing"][:1])


if __name__ == "__main__":
    main()
