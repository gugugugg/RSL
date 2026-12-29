"""Re-read the engine controls. The feedback contact is deliberately held high."""

from collections import defaultdict
from pathlib import Path
import json
import sys
import xml.etree.ElementTree as ET


def check(value, message):
    if not value:
        raise ValueError(message)


def read(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def observe(folder, name, profile):
    data = read(folder / "runs" / name / "observations.json")
    plan = read(folder / "inputs" / name / "scenario.json")
    check(data["specId"] == plan["specId"] and data["profileId"] == profile["profileId"]
          and data["profileCheck"]["identical"] and data["site"]["status"] == "PASS", name)
    return data


def boundary(gt, phase):
    return gt - (phase == "pre")


def power_control(data):
    sweep, reset, cleanup, idle = data["trials"]
    check([t["id"] for t in data["trials"]] == ["sweep", "reset", "cleanup", "unconnected"], "trials")
    analogue = {"strength", "turned", "feedback"}
    check("minecraft:target" in data["profileCheck"]["references"]
          and set(data["powerDrivers"]["ports"]) == analogue, "target reference")
    for trial, names in ((sweep, analogue), (reset, analogue), (cleanup, {"strength"}), (idle, set())):
        fixtures = trial.get("powerFixtures", [])
        check({f["port"] for f in fixtures} == names, "installed fixtures")
        for f in fixtures:
            check(f["signal"] == 0 and f["actualState"] == "Block{minecraft:target}[power=0]"
                  and data["ports"][f["port"]]["drive"] == f["world"], "initial source")
    for trial in (sweep, reset):
        check(len(trial["driveReadbacks"]) == 41, "missing readback")
        for r in trial["driveReadbacks"]:
            name = r["port"]
            event = trial["events"][r["requestSeq"] - 1]
            check(event["kind"] == "drive" and event["port"] == name and event["gt"] == r["gt"]
                  and event["after"] == r["requested"] == r["driver"]
                  and r["contact"] == (15 if name == "feedback" else r["driver"])
                  and r["nativeTime"] == trial["nativeT0"] + r["gt"]
                  and r["driverWorld"] == event["world"] == data["ports"][name]["drive"]
                  and r["contactWorld"] == data["ports"][name]["world"], r)
        check([r["contact"] for r in trial["driveReadbacks"] if r["gt"] == 47] == [2, 11, 0, 15, 7],
              "same-tick actions")
        check(len(trial["samples"]) == 106, "sweep boundaries")
        for sample in trial["samples"]:
            t = boundary(sample["gt"], sample["phase"])
            strength = 0 if t < 0 else t - 1 if 1 <= t <= 16 else 7
            turned = 0 if t < 0 or t > 16 else 7 if t == 0 else 16 - t
            digital = 15 if 0 <= t < 17 else 0
            check(sample["drivers"] == dict(strength=strength, turned=turned, feedback=7 if t >= 0 else 0,
                                            digital=digital, bit=digital), sample)
            check(sample["values"] == dict(strength=strength, turned=turned, feedback=15,
                                           weaker=max(0, strength-1), digital=digital, bit=digital), sample)
    check(sweep["samples"] == reset["samples"] and sweep["events"] == reset["events"], "fresh installation")
    check(not cleanup["events"] and not cleanup.get("driveReadbacks"), "teardown mixed into measurement")
    a, b, done = data["teardown"]
    check(done["complete"] and done["trial"] == "cleanup", "teardown incomplete")
    for gt, item, value in ((0, a, 7), (1, b, 0)):
        r = item["driveReadback"]
        check(r["phase"] == "teardown" and r["gt"] == gt and r["driver"] == r["contact"] == value
              and r["nativeTime"] == cleanup["nativeT0"] + cleanup["duration"] + gt, r)
    empty = [s for s in data["spatialSamples"] if s["trial"] == idle["id"]]
    check(len(empty) == 60 and {s["block"] for s in empty} == {"minecraft:air", "minecraft:redstone_wire"}
          and all(not analogue.intersection(s["drivers"]) for s in idle["samples"]), "leaked fixture")
    print("Power: 2 × 41 drive readbacks, 7→6 dust, 7→15 feedback, 2 cleanup readbacks, no leftover sources")


def support_control(data, profile, pulse):
    name = "remove" if pulse else "idle"
    origin = {tuple(c["world"][axis] for axis in "xyz"): c["block"] for c in data["cells"]}
    history = defaultdict(list)
    for s in data["spatialSamples"]:
        block = origin[tuple(s["world"][axis] for axis in "xyz")]
        check(s["loaded"] and s["trial"] == name, s)
        history[block].append(s)
    check(len(history) == 43 and all(len(h) == 66 for h in history.values()), "support samples")
    fixed = {"minecraft:" + p for p in data["ports"]}
    check(len(fixed) == 40 and fixed == set(history) - {"minecraft:water", "minecraft:lava", "minecraft:sand"},
          "support groups")
    for block in fixed:
        rule = profile["catalog"]["blocks"][block]
        check(rule["support"] == "none" and rule["rules"]["support"] == "STATIC", block)
        allowed = {block}
        if pulse and block in {"minecraft:piston", "minecraft:sticky_piston"}:
            allowed.add("minecraft:moving_piston")
        check({s["block"] for s in history[block]} == allowed and history[block][-1]["block"] == block, block)
    for s in data["trials"][0]["samples"]:
        expected = 15 if pulse and 0 <= boundary(s["gt"], s["phase"]) < 4 else 0
        check(len(s["drivers"]) == 40 and set(s["drivers"].values()) == {expected}, "support drive")
    for tick, material in ((2, "sand"), (5, "water"), (30, "lava")):
        block = "minecraft:" + material
        h = history[block]
        check(h[0]["block"] == block and next(s["gt"] for s in h if s["block"] == "minecraft:air") == tick,
              material)
    bulb = history["minecraft:waxed_copper_bulb"]
    expected = "true" if pulse else "false"
    check(bulb[0]["state"]["lit"] == "false" and bulb[1]["state"]["powered"] == expected
          and bulb[9]["state"] == dict(lit=expected, powered="false"), "waxed copper bulb")
    print(f"{name}: 40 free-standing blocks, suspended sand and flowing water/lava controls, 43 × 66 samples")


def rejected_control(root, target):
    folder = root / "runs" / "unsupported"
    check(read(folder / "profile-check.json")["running"] == target["profileId"]
          and read(folder / "site.json")["status"] == "PASS", "unrelated profile or site failure")
    failure, = ET.parse(folder / "gametest.xml").findall(".//failure")
    expected = "Installation failed: unsupported at BlockPos{x=0, y=81, z=0}"
    check(expected in failure.get("message") and not (folder / "observations.json").exists(), "missing support")
    print("No support: expected installation failure at (0, 81, 0), no trial observations")


if __name__ == "__main__":
    controls = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parent
    target = read(Path(sys.argv[2]) if len(sys.argv) > 2 else controls.parent / "profile" / "profile.json")
    source = target["catalog"]["blocks"]["minecraft:target"]
    check(source["defaults"]["power"] == "0" and source["properties"]["power"] == list(map(str, range(16))),
          "target domain")
    power_control(observe(controls, "power", target))
    for mode in ("idle", "remove"):
        support_control(observe(controls, mode, target), target, mode == "remove")
    if len(sys.argv) == 1 or len(sys.argv) > 3:
        rejected_control(Path(sys.argv[3]) if len(sys.argv) > 3 else controls / "no-support", target)
