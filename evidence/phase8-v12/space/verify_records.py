"""Check links between prepared blueprints, native runs, and construction plans."""
from pathlib import Path
from zipfile import ZipFile
import argparse
import json


def check(condition, detail):
    if not condition:
        raise AssertionError(detail)


def read(path):
    return json.loads(path.read_text("utf-8-sig"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--records", type=Path, default=Path(__file__).resolve().parent / "records")
    parser.add_argument("--out", type=Path, required=True)
    options = parser.parse_args()
    root = options.records
    static = read(root / "terminal/summary.json")
    check(static["status"] == "PASS" and not static["compiler"]["failures"], "静态检查未通过")
    linked = read(root / "linked-final.json")
    check(linked["status"] == "PASS", "施工联测未通过")
    runs, prepared, last = {}, {}, {}
    for case in ("freight", "grid", "reopen", "world", "moved", "worldops", "reject"):
        folder = root / ("terminal-" + case)
        batch = read(folder / "prepared.json")
        trial = read(folder / "test.json")
        facts = read(folder / "summary.json")
        with ZipFile(folder / "candidate.rsbp") as archive:
            manifest = json.loads(archive.read("manifest.json"))
        check(batch["case"] == case and batch["profileId"] == manifest["profileId"] == static["profile"], case + " 档案不一致")
        check(batch["candidateId"] == facts["candidateId"] == trial["candidateId"] == manifest["candidateId"],
              case + " 候选不一致")
        check(batch["specId"] == facts["specId"] == trial["specId"] and facts["runId"] == trial["runId"],
              case + " 试验编号不一致")
        if case == "reject":
            check(trial["status"] == "ERROR" and trial["code"] == "SITE_FAIL" and
                  trial["responsibility"] == "environment" and trial["site"]["status"] == "FAIL" and
                  trial["site"] == read(folder / "site.json"), "错误没有指向本次试验现场")
        else:
            check(trial["status"] == "PASS" and trial["complete"], case + " 未通过")
        if case in ("freight", "grid", "reopen"):
            joint = linked[case]
            check(trial["runId"] == joint["trial"] and
                  trial["candidateId"] == joint.get("candidateId", joint.get("plannedCandidate")),
                  case + " 施工使用了另一候选")
        runs[case] = {k: trial[k] for k in ("runId", "candidateId", "specId", "status")}
        runs[case]["checks"] = len(trial.get("checks", []))
        if case == "reject":
            runs[case].update(code=trial["code"], responsibility=trial["responsibility"], site=trial["site"]["status"])
        if case in ("world", "moved"):
            prepared[case] = manifest
            row = next(x for x in facts["cells"] if x["local"] == {"x": -1, "y": 0, "z": 2})
            last[case] = row
    check(len({r["runId"] for r in runs.values()}) == len(runs), "重复使用其他运行记录")
    with ZipFile(root / "terminal-world/candidate.rsbp") as a, ZipFile(root / "terminal-moved/candidate.rsbp") as b:
        check(set(a.namelist()) == set(b.namelist()) and
              all(a.read(name) == b.read(name) for name in a.namelist() if name != "manifest.json"), "移动挂载改变蓝图内容")
    for row in prepared.values():
        row.pop("candidateId")
    check(prepared["world"] == prepared["moved"], "除候选编号以外的蓝图清单发生变化")
    check(last["world"]["world"] == {"x": -33, "y": 74, "z": 19} and
          last["moved"]["world"] == {"x": -12, "y": 74, "z": 19} and
          last["world"]["actualState"] == last["moved"]["actualState"], "现场读回不同步")
    summary = {"status": "PASS", "distribution": static["distribution"], "profileId": static["profile"],
               "runs": runs, "unchangedDesign": prepared["world"]["designId"], "mounts": last}
    options.out.parent.mkdir(parents=True, exist_ok=True)
    options.out.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print("PASS", len(runs), "recorded runs", summary["unchangedDesign"])


if __name__ == "__main__":
    main()
