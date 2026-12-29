"""Compare recorded native installations against construction plans and installed contents."""
from __future__ import annotations

import argparse
from pathlib import Path
import json
from zipfile import ZipFile
from verify import read, write


def xyz(p):
    return tuple(p[c] for c in "xyz")


def check(ok, message):
    if not ok:
        raise AssertionError(message)


def compare_grid(trial, projects):
    baseline = projects["baseline"]
    overlap = projects["sameDimension"]
    across = projects["differentDimensions"]
    check(baseline["status"] == across["status"] == "PREVIEW", "独立挂载计划未生成")
    check(overlap["status"] == "ERROR" and "overworld@201,80,-80" in overlap["error"], "同维重叠未精确定位")
    check(trial["dimensions"] == {name: row["dimension"] for name, row in baseline["mounts"].items()}, "分区维度不一致")
    check(trial["mounts"] == {name: row["target"] for name, row in baseline["mounts"].items()}, "分区落点不一致")
    for name in ("east", "west"):
        check(xyz(baseline["mounts"][name]["anchor"]) == (3, 1, 2), "丢失非零锚点")
    actual = sorted((r["part"], xyz(r["world"]), r["block"]) for r in trial["cells"])
    planned = sorted((r["part"], xyz(r["pos"]), r["target"]) for r in baseline["diff"])
    check(len(actual) == 6 and actual == planned, "逐格核对分区、材料和世界坐标失败")
    coincident = {r["part"] for r in across["diff"] if xyz(r["pos"]) == (-199, 80, 80)}
    check({"west", "south"}.issubset(coincident), "异维同格没有保留独立记录")
    return {"trial": trial["runId"], "testedCandidate": trial["candidateId"],
            "plannedCandidate": baseline["candidateId"], "mounts": baseline["mounts"],
            "cells": actual, "sameDimension": overlap, "parallelDimensions": across["mounts"]}


def compare_reopen(trial, rebuilt):
    plan = rebuilt["deployment"]
    check(trial["candidateId"] == rebuilt["blueprint"] == plan["candidateId"], "施工使用了不同候选")
    check(rebuilt["dimension"] == "minecraft:the_nether" and rebuilt["part"] == "lower", "施工没有挂到下界")
    check(len(trial["initialContentsByTrial"]) == 2 and len(trial["injections"]) == 2, "缺少双轮对照")
    check(not plan["entities"] and len(plan["initialLoad"]) == 1, "准备阶段对象进入施工计划")
    amount = plan["initialLoad"][0]["expected"]
    for items in trial["initialContentsByTrial"]:
        check(len(items) == 1 and len(items[0]["inventory"]) == 1, "开局不止一份设计库存")
        check(all(amount[k] == items[0]["inventory"][0][k] for k in ("id", "count", "slot")), "开局与施工库存不同")
    slots = [(v["line"]["id"], v["needed"]) for v in plan["materials"] if v["line"]["use"] == "SLOT"]
    check(slots == [("minecraft:gold_ingot", 8)], "施工槽位材料含临时注入")
    check(not any(v["line"]["id"] in ("minecraft:diamond", "minecraft:minecart") for v in plan["materials"]),
          "施工清单含临时实体或物品")
    return {"trial": trial["runId"], "candidateId": trial["candidateId"], "deploymentId": plan["deploymentId"],
            "dimension": rebuilt["dimension"], "initialLoad": plan["initialLoad"], "materials": plan["materials"],
            "entities": plan["entities"]}


def compare_freight(trial, job):
    proposal = job["placement"]
    built = job["completed"]
    check(proposal["status"] == "PLANNED" and built["status"] == "COMPLETE", "施工没有完成")
    check(trial["designId"] == proposal["designId"] == built["designId"], "运货设计不一致")
    check(proposal["candidateId"] == built["candidateId"], "完工复核候选不同")
    loads = {"minecraft:" + key: value for key, value in trial["delivered"].items()}
    loads["minecraft:hopper_minecart"] = 2
    check(loads == job["nonBlocks"], "试验初装与工程对账不同")
    anchor = proposal["mounts"]["main"]
    check(anchor["up"] == "+Y" and anchor["forward"] == "+X", "不符合本例部署转向")
    x, y, z = xyz(anchor["target"])
    tx, ty, tz = xyz(trial["mounts"]["main"])
    source = {r["name"]: r for r in trial["installed"] if "name" in r}
    planned = {r["expected"]["name"]: r["expected"] for r in proposal["entities"]}
    check(len(source) == len(planned) == len(built["entities"]) == 4, "实体总数不一致")
    placed = {}
    for row in built["entities"]:
        name = row["expected"]["name"]
        observed, plan, old = row["actual"], planned[name], source[name]
        px, py, pz = old["world"]
        world = [x + pz - tz, y + py - ty, z + 1 - (px - tx)]
        check(row["difference"] == "MATCH" and observed["position"] == plan["world"] == world,
              f"{name} 绕格心变换的世界落点不一致")
        if name.endswith(".cart"):
            vx, vy, vz = old["velocity"]
            velocity = (vz, vy, -vx)
            yaw = (old["yaw"] - 90) % 360
            check(xyz(plan["nbt"]["velocity"]) == tuple(observed["velocity"]) == velocity, f"{name} 速度错误")
            check(plan["nbt"]["yaw"] % 360 == observed["yaw"] % 360 == yaw, f"{name} 朝向错误")
            check(plan["nbt"]["pitch"] == observed["pitch"] == old["pitch"], f"{name} 俯仰错误")
        placed[name] = {"trial": old, "planned": plan, "observed": observed}
    stacks = [row for row in built["initialLoad"] if row["expected"].get("id") == "minecraft:iron_ingot"]
    check(len(stacks) == 2, "铁锭槽数不一致")
    for row in stacks:
        actual, expected = row["actual"]["stack"], row["expected"]
        check(row["difference"] == "MATCH" and actual["count"] == expected["count"] == 65 and
              actual["components"] == expected["components"] == {"minecraft:max_stack_size": 80}, "组件或份额错误")
    return {"trial": trial["runId"], "designId": trial["designId"], "testedCandidate": trial["candidateId"],
            "plannedCandidate": proposal["candidateId"], "deploymentId": proposal["deploymentId"],
            "mount": anchor, "entities": placed, "loads": job["nonBlocks"], "iron": stacks}


def compare_sources(candidate, result):
    def stacks(rows):
        return sorted((it["slot"], it["id"], it["count"], it.get("components", {})) for it in rows)

    with ZipFile(candidate) as archive:
        manifest = json.loads(archive.read("manifest.json"))
        check(manifest["candidateId"] == result["testedCandidate"], "物化来源与试验候选不一致")

        def traces(suffix):
            return [item for path in archive.namelist() if path.startswith("traces/") and path.endswith(suffix)
                    for item in json.loads(archive.read(path))]
        slots = traces("-slots.json")
        entities = traces("-entities.json")

    matched = {}
    for name, record in result["entities"].items():
        trial, plan, actual = record["trial"], record["planned"], record["observed"]
        rows = [row for row in entities if row["name"] == name and row["part"] == plan["part"]]
        check(len(rows) == 1 and rows[0]["pos"] == plan["local"], f"{name} 局部来源与计划不一致")
        source = rows[0]["source"]
        check(source["path"] == name and source["file"].endswith("freight.rsl"), f"{name} 声明来源错误")
        matched[name] = {"source": source, "local": plan["local"]}
        if plan["id"] == "minecraft:hopper_minecart":
            check(stacks(trial["inventory"]) == stacks(plan["inventory"]) == stacks(actual["inventory"]),
                  f"{name} 初装与施工槽位不一致")
            check({"velocity", "yaw", "pitch"}.issubset(rows[0]["sources"]), f"{name} 缺速度或朝向来源")
            slot_sources = {row["slot"]: row["source"] for row in slots
                            if row.get("entityName") == name and row["pos"] == plan["local"]}
            check(set(slot_sources) == {item["slot"] for item in actual["inventory"]} and
                  all(origin["path"] == name for origin in slot_sources.values()), f"{name} 槽位来源不一致")
            matched[name]["slotSources"] = slot_sources
            matched[name]["directions"] = {k: rows[0]["sources"][k] for k in ("velocity", "yaw", "pitch")}
    return matched


def compare_site(audit):
    parts = audit["clearance"]
    required = {"blocked": "CLEAR_REQUIRED", "stale": "STALE_REVISION", "changed": "APPLIED", "reserved": "RESERVED"}
    for name, status in required.items():
        check(parts[name]["status"] == status, f"清障步骤 {name} 未得到 {status}")
    check(len({parts[k]["placementId"] for k in required}) == 1, "清障步骤来自不同装配")
    applied = parts["changed"]
    check(applied["changed"] == 1 and parts["undefined"] == "Block{minecraft:gold_block}", "清障伤及未定义格")
    check(len(applied["changes"]) == 1, "剩余障碍没有单独列出")
    blocked = applied["changes"][0]
    check(blocked["operation"] == "KEEP_CLEAR" and blocked["before"]["id"] == "minecraft:bricks" and
          xyz(blocked["world"]) == (99, 124, 102) and "@99,124,102" in parts["reserved"]["error"],
          "剩余预留格原障碍与阻塞位置不同")
    retained = {}
    for mode in ("implicit", "clear", "keep"):
        row = audit[mode]
        check(row["before"]["placementId"] == row["apply"]["placementId"] and row["actualDiamonds"] == 64,
              f"{mode} 施工记录与既有库存不符")
        target = "COMPLETE" if mode == "keep" else "MIGRATE"
        check(row["apply"]["status"] == target, f"{mode} 没有执行要求的迁移或保留")
        retained[mode] = {k: row["apply"][k] for k in ("placementId", "status", "candidateId")}
        retained[mode]["actualDiamonds"] = row["actualDiamonds"]
    for stage in ("before", "apply"):
        slot = audit["keep"][stage]["initialLoad"][0]
        check(slot["expected"]["blockEntity"]["initialization"]["keepExisting"] == [12] and
              slot["difference"] == "MATCH" and slot["actual"]["12"] == {"id": "minecraft:diamond", "count": 64},
              "保留槽绑定、复核与实际份额不一致")
        retained[stage] = slot
    signal = audit["keepSignal"]
    check(signal["power"] == 1 and signal["diamonds"] == 64, "保留库存的比较器读回不符")
    retained["comparison"] = signal
    return {"clearance": {"statuses": required, "placementId": applied["placementId"],
                          "cleared": applied["changed"], "reserved": blocked, "undefined": parts["undefined"]},
            "inventory": retained}


def main():
    opts = argparse.ArgumentParser(description=__doc__)
    for arg in ("grid", "reopen", "freight", "yard", "worksite", "out"):
        opts.add_argument("--" + arg, type=Path, required=True)
    opts.add_argument("--same-candidate", nargs="?", const="all", choices=("all", "grid", "freight"),
                      help="要求指定施工记录和原生试验使用同一候选，reopen 始终按编号核对")
    args = opts.parse_args()
    grid, reopen, freight = (json.loads(read(folder / "summary.json")) for folder in (args.grid, args.reopen, args.freight))
    plans = json.loads(read(args.yard / "site-audit.json"))
    built = json.loads(read(args.yard / "worksite.json"))
    cargo = json.loads(read(args.worksite))
    result = {"status": "PASS", "grid": compare_grid(grid, plans["fourParts"]),
              "reopen": compare_reopen(reopen, built["reopen"]), "freight": compare_freight(freight, cargo),
              "site": compare_site(plans)}
    result["freight"]["sources"] = compare_sources(args.freight / "candidate.rsbp", result["freight"])
    for name in ("grid", "freight"):
        row = result[name]
        row["sameCandidate"] = row["testedCandidate"] == row["plannedCandidate"]
        if args.same_candidate in ("all", name):
            check(row["sameCandidate"], f"{name} 施工使用不同候选")
    args.out.parent.mkdir(parents=True, exist_ok=True)
    write(args.out, result)
    print("space / construction PASS", result["reopen"]["candidateId"])


if __name__ == "__main__":
    main()
