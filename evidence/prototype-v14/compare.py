"""Offline comparison for a fixed, single-clock RSL prototype and one archived run.

Usage: python compare.py preview.json RUN_DIRECTORY --out comparison.json
Uses public contacts and archived copper-bulb snapshots when present.
The native verdict is always copied from report.json.
"""
import argparse
import gzip
import hashlib
import io
import json
from pathlib import Path
import re
import uuid
import zipfile


def load(path):
    with path.open(encoding="utf-8-sig") as f:
        return json.load(f)


def model_id(model):
    # Scenario.identity on a LogicModel consists of canonical key order and a Java
    # nameUUIDFromBytes identifier. This is a compatibility ID, not a file checksum.
    text = json.dumps(model, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    text = text.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
    return "logic-model-" + str(uuid.UUID(bytes=hashlib.md5(text.encode(), usedforsecurity=False).digest(), version=3))


class Stream:
    """Drain a JSON document in chunks, decoding one event or sample at a time."""
    special = re.compile(r'["\\]')

    def __init__(self, file):
        self.file = file
        self.buffer = ""
        self.pos = 0
        self.decoder = json.JSONDecoder()

    def refill(self):
        more = self.file.read(512 * 1024)
        if not more:
            raise ValueError("incomplete observation stream")
        self.buffer = self.buffer[self.pos:] + more
        self.pos = 0

    def peek(self):
        while True:
            if self.pos == len(self.buffer):
                self.refill()
            ch = self.buffer[self.pos]
            if ch not in " \n\t\r":
                return ch
            self.pos += 1

    def take(self, char):
        if self.peek() != char:
            raise ValueError("invalid observation structure, expected " + char)
        self.pos += 1

    def value(self):
        self.peek()
        while True:
            try:
                value, end = self.decoder.raw_decode(self.buffer, self.pos)
                if end < len(self.buffer):
                    self.pos = end
                    return value
            except json.JSONDecodeError:
                pass
            self.refill()

    def fields(self):
        self.take("{")
        if self.peek() != "}":
            while True:
                name = self.value()
                self.take(":")
                yield name
                if self.peek() == "}":
                    break
                self.take(",")
        self.take("}")

    def items(self):
        self.take("[")
        if self.peek() != "]":
            while True:
                yield self.value()
                if self.peek() == "]":
                    break
                self.take(",")
        self.take("]")

    def skip(self):
        if self.peek() == "[":
            for _ in self.items():
                pass
        elif self.peek() == "{":
            for _ in self.fields():
                self.skip()
        elif self.peek() == '"':
            # The optional internal-dust archive can be a large base64 string.
            self.take('"')
            while True:
                token = self.special.search(self.buffer, self.pos)
                if token is None:
                    self.pos = len(self.buffer)
                    self.refill()
                    continue
                self.pos = token.end()
                if token[0] == '"':
                    break
                if self.pos == len(self.buffer):
                    self.refill()
                self.pos += 1
        else:
            self.value()


def at(row):
    phase = row.get("samplePhase", row.get("data", {}).get("phase", row["phase"]))
    return 2 * row["gt"] + {"pre": 0, "tick": 0, "action": 1, "post": 1}[phase]


def position(t):
    return {"gt": t // 2, "phase": "post" if t % 2 else "pre"}


def location(row):
    w = row["world"]
    return row["dimension"], w["x"], w["y"], w["z"]


def flag(level):
    return level > 0 if type(level) is int and 0 <= level <= 15 else None


def words(bits):
    """Pack consecutive lanes using the same least-significant-bit convention as Signals."""
    result, groups = {}, {}
    for pin, value in bits.items():
        lane = re.fullmatch(r"(.+)\[(\d+)\]", pin)
        if lane:
            groups.setdefault(lane[1], {})[int(lane[2])] = value
        else:
            result[pin] = value
    for name, values in groups.items():
        if None in values.values() or max(values) + 1 != len(values):
            result[name] = None
        else:
            result[name] = sum(int(v) << k for k, v in values.items())
    return result


class Trace:
    def __init__(self, installation, clock):
        self.clock = clock
        self.pins = {r["port"]["name"]: i for i, r in enumerate(installation["ports"])}
        self.contacts = {location(r): r["port"]["name"] for r in installation["ports"]}
        self.fixtures = {r["port"]: location(r) for r in installation["fixtures"]}
        self.samples = {"samples": {}, "setupSamples": {}}
        self.drives = {}
        self.changes = {name: [] for name in self.pins}
        self.bulbs = []
        self.info = {}
        self.gaps = []
        self.event_count = 0
        self.last = None

    def sample(self, key, row):
        t = at(row)
        if t in self.samples[key]:
            self.gaps.append({"duplicateBoundary": position(t), "stream": key})
        # Keep compact byte columns. A missing level has its own value, never zero.
        levels = []
        for field in ("values", "contacts", "drivers"):
            data = row.get(field, {})
            levels.append(bytes(v if flag(v) is not None else 255 for v in (data.get(k) for k in self.pins)))
        self.samples[key][t] = levels

    def level(self, pin, t, column=0, stage="timeline"):
        row = self.samples["setupSamples" if stage == "setup" else "samples"].get(t)
        if row is not None and pin in self.pins:
            v = row[column][self.pins[pin]]
            if v < 16:
                return v
        return None

    def bits(self, pins, t, stage="timeline"):
        return {p: flag(self.level(p, t, stage=stage)) for p in pins}

    def event(self, e):
        self.event_count += 1
        if e.get("seq") != self.event_count or e.get("phase") not in ("tick", "action"):
            if "invalidEventOrder" not in self.gaps:
                self.gaps.append("invalidEventOrder")
            return
        t = at(e)
        if e.get("stage") != "setup":
            if self.last is not None and t < self.last and "regressingEventTime" not in self.gaps:
                self.gaps.append("regressingEventTime")
            self.last = t
        if e["kind"] == "drive":
            key = e.get("actionSeq")
            if key in self.drives:
                self.gaps.append({"duplicateDriveSequence": key})
            self.drives[key] = e
        elif "world" in e and "before" in e and "after" in e:
            if e.get("block") == "minecraft:waxed_copper_bulb" and e["kind"] == "state":
                self.bulbs.append(e)
            pin = self.contacts.get(location(e))
            if pin and flag(e["before"]) != flag(e["after"]):
                self.changes[pin].append(e)

    def read(self, stream):
        for name in stream.fields():
            if name == "events":
                for row in stream.items():
                    self.event(row)
            elif name in self.samples:
                for row in stream.items():
                    self.sample(name, row)
            elif name in ("id", "warmup", "duration", "complete", "skipped", "nativeT0"):
                self.info[name] = stream.value()
            else:
                stream.skip()


def observations(directory, installation, clock):
    path = directory / "observations.json"
    packed = not path.exists()
    if packed:
        path = directory / "history.rsev"
    info, traces = {}, []
    with (gzip.open if packed else open)(path, "rt", encoding="utf-8-sig") as f:
        stream = Stream(f)
        if packed:
            archive = stream.fields()
            for key in archive:
                if key == "observations":
                    break
                stream.skip()
        for name in stream.fields():
            if name == "trials":
                stream.take("[")
                while stream.peek() != "]":
                    if traces:
                        stream.take(",")
                    trial = Trace(installation, clock)
                    trial.read(stream)
                    traces.append(trial)
                stream.take("]")
            elif name == "logicTrace":
                trace = info[name] = {}
                for field in stream.fields():
                    if field in ("format", "eventScope", "storage"):
                        trace[field] = stream.value()
                    else:
                        stream.skip()
            elif name in ("runId", "candidateId", "designId", "specId", "planId", "profileId",
                          "semanticRevision", "eventCounts", "advancedGt"):
                info[name] = stream.value()
            else:
                stream.skip()
        if packed:
            for key in archive:
                stream.skip()
        if stream.buffer[stream.pos:].strip() or f.read(1).strip():
            raise ValueError("unexpected trailing archive data")
    return path.name, info, traces


def blueprint(path):
    # A physical layout's spaceUsage boxes can be much larger than its logic.
    manifest = {"metadata": {}}
    with zipfile.ZipFile(path) as bundle, bundle.open("manifest.json") as data, io.TextIOWrapper(data, "utf-8") as f:
        stream = Stream(f)
        for name in stream.fields():
            if name == "metadata":
                for key in stream.fields():
                    if key in ("logic", "logicContracts", "parameters", "revision", "entry"):
                        manifest["metadata"][key] = stream.value()
                    else:
                        stream.skip()
            elif name in ("candidateId", "designId", "profileId", "semanticRevision"):
                manifest[name] = stream.value()
            else:
                stream.skip()
    return manifest


class Model:
    """Re-evaluate the archived equations. Unknown or invalid prefixes stop this path."""
    def __init__(self, model):
        self.model = model
        self.state = {r["read"]: r["initial"] for r in model["registers"]}

    def evaluate(self, inputs, rise=False):
        nodes = []
        for i, gate in enumerate(self.model["gates"]):
            kind = gate["kind"]
            if kind == "input":
                value = inputs.get(gate["name"])
            elif kind == "constant":
                value = gate["name"] == "1"
            elif kind == "register":
                value = self.state[i]
            elif kind == "nand":
                value = not (nodes[gate["a"]] and nodes[gate["b"]])
            else:
                raise ValueError("unsupported gate " + kind)
            if type(value) is not bool:
                raise ValueError("missing model input " + gate["name"])
            nodes.append(value)
        if rise:
            self.state = {r["read"]: nodes[r["next"]] for r in self.model["registers"]}
            return self.evaluate(inputs)
        return {key: nodes[i] for key, i in self.model["outputBits"].items()}

    def registers(self):
        return words({self.model["gates"][i]["name"]: v for i, v in self.state.items()})


class Storage:
    """Map recorded copper bulbs by physical position and original model node, never list order."""
    def __init__(self, info, trace, manifest, installation, candidate):
        self.summary = {"status": "notRecorded"}
        self.events = []
        self.names = {}
        self.bits = {}
        self.cursor = 0
        if "logicTrace" not in info:
            return
        raw = info["logicTrace"]
        if raw.get("format") != "rsl.logicTrace/1" or raw.get("eventScope") != "ports+storage":
            raise ValueError("unknown storage trace format")
        logic = manifest["metadata"]["logic"]
        phases = ("installed", "timelineStart")
        collected = {phase: {} for phase in phases}
        declared = {}
        for reg in candidate["registers"]:
            name = candidate["gates"][reg["read"]]["name"]
            row = one(logic["registers"], old=reg["read"])
            node = one(logic["nodes"], id=reg["read"])
            if row["initial"] != reg["initial"] or node["name"] != name or node["op"] != "register":
                raise ValueError("register mapping disagrees with model " + name)
            declared[name] = reg["initial"]
            point = dict(zip("xyz", row["storage"], strict=True))
            for phase in phases:
                observed = one(raw["storage"], phase=phase, local=point)
                part = installation["parts"][observed["part"]]
                world = {k: point[k] + part["offset"][k] for k in "xyz"}
                if (observed["world"] != world or observed["source"]["path"] != logic["instance"] + "." + name
                        or observed.get("installedLit") != str(reg["initial"]).lower()
                        or type(observed.get("observedLit")) is not bool):
                    raise ValueError("missing or conflicting physical bulb " + name)
                collected[phase][name] = observed["observedLit"]
                self.names[(part["dimension"], *world.values())] = name
        if len(self.names) != len(declared) or len(raw["storage"]) != len(phases) * len(declared):
            raise ValueError("incomplete storage mapping")
        self.summary = {"status": "recorded", "bits": len(declared), "declared": words(declared),
                        **{phase: words(bits) for phase, bits in collected.items()},
                        "matches": all(bits == declared for bits in collected.values())}
        self.bits = collected["timelineStart"]
        self.events = [e for e in trace.bulbs if e["stage"] == "timeline"]

    def through(self, t):
        if not self.bits:
            return None
        transitions = []
        while self.cursor < len(self.events) and at(self.events[self.cursor]) <= t:
            event = self.events[self.cursor]
            name = self.names[location(event)]
            if self.bits[name] is not flag(event["before"]) or flag(event["after"]) is None:
                raise ValueError("discontinuous bulb events " + name)
            self.bits[name] = flag(event["after"])
            transitions.append({"pin": name, **ref(event)})
            self.cursor += 1
        return {"fromRecordedTransitions": words(self.bits), "changes": transitions}


def literal(expr):
    if expr["op"] == "const":
        value = expr["value"]
        return int(value["value"]) if isinstance(value, dict) else value
    if expr["op"] == "list":
        return [literal(item) for item in expr["items"]]
    if expr["op"] == "index":
        value = literal(expr["target"])
        for index in expr["indices"]:
            value = value[literal(index)]
        return value
    raise ValueError("unsupported frozen literal " + expr["op"])


def assertion(check):
    expr = check["expression"]
    if check["mode"] != "instant" or expr["op"] != "==":
        raise ValueError("prototype expects instantaneous port equality")
    x, y = expr["left"], expr["right"]
    if x["op"] != "value":
        x, y = y, x
    if x["op"] != "value" or "index" in x:
        raise ValueError("not a whole public port")
    return x["port"], literal(y)


def same(a, b):
    return type(a) is type(b) and a == b


def one(rows, **wanted):
    found = [row for row in rows if all(row.get(k) == v for k, v in wanted.items())]
    if len(found) != 1:
        raise ValueError(f"need exactly one {wanted}, got {len(found)}")
    return found[0]


def ref(e):
    return {k: e[k] for k in ("seq", "gt", "phase", "stage", "actionSeq", "before", "after") if k in e}


def drive_rows(trial, trace, preview, gaps):
    rows = []
    if len(trial["actions"]) != len(preview) or set(trace.drives) != set(range(1, len(trial["actions"]) + 1)):
        gaps.append("driveCountOrSequence")
    prior_seq = 0
    for i, a in enumerate(trial["actions"]):
        port, gt, stage = a["port"], a["gt"], a["source"]["reason"]
        wanted = a["data"]["value"]
        p = preview[i] if i < len(preview) else {}
        event = trace.drives.get(i + 1)
        t = gt * 2 + 1
        row = {"actionIndex": i, "stage": stage, "requestedGt": gt, "port": port, "requested": wanted}
        row["sameRequest"] = (a["kind"] == "drive" and p.get("actionIndex") == i and p.get("port") == port
                              and p.get("requestedGt") == gt and p.get("stage") == stage and p.get("phase") == "action"
                              and p.get("strength") == wanted and p.get("value") is flag(wanted))
        if not event:
            row["status"] = "missingDrive"
        else:
            row["server"] = ref(event)
            row["driver"] = trace.level(port, t, 2, stage)
            row["contact"] = trace.level(port, t, 1, stage)
            row["sample"] = trace.level(port, t, 0, stage)
            transitions = [e for e in trace.changes[port] if e.get("actionSeq") == i + 1]
            row["transitions"] = [ref(e) for e in transitions]
            action_ok = (event["seq"] > prior_seq and event.get("port") == port and event["gt"] == gt
                         and event["stage"] == stage and event["phase"] == "action"
                         and location(event) == trace.fixtures[port] and event.get("after") == wanted)
            prior_seq = event["seq"]
            if not row["sameRequest"]:
                row["status"] = "differentRequest"
            elif not action_ok or row["driver"] != wanted:
                row["status"] = "differentDrive"
            elif None in (row["sample"], row["contact"]):
                row["status"] = "missingSample"
            elif any(flag(row[k]) != flag(wanted) for k in ("sample", "contact")):
                row["status"] = "differentContact"
            elif any(e["seq"] <= prior_seq or at(e) != t for e in transitions):
                row["status"] = "differentOrder"
            elif flag(event.get("beforeValues", {}).get(port)) != flag(wanted) and not transitions:
                row["status"] = "missingTransition"
            else:
                row["status"] = "aligned"
        rows.append(row)
    return rows


def stable_inputs(trace, pins, edge_at, window):
    """Recheck the inclusive setup and hold windows in the public boundary samples."""
    start, end = edge_at - 2 * window["setup"], edge_at + 2 * window["hold"]
    findings = []
    for pin in pins:
        sampled = flag(trace.level(pin, edge_at))
        previous = flag(trace.level(pin, start))
        for pos in range(start, end + 1):
            current = flag(trace.level(pin, pos))
            if None in (current, previous, sampled):
                findings.append({"code": "missingSample", "port": pin, **position(pos)})
                break
            if previous != current:
                row = {"code": "SETUP" if pos <= edge_at else "HOLD", "port": pin,
                       **position(pos), "before": previous, "after": current}
                if pos <= edge_at:
                    row.update(requiredGt=window["setup"], availableAfterChangeGt=(edge_at - pos) / 2,
                               lateByGt=(pos - start) / 2)
                findings.append(row)
            previous = current
    return findings


def trial_comparison(index, trial, trace, logic, report, candidate, frozen, timing, acceptance, obs, storage):
    trial_id = trial["id"]
    clock, inputs, outputs = candidate["clock"], candidate["inputs"], candidate["outputs"]
    into = [clock, *inputs]
    gaps = list(trace.gaps)
    preview = {k: [r for r in logic[k] if r["trial"] == trial_id and r["trialIndex"] == index]
               for k in ("drives", "edges", "checkpoints")}
    if (not trace.info.get("complete") or trace.info.get("skipped")
            or any(trace.info.get(k) != trial[k] for k in ("id", "warmup", "duration"))):
        gaps.append("trialIncompleteOrChanged")
    timeline = trace.samples["samples"]
    first, last = -trial["warmup"] * 2, 2 * trial["duration"] + 1
    if len(timeline) != last - first + 1 or any(i not in timeline for i in range(first, last + 1)):
        gaps.append("incompleteBoundaryCoverage")
    coverage = one(report["sampleCoverage"], trial=trial_id)
    if (obs.get("eventCounts", {}).get(trial_id) != trace.event_count
            or not coverage.get("complete") or not coverage.get("eventStreamComplete")):
        gaps.append("incompleteEventCoverage")
    drives = drive_rows(trial, trace, preview["drives"], gaps)
    actual = one(timing["trials"], trial=trial_id)
    original = one(acceptance["trials"], trial=trial_id)
    first_state = one(timing["initialState"]["trials"], trial=trial_id)
    witness = one(first_state["observations"])
    t0 = at(witness["at"])
    levels = trace.bits(into, t0)
    start = trace.bits(outputs, t0)
    native = Model(candidate)
    public = Model(frozen)
    requested = Model(candidate)
    declared = native.evaluate(levels) if None not in levels.values() else None
    initial_known = (start == declared == witness.get("observed") == witness.get("initial")
                     and first_state.get("status") == "PASS")
    initial = {"at": witness["at"], "declaredOutputs": words(declared or {}), "observedOutputs": words(start),
               "matches": initial_known, "coldStart": first_state.get("coldStart"), "unassisted": witness.get("unassisted"),
               "storage": storage.summary}
    if storage.summary.get("matches") is False:
        initial_known = False
    if not initial_known:
        gaps.append("unconfirmedInitialOutputs")
    changes = [e for e in trace.changes[clock] if e["stage"] != "setup" or at(e) < 0]
    rises = [e for e in changes if flag(e["after"]) is True]
    actual_rises = [(at(e), e["seq"]) for e in rises]
    observed_rises = [t for t in range(first + 1, last + 1)
                      if flag(trace.level(clock, t - 1)) is False and flag(trace.level(clock, t)) is True]
    if [t for t, seq in actual_rises] != observed_rises:
        gaps.append("eventAndSampleEdgesDiffer")
    if len(rises) != len(preview["edges"]) or len(rises) != len(actual["cycles"]):
        gaps.append("riseCountChanged")
    edge_rows = []
    known = initial_known and not gaps
    reference_stop = None
    for i, e in enumerate(rises):
        t = at(e)
        cycle = one(actual["cycles"], edge=e_position(e))
        old = one(original["cycles"], edge=e_position(e))
        planned = preview["edges"][i] if i < len(preview["edges"]) else {}
        action = e.get("actionSeq", 0) - 1
        matched = (0 <= action < len(drives) and drives[action]["status"] == "aligned"
                   and planned.get("actionIndex") == action and planned.get("edgeIndex") == i
                   and planned.get("requestedGt") == e["gt"] and planned.get("phase") == position(t)["phase"]
                   and planned.get("stage") == e["stage"] and planned.get("port") == clock)
        values = trace.bits(into, t)
        reported = {p: values[p] for p in inputs}
        event_inputs = {p: flag(e.get("beforeValues", {}).get(p)) for p in inputs}
        if (reported != cycle.get("inputs") or reported != old.get("inputs")
                or event_inputs != reported or None in values.values()
                or any(flag(trace.level(p, t, 1)) != values[p] for p in into)):
            known = False
            gaps.append({"edgeIndex": i, "reason": "edgeInputEvidence"})
        window = timing["windowGt"]
        findings = stable_inputs(trace, inputs, t, window)
        if any(f["code"] == "missingSample" for f in findings):
            gaps.append({"edgeIndex": i, "reason": "incompleteInputWindow"})
        if findings or "outputsStatus" in cycle or "expected" not in cycle:
            known = False
        valid = t + 2 * window["validAfter"]
        sampled = trace.bits(outputs, valid)
        if (at(cycle["validFrom"]) != valid or None in sampled.values()
                or (cycle.get("observed") is not None and sampled != cycle["observed"])):
            gaps.append({"edgeIndex": i, "reason": "validBoundaryEvidence"})
            known = False
        reference = native.evaluate(values, True) if known else None
        prior = public.evaluate(values, True) if known and "expected" in old else None
        if reference is not None and (reference != cycle["expected"] or prior != old.get("expected")):
            gaps.append({"edgeIndex": i, "reason": "referenceAndReportDiffer"})
            known = False
        if not known and reference_stop is None:
            reference_stop = {"edgeIndex": i, "at": position(t), "reason": findings or gaps or "ineligibleNativeCycle"}
        requested_bits = planned.get("inputBits", {})
        if matched and set(requested_bits) == set(into) and None not in requested_bits.values():
            if requested.evaluate(requested_bits, True) != planned.get("outputBits"):
                gaps.append({"edgeIndex": i, "reason": "previewModelOutputs"})
        else:
            matched = False
        edge_rows.append({"edgeIndex": i, "actionIndex": action, "edge": cycle["edge"], "paired": matched,
                          "requestedGt": planned.get("requestedGt"), "requestedInputs": words(requested_bits),
                          "receivedInputs": words(values), "inputMatch": matched and values == requested_bits,
                          "validFrom": position(valid), "ideal": words(planned.get("outputBits", {})),
                          "observed": words(sampled), "candidateOnReceived": words(reference) if reference else None,
                          "frozenOnReceived": words(prior) if prior else None, "windowFindings": findings,
                          "candidateMatches": reference == sampled if reference is not None else None,
                          "frozenMatches": prior == sampled if prior is not None else None})
        bank = storage.through(valid)
        if bank is not None:
            bank["candidateOnReceived"] = native.registers() if reference is not None else None
            bank["sameAtValidFrom"] = bank["fromRecordedTransitions"] == native.registers() if reference is not None else None
            edge_rows[-1]["storage"] = bank
    checks = check_rows(trial, trace, preview["checkpoints"], report, edge_rows, gaps)
    return {"trial": trial_id, "trialIndex": index, "warmupGt": trial["warmup"], "durationGt": trial["duration"],
            "eventCount": trace.event_count, "boundaries": len(timeline), "initial": initial,
            "drives": drives, "edges": edge_rows, "checks": checks, "gaps": gaps, "referenceStop": reference_stop,
            "outputTransitions": {p: [ref(e) for e in trace.changes[p]] for p in outputs},
            "timing": {"windowGt": timing["windowGt"], "observation": timing["observation"],
                       "candidateStatus": actual["status"], "candidateFindings": actual.get("findings", []),
                       "frozenStatus": original["status"], "frozenFindings": original.get("findings", [])}}


def e_position(e):
    return {**position(at(e)), "seq": e["seq"], "nativePhase": e["phase"],
            **{k: e[k] for k in ("world", "dimension", "part", "actionSeq", "requestId", "responseId") if k in e}}


def check_rows(trial, trace, preview, report, edges, gaps):
    details = [r for r in report["checks"] if r.get("trial") == trial["id"] and "mode" in r]
    result = []
    if len(trial["checks"]) != len(details) or len(trial["checks"]) != len(preview):
        gaps.append("checkCountChanged")
    for i, check in enumerate(trial["checks"]):
        p = preview[i] if i < len(preview) else {}
        r = details[i] if i < len(details) else {}
        port, expected = assertion(check)
        gt, stage = check["gt"], check["source"]["reason"]
        t = 2 * gt + 1
        candidates = [e for e in edges if at(e["edge"]) <= t and (stage == "timeline" or e["edge"]["gt"] < 0)]
        edge = candidates[-1] if candidates else None
        number = edge["edgeIndex"] if edge else None
        pins = [k for k in trace.pins if k == port or k.startswith(port + "[")]
        bits = trace.bits(pins, t, stage)
        observed = words(bits).get(port)
        aligned = (p.get("planCheckIndex") == i and p.get("object") == "dut." + port
                   and p.get("stage") == stage == r.get("stage") and p.get("phase") == r.get("phase") == "post"
                   and p.get("requestedGt") == gt == r.get("gt") == r.get("evaluatedGt")
                   and r.get("source") == check["source"] and p.get("source", {}).get("chain") == check["source"]["chain"]
                   and r.get("mode") == p.get("mode") == check["mode"] and set(r.get("ports", [])) == set(pins)
                   and same(expected, p.get("expected")) and p.get("edgeIndex") == number
                   and (edge is None or edge["paired"]))
        ideal = p.get("ideal")
        row = {"planCheckIndex": i, "stage": stage, "gt": gt, "phase": "post", "edgeIndex": number,
               "port": port, "expected": expected, "ideal": ideal, "observed": observed,
               "logicStatus": p.get("status"), "nativeStatus": r.get("status"), "paired": aligned}
        if not aligned or ideal is None or observed is None or None in bits.values():
            row["comparison"] = "unresolved"
            gaps.append({"planCheckIndex": i, "reason": "checkBindingOrSample"})
        else:
            if (p.get("status") != ("match" if same(ideal, expected) else "mismatch")
                    or r.get("status") != ("PASS" if same(observed, expected) else "FAIL")):
                gaps.append({"planCheckIndex": i, "reason": "checkResultsDoNotReproduce"})
            row["comparison"] = "same" if same(ideal, observed) else "different"
        result.append(row)
    return result


def binding(logic, report, scenario, installation, manifest, candidate, frozen, info):
    metadata = manifest["metadata"]
    missing, mismatched = [], []

    def require(key, *values):
        if any(v is None for v in values):
            missing.append(key)
        elif any(not same(values[0], v) for v in values[1:]):
            mismatched.append(key)

    for key in ("runId", "candidateId", "designId", "specId", "planId", "profileId", "semanticRevision", "advancedGt"):
        require(key, info.get(key), report.get(key))
    for key in ("candidateId", "designId", "profileId", "semanticRevision"):
        require("manifest." + key, manifest.get(key), report.get(key))
    for key in ("specId", "candidateId", "planId", "profileId"):
        require("installation." + key, installation.get(key), report.get(key))
    for key in ("designId", "test", "profileId", "semanticRevision"):
        require("logic." + key, logic.get(key), report.get(key))
    deps = scenario["dependencies"]
    require("previewKind", logic.get("kind"), "logic")
    require("previewVerdict", "verdict" in logic and logic["verdict"] is None, True)
    require("previewCompletion", logic.get("complete"), True)
    require("reportCompletion", report.get("complete"), True)
    require("test", scenario["name"], report["test"])
    require("target", scenario["target"], metadata["entry"])
    require("spec", scenario["specId"], report["specId"])
    require("parameters", logic.get("parameters"), metadata.get("parameters"))
    require("testParameters", logic.get("testParameters"), deps.get("testParameters"))
    types = {p["name"].split("[")[0]: p.get("aggregate", p["type"]) for p in deps["portTypes"]}
    require("portTypes", logic.get("portTypes"), types)
    require("revision", logic.get("revision"), report.get("candidateRevision"), metadata.get("revision"))
    require("modelId", logic.get("modelId"), model_id(candidate))
    require("timingWindow", logic["coverage"]["nativeOnly"].get("windowGt"), candidate["windowGt"])
    require("frozenClock", frozen["clock"], candidate["clock"])
    require("trialCount", len(scenario["trials"]), len(installation["trials"]), report.get("runs"))
    summaries = logic.get("trialSummary")
    require("trialSummary", len(summaries) if summaries is not None else None, len(scenario["trials"]))
    for key in ("match", "mismatch", "unresolved"):
        require("preview." + key, logic.get(key), sum(c.get("status") == key for c in logic["checkpoints"]))
    require("preview.unreached", logic.get("unreached"), 0)
    require("preview.checkCount", len(logic["checkpoints"]), sum(len(t["checks"]) for t in scenario["trials"]))
    require("preview.driveCount", len(logic["drives"]), sum(len(t["actions"]) for t in scenario["trials"]))
    # Compare the requested stimuli with the frozen plan before interpreting any
    # physical differences. File offsets can shift when only the DUT is edited.
    requested = [(r["trialIndex"], r["trial"], r["actionIndex"], r["stage"], r["requestedGt"],
                  r["phase"], r["port"], r["strength"], r["value"]) for r in logic["drives"]]
    planned = [(i, t["id"], j, a["source"]["reason"], a["gt"], "action", a["port"],
                a["data"]["value"], flag(a["data"]["value"]))
               for i, t in enumerate(scenario["trials"]) for j, a in enumerate(t["actions"])]
    require("preview.stimulus", requested, planned)
    preview_checks = [(r["trialIndex"], r["trial"], r["planCheckIndex"], r["stage"], r["requestedGt"],
                       r["phase"], r["mode"], r["object"], r.get("operator"), r["expected"])
                      for r in logic["checkpoints"]]
    planned_checks = [(i, t["id"], j, c["source"]["reason"], c["gt"], "post", c["mode"], "dut." + port, "==", value)
                      for i, t in enumerate(scenario["trials"]) for j, c in enumerate(t["checks"])
                      for port, value in [assertion(c)]]
    require("preview.assertions", preview_checks, planned_checks)
    for i, trial in enumerate(scenario["trials"]):
        policy = deps["inputPolicy"]["trials"][trial["id"]]
        require("inputPolicy", policy["mode"], "fixed")
        active = installation["trials"][i]
        for key in ("id", "warmup", "duration", "actions"):
            require(f"trial[{i}].{key}", trial[key], active[key])
        if summaries and i < len(summaries):
            summary = summaries[i]
            for key, other in (("id", "trial"), ("warmup", "warmupGt"), ("duration", "durationGt")):
                require(f"logicTrial[{i}].{key}", trial[key], summary[other])
            require(f"logicTrial[{i}].trialIndex", summary.get("trialIndex"), i)
            require(f"logicTrial[{i}].actions", summary.get("plannedActions"), len(trial["actions"]))
            require(f"logicTrial[{i}].checks", summary.get("plannedChecks"), len(trial["checks"]))
    return {"status": "mismatch" if mismatched else "partial" if missing else "verified",
            "missing": missing, "mismatched": mismatched, "test": report["test"], "designId": report["designId"],
            "specId": report["specId"], "candidateId": report["candidateId"], "profileId": report["profileId"],
            "semanticRevision": report["semanticRevision"], "candidateRevision": report["candidateRevision"],
            "specRevision": report.get("specRevision"), "planId": report["planId"], "logicJobId": logic.get("jobId"),
            "previewModelId": logic.get("modelId"), "candidateModelId": model_id(candidate),
            "frozenModelId": model_id(frozen)}


def summarize(out):
    def items(section):
        return [dict(trial=t["trial"], **r) for t in out["trials"] for r in t[section]]
    checks, drives, edges = (items(k) for k in ("checks", "drives", "edges"))
    logic = [r for r in checks if r["logicStatus"] == "mismatch"]
    native = [r for r in checks if r["nativeStatus"] == "FAIL"]
    different = [r for r in checks if r["comparison"] == "different"]
    timing = [dict(trial=t["trial"], **f) for t in out["trials"] for f in t["timing"]["candidateFindings"]]
    original = [dict(trial=t["trial"], **f) for t in out["trials"] for f in t["timing"]["frozenFindings"]]
    signals = [r for r in drives if r["status"] != "aligned"]
    physical = [r for r in edges if r["candidateMatches"] is False]
    input_differences = [r for r in edges if not r["inputMatch"]]
    windows = [{"trial": e["trial"], "edgeIndex": e["edgeIndex"], "edge": e["edge"], **f}
               for e in edges for f in e["windowFindings"] if f["code"] in ("SETUP", "HOLD")]
    out["counts"] = {"trials": len(out["trials"]), "drives": len(drives), "driveDifferences": len(signals),
                     "edges": len(edges), "edgeInputDifferences": len(input_differences),
                     "candidateEdgesCompared": sum(r["candidateMatches"] is not None for r in edges),
                     "candidateOutputDifferences": len(physical), "checks": len(checks),
                     "unresolved": sum(r["comparison"] == "unresolved" for r in checks),
                     "logicMismatches": len(logic), "nativeMismatches": len(native),
                     "valueDifferences": len(different), "inputWindowViolations": len(windows),
                     "candidateFindings": len(timing), "frozenFindings": len(original)}
    for key, rows in (("firstLogicMismatch", logic), ("firstNativeMismatch", native), ("firstValueDifference", different),
                      ("firstDriveDifference", signals), ("firstInputDifference", input_differences),
                      ("firstCandidateOutputDifference", physical), ("firstCandidateFinding", timing),
                      ("firstFrozenFinding", original), ("firstWindowViolation", windows)):
        out[key] = rows[0] if rows else None
    classes = []
    if out["binding"]["status"] != "verified" or out["gaps"] or any(t["gaps"] for t in out["trials"]):
        classes.append("evidenceGap")
    if signals or input_differences:
        classes.append("inputDifference")
    if physical:
        classes.append("candidateOutputDifference")
    if windows:
        classes.append("inputTimingViolation")
    if different:
        classes.append("previewObservedDifference")
    if any(r["comparison"] == "same" and r["logicStatus"] == "mismatch" and r["nativeStatus"] == "FAIL" for r in checks):
        classes.append("sharedValueMismatch")
    if not windows and any(t["timing"]["candidateStatus"] != "PASS" for t in out["trials"]):
        classes.append("candidateTimingOrOutputFinding")
    if any(t["timing"]["frozenStatus"] != "PASS" for t in out["trials"]):
        classes.append("frozenContractFinding")
    if not classes and out["native"]["status"] != "PASS":
        classes.append("otherNativeFinding")
    if not classes and checks:
        classes.append("checkedValuesAgree")
    out["classification"] = classes
    return out


def compare(logic, directory):
    report = load(directory / "report.json")
    scenario = load(directory / "scenario.json")
    installation = load(directory / "installation.json")
    manifest = blueprint(directory / "candidate.rsbp")
    candidate = one(manifest["metadata"]["logicContracts"], instance="")
    timing = one(report["obligations"], operation="timing", scope="PUBLIC", path="")
    acceptance = one(report["obligations"], operation="timing", scope="ACCEPTANCE", path="")
    frozen = one(scenario["dependencies"]["obligations"], operation="timing", path="")["model"]
    if timing.get("model") != candidate or acceptance.get("model") != frozen:
        raise ValueError("report equations disagree with the candidate or frozen specification")
    source, info, traces = observations(directory, installation, candidate["clock"])
    bound = binding(logic, report, scenario, installation, manifest, candidate, frozen, info)
    out = {"format": "rsl.prototype.comparison/1", "binding": bound,
           "native": {"runId": report["runId"], "status": report["status"], "trace": source,
                      "advancedGt": report["advancedGt"], "assertionStatus": report.get("assertionStatus")},
           "gaps": [], "trials": []}
    if bound["status"] != "verified" or len(traces) != len(scenario["trials"]):
        out["gaps"].append("unverifiedBindingOrTrialCount")
        return summarize(out)
    for i, trial in enumerate(scenario["trials"]):
        storage = Storage(info, traces[i], manifest, installation, candidate)
        out["trials"].append(trial_comparison(i, trial, traces[i], logic, report, candidate, frozen,
                                              timing, acceptance, info, storage))
    return summarize(out)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("preview", type=Path)
    parser.add_argument("run", type=Path)
    parser.add_argument("--out", required=True, type=Path)
    args = parser.parse_args()
    try:
        out = compare(load(args.preview), args.run)
    except (KeyError, IndexError, ValueError, TypeError, OSError, EOFError, zipfile.BadZipFile) as exc:
        out = {"format": "rsl.prototype.comparison/1", "classification": ["evidenceGap"],
               "gaps": [f"{type(exc).__name__}: {exc}"], "trials": []}
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(out, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({k: out.get(k) for k in ("native", "classification", "counts", "gaps")}, ensure_ascii=False))
    return 2 if "evidenceGap" in out["classification"] else 0


if __name__ == "__main__":
    raise SystemExit(main())
