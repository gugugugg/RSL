"""Compile and inspect a physical installation with a local distribution and its offline native engine."""
from __future__ import annotations

import argparse
from collections import Counter
import json
import os
from pathlib import Path
import shutil
import subprocess

from verify import BASE, find_jdk, read, write


def verify_freight(out, report):
    run = out / "native" / report["runId"]
    raw = json.loads(read(run / "observations.json"))
    for field in ("candidateId", "profileId", "specId", "designId", "runId"):
        if raw[field] != report[field]:
            raise AssertionError(f"原生运行和报告不匹配，检查 {field}")
    if not report["complete"] or len(report["checks"]) != 6 or any(r["status"] != "PASS" for r in report["checks"]):
        raise AssertionError("6 条原生断言必须全部通过")
    trials = raw["initialContentsByTrial"]
    if len(trials) != 1 or len(trials[0]) != 6:
        raise AssertionError("应有两个木桶、两辆矿车和两个掉落物")
    installed = trials[0]
    entities = {r["name"]: r for r in installed if r["kind"] == "entity"}
    barrels = {tuple(r["world"][axis] for axis in "xyz"): r for r in installed if r["kind"] == "blockEntity"}
    if len({r["uuid"] for r in entities.values()}) != 4:
        raise AssertionError("实体 UUID 必须独立")
    if set(barrels) != {(10, 81, -4), (-6, 81, 4)}:
        raise AssertionError("木桶落点不一致")

    def inventory(row, expected):
        actual = [(r["slot"], r["id"], r["count"], r.get("components", {})) for r in row["inventory"]]
        if sorted(actual) != sorted(expected):
            raise AssertionError(f"槽位内容不符，实测 {actual}")
    for row in barrels.values():
        if row["id"] != "minecraft:barrel":
            raise AssertionError("错误的容器")
        inventory(row, [(3, "minecraft:iron_ingot", 65, {"minecraft:max_stack_size": 80}),
                        (12, "minecraft:emerald", 8, {})])

    for name, x, z, direction, yaw in (("east", 8.5, -1.5, -1, 0), ("west.hold", -7.5, 2.5, 1, -180)):
        cart, parcel = entities[name + ".cart"], entities[name + ".parcel"]
        if cart["id"] != "minecraft:hopper_minecart" or cart["world"] != [x, 81.0625, z]:
            raise AssertionError(f"{name} 矿车位置不一致")
        if cart["velocity"] != [0, 0, direction] or (cart["yaw"] - yaw) % 360 or cart["pitch"] != 0:
            raise AssertionError(f"{name} 矿车方向或速度不符")
        inventory(cart, [(0, "minecraft:copper_ingot", 6, {}), (3, "minecraft:stone", 9, {"minecraft:max_stack_size": 11})])
        if parcel["id"] != "minecraft:item" or parcel["world"] != [x + 2, 81.125, z]:
            raise AssertionError(f"{name} 掉落物位置不一致")
        item = parcel.get("item", {})
        if item.get("id") != "minecraft:diamond" or item.get("count") != 3 or "inventory" in parcel:
            raise AssertionError(f"{name} 应为单独一堆 3 颗钻石，实测 {item}")

    summary = {k: report[k] for k in ("runId", "candidateId", "profileId", "designId", "specId", "status")}
    totals = Counter()
    for row in installed:
        for item in ([row["item"]] if "item" in row else row["inventory"]):
            totals[item["id"].removeprefix("minecraft:")] += item["count"]
    summary.update(checks=report["checks"], mounts=raw["mounts"], installed=installed, delivered=dict(totals))
    write(out / "summary.json", summary)
    print("已核对安装时刻的两个木桶、两辆携货矿车和两堆钻石", report["runId"])


def verify_reopen(out, report):
    run = out / "native" / report["runId"]
    raw = json.loads(read(run / "observations.json"))
    if report["status"] != "PASS" or not report["complete"] or len(raw["trials"]) != 2:
        raise AssertionError("需要两次从同一蓝图开局的原生用例")
    if raw["dimensions"] != {"lower": "minecraft:the_nether"}:
        raise AssertionError("没有继承下界分区")
    starts = raw["initialContentsByTrial"]
    if len(starts) != 2 or starts[0] != starts[1] or len(starts[0]) != 1:
        raise AssertionError("重新开始时初装与初次运行不一致")
    stock = starts[0][0]
    if stock["world"] != {"x": -45, "y": 73, "z": 17} or stock["inventory"] != [
        {"slot": 7, "id": "minecraft:gold_ingot", "count": 8}
    ]:
        raise AssertionError(f"木桶锚点或初装与设计不一致，实测 {stock}")
    if len(raw["injections"]) != 2 or any(r["trial"] != "case-1" or r["stage"] != "setup" for r in raw["injections"]):
        raise AssertionError("只有第一次准备阶段应生成临时矿车和钻石")
    injections = {r["alias"]: r for r in raw["injections"]}
    if injections["trialGoods"]["count"] != 6 or injections["trialGoods"]["before"] != stock["inventory"]:
        raise AssertionError("首轮注入数量或注入前的槽位不匹配")
    repeaters = [r for r in raw["cells"] if r["block"] == "minecraft:repeater"]
    if len(repeaters) != 2 or any(not all(token in r["actualState"] for token in ("delay=2", "facing=west", "locked=false"))
                                  for r in repeaters):
        raise AssertionError("服务端读回的档位、朝向或默认锁定状态不符")
    changes = raw["initialStateChanges"]
    if changes != report.get("initialStateChanges") or any(not r.get("source", {}).get("line") for r in changes):
        raise AssertionError("报告未完整保留初装变化及其声明位置")
    for trial in ("case-1", "case-2"):
        observed = {(r["phase"], r["property"], r["requested"], r["actual"]) for r in changes if r["trial"] == trial}
        if not {("installed", "power", "11", "0"), ("installed", "power", "9", "0"),
                ("timelineStart", "powered", "true", "false")}.issubset(observed):
            raise AssertionError(f"第 {trial} 次未观察到所声明的初始供电变化")
    summary = {k: report[k] for k in ("runId", "candidateId", "profileId", "designId", "specId", "status")}
    summary.update(checks=report["checks"], mounts=raw["mounts"], dimensions=raw["dimensions"],
                   initialContentsByTrial=starts, injections=raw["injections"], initialStateChanges=changes, repeaters=repeaters)
    write(out / "summary.json", summary)
    print("reopen", report["runId"], report["status"], flush=True)


def xyz(point):
    return tuple(point[axis] for axis in "xyz")


def verify_grid(raw):
    expected = {
        "east": ("minecraft:overworld", (200, 80, -80), "left.core.home.tx.track"),
        "west": ("minecraft:overworld", (-200, 80, 80), "right.core.home.tx.track"),
        "south": ("minecraft:the_nether", (100, 65, -40), "left.core"),
        "north": ("minecraft:the_nether", (-100, 65, 40), "right.core"),
    }
    if set(raw["dimensions"]) != set(expected) or set(raw["mounts"]) != set(expected):
        raise AssertionError("映射后应恰有四个维度挂载")
    actual = {(r["part"], xyz(r["local"])): r for r in raw["cells"]}
    if len(raw["cells"]) != 6 or len(actual) != 6:
        raise AssertionError("双端复用的实物格数不符")
    for part, (dimension, mount, owner) in expected.items():
        if raw["dimensions"][part] != dimension or xyz(raw["mounts"][part]) != mount:
            raise AssertionError(f"分区 {part} 的维度或世界锚点不符")
        x, y, z = mount
        if part in ("east", "west"):
            contents = [((4, 1, 2), (x+1, y, z), "stone"), ((4, 2, 2), (x+1, y+1, z), "redstone_wire")]
        else:
            contents = [((-1, 0, 1), (x-1, y, z+1), "glass")]
        for local, world, block in contents:
            row = actual[part, local]
            if xyz(row["world"]) != world or row["owner"] != owner:
                raise AssertionError(f"分区 {part} 的来源或落点不符，实测 {row}")
            if not row["actualState"].startswith("Block{minecraft:" + block + "}") or not row["canSurvive"]:
                raise AssertionError(f"分区 {part} 现场状态不符，实测 {row}")


def verify_coordinates(out, report, case):
    run = out / "native" / report["runId"] if report.get("runId") else next((out / "native").glob("run-*"))
    site = json.loads(read(run / "site.json"))
    checks = [c for part in site.get("chunks", []) for c in part["checks"] if c["rule"]["field"].startswith("world.")]
    if case == "reject":
        if site["status"] != "FAIL" or report.get("status") == "PASS" or not any(
            c["rule"]["field"] == "world.x" and c["status"] == "FAIL" for c in checks
        ):
            raise AssertionError("不符合实际世界坐标的场地条件未被拒绝")
        compiled = json.loads(read(out / "compile.json"))
        required = {"status": "ERROR", "code": "SITE_FAIL", "responsibility": "environment", "stage": "installation",
                    "stopReason": "UNMET_ENVIRONMENT", "site": site, "runId": run.name,
                    "candidateId": compiled["candidateId"], "specId": compiled["specId"]}
        if any(report.get(key) != value for key, value in required.items()):
            raise AssertionError("场地拒绝未正确记录环境责任、证据或运行标识")
        if Path(report["basis"]).resolve() != (run / "site.json").resolve():
            raise AssertionError("场地拒绝依据没有指向本轮场地读回")
        summary = {key: report[key] for key in required if key != "site"}
        summary.update(case=case, siteChecks=checks, site=site["status"], basis="site.json")
    else:
        raw = json.loads(read(run / "observations.json"))
        if raw["candidateId"] != report["candidateId"] or raw["specId"] != report["specId"]:
            raise AssertionError("挂载证据和验收报告来自不同候选或验收规格")
        if report["status"] != "PASS" or not report["complete"] or not report["checks"]:
            raise AssertionError("现场坐标断言未全部通过")
        if case == "grid":
            verify_grid(raw)
        else:
            expected = {"x": -12 if case == "moved" else -33, "y": 74, "z": 19}
            fields = {c["rule"]["field"] for c in checks}
            if not {"world.x", "world.y", "world.z"}.issubset(fields):
                raise AssertionError("未读回现场坐标约束")
            for c in checks:
                source = c["rule"]["source"]
                if c["status"] != "PASS" or source.get("worldPoint", source.get("worldPoints", [None])[0]) != expected:
                    raise AssertionError(f"坐标约束与挂载不符，实际为 {source}")
            if not any(xyz(r["local"]) == (-1, 0, 2) and r["world"] == expected
                       and r["actualState"].startswith("Block{minecraft:stone}") for r in raw["cells"]):
                raise AssertionError("世界坐标查询与服务端实物位置不符")
        summary = {k: report[k] for k in ("runId", "candidateId", "profileId", "designId", "specId", "status")}
        summary.update(case=case, checks=report["checks"], mounts=raw["mounts"], dimensions=raw["dimensions"],
                       cells=raw["cells"], siteChecks=checks, site=site["status"])
    write(out / "summary.json", summary)
    print(case, run.name, report.get("status"), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--kit", type=Path, required=True)
    parser.add_argument("--results", type=Path, required=True)
    parser.add_argument("--profile", type=Path)
    parser.add_argument("--jdk", type=Path)
    parser.add_argument("--case", default="freight", choices=("freight", "world", "moved", "reject", "grid", "worldops", "reopen"))
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--prepare-only", action="store_true", help="仅生成候选，供原生试验和施工复用")
    mode.add_argument("--resume", action="store_true", help="运行当前结果目录中已准备好的候选")
    args = parser.parse_args()
    kit = args.kit.resolve(strict=True)
    out = args.results.resolve()
    project = out / "project"
    if args.resume:
        prepared = json.loads(read(out / "prepared.json"))
        if prepared["case"] != args.case or Path(prepared["kit"]) != kit:
            raise ValueError("恢复时须沿用准备记录中的工程和交付包")
        if (out / "test.json").exists() or (out / "native").exists():
            raise ValueError("已运行过此候选，复跑请使用新的结果目录")
        info = json.loads(read(out / "compile.json"))
    else:
        if out.exists() and any(out.iterdir()):
            raise ValueError(f"请使用新的结果目录，避免改写原生运行记录。{out}")
        out.mkdir(parents=True, exist_ok=True)
        profile = (args.profile or kit / "examples/twin/profiles/lab-fabric.json").resolve(strict=True)
        if args.case == "freight":
            shutil.copytree(BASE / "native", project)
            test = "verification.freight.Accounts"
        else:
            (project / "src").mkdir(parents=True)
            shutil.copyfile(BASE / "project/rsl.toml", project / "rsl.toml")
            source = {"grid": "worldmulti", "worldops": "worldops", "reopen": "reopen"}.get(args.case, "world")
            text = read(BASE / "cases" / (source + ".rsl"))
            if args.case == "reject":
                text = text.replace("world(self[-2,0,0]).x < 0", "world(self[-2,0,0]).x > 0")
            (project / "src" / (source + ".rsl")).write_text(text, encoding="utf-8")
            test = "verification.rig." + {"grid": "Grid", "moved": "Moved", "reopen": "Reopen"}.get(args.case, "Coordinates")
        (project / "profiles").mkdir(exist_ok=True)
        shutil.copyfile(profile, project / "profiles/lab-fabric.json")
    java, _ = find_jdk(args.jdk)
    env = os.environ.copy()
    env.update(JAVA_HOME=str(Path(java).parents[1]), RSL_HOME=str(kit), RSL_JOBS=str(out / "jobs"),
               RSL_LIBRARY=str(kit / "library"))
    vm = [java, "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
          "-cp", str(kit / "tools/lib/*"), "dev.rsl.tools.Main"]

    def cli(name, *options):
        proc = subprocess.run([*vm, name, "--project", project, *options, "--json"], env=env, cwd=project, capture_output=True)
        (out / (name + ".json")).write_bytes(proc.stdout)
        if proc.stderr:
            (out / (name + ".stderr")).write_bytes(proc.stderr)
        if proc.returncode:
            print(proc.stdout.decode("utf-8", "replace")[:1000], proc.stderr.decode("utf-8", "replace")[-800:])
        if not (args.case == "reject" and name == "test"):
            proc.check_returncode()
        data = json.loads(proc.stdout)
        print(name, data.get("status"), data.get("candidateId"), flush=True)
        return data

    if not args.resume:
        info = cli("compile", "--test", test)
        if args.prepare_only:
            shutil.copyfile(info["blueprint"], out / "candidate.rsbp")
            shutil.copyfile(profile, out / "profile.json")
            write(out / "prepared.json", {"kit": str(kit), "case": args.case, "candidateId": info["candidateId"],
                                          "specId": info["specId"], "profileId": info["profileId"]})
            return
    report = cli("test", "--blueprint", info["candidateId"], "--spec", info["specId"],
                 "--results", out / "native", "--offline")
    if args.case == "freight":
        if report["status"] != "PASS":
            raise AssertionError("原生断言未全部通过")
        verify_freight(out, report)
    elif args.case == "reopen":
        verify_reopen(out, report)
    else:
        verify_coordinates(out, report, args.case)


if __name__ == "__main__":
    main()
