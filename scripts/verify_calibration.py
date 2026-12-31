"""Read the paired GameTest traces. Probe-off comparisons use only operations and boundary samples."""

import argparse
import csv
import json
import xml.etree.ElementTree as ET
import zipfile
from collections import Counter
from itertools import zip_longest
from pathlib import Path
from observations import read_original


MODES = ("reference-on", "runner-on", "reference-off", "runner-off")
POSES = {"original": ("+X", 0, 0), "east-inside": ("+X", 6, 6), "east-edge": ("+X", 14, 6),
         "south-inside": ("+Z", 6, 6), "south-edge": ("+Z", 6, 14)}
PHASES = ("tick", "pre", "action", "post")
TICKS = range(-12, 13)
REVISION = "rsl-1.0-draft.2"


def read(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def rows(path):
    with path.open(encoding="utf-8-sig", newline="") as stream:
        return list(csv.DictReader(stream, delimiter="\t"))


def xyz(point):
    return tuple(int(point[a]) for a in "xyz")


def position(row):
    return dict(zip("xyz", xyz(row)))


def require(condition, message):
    if not condition:
        raise ValueError(message)


def check_gametest(folder):
    test = ET.parse(folder / "gametest.xml")
    cases = [t for t in test.iter("testcase") if t.get("name") == "rsl_probe:rsl_tests_measurement"]
    require(len(cases) == 1 and cases[0].find("skipped") is None
            and not test.findall(".//failure") and not test.findall(".//error"), f"{folder.name} GameTest 未通过")


def positions(pose):
    """World coordinates derived independently of the blueprint and its reported port labels."""
    axis, x, z = POSES[pose["id"]]
    require(pose["axis"] == axis and xyz(pose["mount"]) == (x, 80, z), "位置或朝向不符")
    result = {}
    for lane, offset in (("A", 0), ("B", 2)):
        for i, name in enumerate(("drive", "in", "head", "tail", "out"), -1):
            dx, dz = (i, offset) if axis == "+X" else (-offset, i)
            result[name + lane] = dict(x=x + dx, y=81, z=z + dz)
    return result


def drive_requests(points):
    return [dict(gt=gt, phase="action", kind="drive", world=points["drive" + lane], port="in" + lane,
                 block="minecraft:" + block, before=0, after=power)
            for gt, power, block in ((-12, 0, "air"), (0, 15, "redstone_block")) for lane in "AB"]


def reference_event(row, labels):
    name = labels.get(xyz(row), "?")
    port = name.replace("drive", "in")
    require(port.endswith(row["row"]), f"参照事件行与坐标不符 {row}")
    kind = row["kind"]
    event = dict(seq=int(row["seq"]), gt=int(row["gt"]), phase=row["phase"], kind=kind,
                 world=position(row), port=port)
    if kind == "dispatch":
        return event | {"block": "minecraft:" + row["old"]}
    values = {"false": 0, "true": 15, **{str(i): i for i in range(16)}}
    old, new = values[row["old"]], values[row["new"]]
    block = {"power": "redstone_wire", "repeater": "repeater", "drive": "redstone_block" if new else "air"}
    return event | dict(before=old, after=new, block="minecraft:" + block[kind])


def reference(folder, points, chunks):
    info = read(folder / "summary.json")
    labels = {xyz(p): name for name, p in points.items()}
    events = [reference_event(row, labels) for row in rows(folder / "events.rsev")]
    cells = [dict(world=position(row), actualState=row["actualState"]) for row in rows(folder / "installation.tsv")]
    raw = rows(folder / "chunks.tsv")
    require(Counter((int(r["gt"]), int(r["chunkX"]), int(r["chunkZ"])) for r in raw) ==
            Counter((gt, x, z) for gt in TICKS for x, z in chunks) and
            all(r[k] == "true" for r in raw for k in ("forced", "blockTicking", "entityTicking")),
            "参照区块未保持加载或缺少逐刻读回")
    setup, body = rows(folder / "setup.tsv"), rows(folder / "states.tsv")
    require(setup[-1] == body[0] and body[0]["phase"] == "pre" and int(body[0]["gt"]) == 0,
            "预热末样与 T0 不一致")
    samples = []
    for r in setup[:-1] + body:
        values = {p: int(r[p]) * (15 if p.startswith(("head", "tail")) else 1)
                  for p in points if not p.startswith("drive")}
        drivers = {"in" + lane: 15 * int(r["drive" + lane]) for lane in "AB"}
        samples.append(dict(gt=int(r["gt"]), phase=r["phase"], values=values, drivers=drivers))
    return info, info["nativeT0"], cells, events, samples


def runner(folder, points, chunks, manifest, plan):
    info = read_original(folder)
    trial, = info["trials"]
    require(info["specId"] == plan["specId"] and info["mounts"] == plan["mounts"] and
            all(info[k] == manifest[k] for k in ("candidateId", "designId", "profileId")), "运行器候选或规格不一致")
    check = info["profileCheck"]
    require(check["identical"] and check["compiled"] == check["running"] == info["profileId"],
            "运行器实服档案与蓝图不一致")
    ports = info["ports"]
    actual = {name: p["world"] for name, p in ports.items()}
    actual.update({"drive" + name[-1]: p["drive"] for name, p in ports.items() if "drive" in p})
    require(actual == points, "运行器端口或驱动位置不符")
    require(info["chunkMode"] == "loaded" and
            info["chunkActivity"] == [dict(trial=trial["id"], gt=-12, phase="pre",
                                           dimension=info["dimension"], chunks=trial["chunks"])] and
            {(c["x"], c["z"]) for c in trial["chunks"]} == chunks and
            all(c[k] for c in trial["chunks"] for k in ("forced", "blockTicking", "entityTicking", "loaded")),
            "运行器区块条件变动或与参照不符")
    cells = [dict(world=c["world"], actualState=c["actualState"]) for c in info["cells"]]
    events, samples = trial["events"], trial["samples"]
    if plan["dependencies"].get("contractFormat") == 2:
        require(trial["complete"] and trial["warmup"] == trial["duration"] == 12 and info["advancedGt"] == 24,
                "准备与正文实际推进数不符")
        expected = drive_requests(points)
        reads = trial["driveReadbacks"]
        require(len(reads) == len(expected), "缺少独立驱动读回")
        for n, (row, request) in enumerate(zip(reads, expected), 1):
            gt, port, power = request["gt"], request["port"], request["after"]
            require(row["order"] == row["actionSeq"] == n and row["status"] == "APPLIED" and
                    row["stage"] == ("setup" if gt < 0 else "timeline") and row["phase"] == "action" and
                    row["driverWorld"] == request["world"] and row["contactWorld"] == points[port] and
                    row["requestedPort"] == row["port"] == port and
                    row["requested"] == row["driver"] == row["contact"] == power and
                    row["gt"] == row["effectiveGt"] == gt and
                    row["nativeTime"] == row["effectiveNativeTime"] == trial["nativeT0"] + gt,
                    f"第 {n} 项驱动没有在预计的原生时刻生效")
        # The hand-built reference records events in coordinates relative to T0.
        # Validate the extra native fields before projecting both streams onto that schema.
        names = ("seq", "gt", "phase", "kind", "world", "port", "block", "before", "after")
        joint = []
        for e in events:
            stage = "setup" if e["gt"] < 0 else "timeline"
            require(e["stage"] == stage and e["dimension"] == info["dimension"] and
                    e["nativeTime"] == trial["nativeT0"] + e["gt"], f"事件 {e['seq']} 的世界、阶段或原生时刻不一致")
            joint.append({k: e[k] for k in names if k in e})
        events = joint
        for s in samples:
            require(all(s["contacts"][k] == s["values"][k] for k in s["contacts"].keys() & s["values"].keys()),
                    "触点与电平读回不符")
        samples = [{k: s[k] for k in ("gt", "phase", "values", "drivers")} for s in samples]
    return info, trial["nativeT0"], cells, events, samples


def first_rise(samples, port):
    active = [s for s in samples if s["gt"] >= 0]
    for a, b in zip(active, active[1:]):
        if a["values"][port] == 0 and b["values"][port] > 0:
            return dict(gt=b["gt"], phase=b["phase"])
    return None


def check_boundaries(samples):
    for sample in samples:
        gt, phase = sample["gt"], sample["phase"]
        active = gt > 0 or gt == 0 and phase == "post"
        drivers = {"in" + row: 15 if active else 0 for row in "AB"}
        values = dict(drivers)
        for row, delay in (("A", 8), ("B", 10)):
            values["head" + row] = 15 if gt >= 4 else 0
            values["tail" + row] = values["out" + row] = 15 if gt >= delay else 0
        if sample["values"] != values or sample["drivers"] != drivers:
            return f"首个异常读回位于 {phase}({gt})"
    return None


def check_events(events, samples):
    """Replay committed changes in callback order and compare against the independent level reads."""
    index = 0
    values = dict(samples[0]["values"])
    drivers = dict(samples[0]["drivers"])
    pending = set()
    for sample in samples:
        gt, boundary = sample["gt"], sample["phase"]
        phase = "tick" if boundary == "pre" else "action"
        while index < len(events) and (events[index]["gt"], events[index]["phase"]) == (gt, phase):
            event = events[index]
            index += 1
            port, kind = event["port"], event["kind"]
            if kind == "dispatch":
                pending.add(port)
                continue
            if kind == "repeater":
                if port not in pending:
                    return f"事件 {index} 的中继器变化没有先行调度"
                pending.remove(port)
            levels = drivers if kind == "drive" else values
            if levels[port] != event["before"]:
                return f"事件 {index} 的原电平与前序记录不符"
            if kind == "power" and port in drivers and drivers[port] != event["after"]:
                return f"事件 {index} 的输入变化与驱动次序不符"
            levels[port] = event["after"]
        if pending or values != sample["values"] or drivers != sample["drivers"]:
            return f"事件回放与独立读回首次不符于 {boundary}({gt})"
    if index != len(events):
        return f"事件 {index + 1} 未处于记录的采样区间"
    return None


def read_run(root, pose, mode, profile_id, seed, manifest, plan):
    run_id = pose["id"] + "-" + mode
    folder = root / run_id
    points = positions(pose)
    chunks = {(p["x"] // 16, p["z"] // 16) for p in points.values()}
    enabled = mode.endswith("-on")
    probes = read(folder / "probes.json")
    require(probes == dict(enabled=enabled, blockDispatch=enabled, sectionWrite=enabled),
            f"{run_id} 实际探针与要求不符 {probes}")
    execution = read(folder / "execution.json")
    require(execution["mode"] == mode and execution["runId"] == run_id, f"{run_id} 启动记录不符")
    check_gametest(folder)
    if mode.startswith("reference"):
        info, origin, cells, events, samples = reference(folder, points, chunks)
        require(info["role"] == "reference" and info["status"] in ("PASS", "FAIL")
                and info["mount"] == pose["mount"] and info["probes"] == enabled
                and info["direction"] == {"+X": "east", "+Z": "south"}[pose["axis"]]
                and info["warmupGt"] == info["endGt"] == 12, f"{run_id} 参照设置有误")
    else:
        info, origin, cells, events, samples = runner(folder, points, chunks, manifest, plan)
    require(type(origin) is int and info["profileId"] == profile_id and info["runId"] == run_id and
            info["seed"] == execution["seed"] == seed and info["dimension"] == "minecraft:overworld" and
            info["minecraft"] == execution["minecraft"] == "26.4.1", f"{run_id} 目标环境不一致")
    actions = [{k: v for k, v in e.items() if k != "seq"} for e in events if e["kind"] == "drive"]
    issues = []
    if info.get("status") == "FAIL":
        issues.append(info["error"])
    expected = {(p["x"], y, p["z"]) for name, p in points.items() if not name.startswith("drive") for y in (80, 81)}
    if len(cells) != 16 or {xyz(c["world"]) for c in cells} != expected:
        issues.append("实际安装格数或位置不符")
    if actions != drive_requests(points):
        issues.append("两路驱动操作与预定次序或位置不符")
    counts = Counter(e["kind"] for e in events)
    if counts != (Counter(drive=4, dispatch=4, power=4, repeater=4) if enabled else Counter(drive=4)):
        issues.append("事件种类或数量不符")
    if [e["seq"] for e in events] != list(range(1, len(events) + 1)):
        issues.append("事件序号不连续")
    if [(s["gt"], s["phase"]) for s in samples] != [(t, p) for t in TICKS for p in ("pre", "post")]:
        issues.append("边界样本缺失或次序错误")
    if issue := check_boundaries(samples):
        issues.append(issue)
    if enabled and samples and (issue := check_events(events, samples)):
        issues.append(issue)
    rises = {key: first_rise(samples, key) for key in ("inA", "inB", "outA", "outB")}
    summary = dict(runId=run_id, nativeT0=origin, events=counts, boundaries=len(samples), firstRise=rises)
    if "planId" in info:
        summary["planId"] = info["planId"]
    if issues:
        summary["issues"] = issues
    return dict(summary=summary, installation=sorted(cells, key=lambda c: xyz(c["world"])),
                events=events, operations=actions, samples=samples)


def compare(left, right, full):
    """Compare native order within each recording. Off runs have no dispatch or wire events to align."""
    channels = ("installation", "events" if full else "operations", "samples")
    differences = []
    for channel in channels:
        for index, (a, b) in enumerate(zip_longest(left[channel], right[channel]), 1):
            if a == b:
                continue
            at = min(((row["gt"], PHASES.index(row["phase"])) for row in (a, b) if row and "gt" in row),
                     default=(-12, -1))
            detail = dict(channel=channel, row=index, left=a, right=b)
            if at[1] >= 0:
                detail.update(gt=at[0], phase=PHASES[at[1]])
                for label, run, row in (("left", left, a), ("right", right, b)):
                    if row:
                        detail[label + "NativeTime"] = run["summary"]["nativeT0"] + row["gt"]
            differences.append((at, detail))
            break
    first = min(differences, key=lambda entry: entry[0])[1] if differences else None
    boundary = next((detail for _, detail in differences if detail["channel"] == "samples"), None)
    return dict(left=left["summary"]["runId"], right=right["summary"]["runId"],
                boundaries=len(left["samples"]), operations=len(left["operations"]),
                eventOrder="COMPARED" if full else "UNOBSERVABLE", firstDifference=first,
                firstBoundaryDifference=boundary)


def verify_pose(root, pose, profile_id, seed):
    folder = root / "profile" / pose["id"]
    require(read(folder / "pose.json") == pose, "物理位置描述不一致")
    with zipfile.ZipFile(folder / "candidate.rsbp") as archive:
        manifest = json.loads(archive.read("manifest.json"))
    plan = read(folder / "scenario.json")
    metadata, dependencies = manifest["metadata"], plan["dependencies"]
    require(manifest["semanticRevision"] == metadata["semanticRevision"] == dependencies["semanticRevision"] == REVISION,
            "语义修订不一致")
    require(manifest["compilerVersion"] == metadata["compiler"] == dependencies["compiler"] and
            metadata["compilerBuild"] == dependencies["compilerBuild"] and
            manifest["profileId"] == dependencies["profileId"] == profile_id, "编译器或档案标识不一致")
    require(metadata["fixture"] == dependencies["fixture"] == pose, "候选或规格位置与参照不一致")
    require(plan["mounts"] == {"main": pose["mount"]}, "试验挂点不一致")
    trial, = plan["trials"]
    require(trial["duration"] == trial["warmup"] == 12 and
            [(a["gt"], a["kind"], a["port"], a["data"]["value"]) for a in trial["actions"]] ==
            [(d["gt"], d["kind"], d["port"], d["after"]) for d in drive_requests(positions(pose))],
            "驱动计划或观测窗口与手工参照不一致")
    runs = {mode: read_run(root, pose, mode, profile_id, seed, manifest, plan) for mode in MODES}
    require(runs["runner-on"]["summary"]["planId"] == runs["runner-off"]["summary"]["planId"],
            "开关探针后运行计划改变")
    matches = {
        "bothEnabled": compare(runs["reference-on"], runs["runner-on"], True),
        "bothDisabled": compare(runs["reference-off"], runs["runner-off"], False),
        "referenceProbeEffect": compare(runs["reference-off"], runs["reference-on"], False),
        "runnerProbeEffect": compare(runs["runner-off"], runs["runner-on"], False),
    }
    summary = {key: r["summary"] for key, r in runs.items()}
    good = not any("issues" in r for r in summary.values()) and not any(d["firstDifference"] for d in matches.values())
    return dict(status="PASS" if good else "FAIL", pose=pose, candidateId=manifest["candidateId"],
                specId=plan["specId"], runs=summary, comparisons=matches)


def verify(root):
    profile = root / "profile"
    snapshot = read(profile / "profile.json")
    profile_id, catalog = snapshot["profileId"], snapshot["catalog"]
    export = read(profile / "execution.json")
    check_gametest(profile)
    require(export["mode"] == "calibration-profile" and export["runId"] == "profile"
            and export["minecraft"] == catalog["minecraft"],
            "档案导出记录与运行环境不一致")
    seed = export["seed"]
    settings = catalog["configuration"]
    conditions = {k: settings[k] for k in ("difficulty", "simulationDistance", "maxChainedNeighborUpdates",
                                           "gamerule.minecraft:spawn_mobs", "gamerule.minecraft:random_tick_speed")}
    environment = dict(minecraft=catalog["minecraft"], loader=catalog["loader"], packs=catalog["packs"],
                       features=[k[8:] for k, v in settings.items() if k.startswith("feature.") and v == "true"],
                       fabricAPI=catalog["mods"]["fabric-api"], settings=conditions)
    poses = read(profile / "poses.json")
    require(Counter(p["id"] for p in poses) == Counter(POSES.keys()), "朝向与区块对照组不完整")
    cases = {}
    for pose in poses:
        try:
            cases[pose["id"]] = verify_pose(root, pose, profile_id, seed)
        except (OSError, ValueError, KeyError, IndexError, ET.ParseError, zipfile.BadZipFile) as exc:
            cases[pose["id"]] = dict(status="INCONCLUSIVE", error=str(exc))
    outcomes = Counter(c["status"] for c in cases.values())
    status = "FAIL" if outcomes["FAIL"] else "INCONCLUSIVE" if outcomes["INCONCLUSIVE"] else "PASS"
    return dict(status=status, semanticRevision=REVISION, profileId=profile_id, seed=seed,
                environment=environment, cases=cases)


def main():
    parser = argparse.ArgumentParser(description="逐事件和逐边界复核 R111 测量。默认只读。")
    parser.add_argument("results", type=Path)
    parser.add_argument("--write", action="store_true", help="在新的一批结果中保存汇总")
    args = parser.parse_args()
    result = verify(args.results)
    summary = args.results / "comparison.json"
    for name, case in result["cases"].items():
        print(name, case["status"], case.get("error", ""))
        for row in case.get("comparisons", {}).values():
            if row["firstDifference"]:
                print(json.dumps(row, ensure_ascii=False))
    if args.write:
        with summary.open("x", encoding="utf-8") as stream:
            json.dump(result, stream, indent=2, ensure_ascii=False)
            stream.write("\n")
    elif summary.exists() and read(summary) != result:
        raise SystemExit("保存的汇总与原始记录重算结果不一致")
    if result["status"] != "PASS":
        raise SystemExit(1)


if __name__ == "__main__":
    main()
