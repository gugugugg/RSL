"""Run the paired experiments using the installed CLI, a fresh project and isolated Minecraft trials."""
import argparse
import json
import os
from pathlib import Path
import shutil
import time

from preview import invoke, project_copy, replace_once, save
from compare import compare


def receiver(run, report):
    obligation = next(x for x in report["obligations"]
                      if x.get("clock") == "take.beat" and x.get("scope") == "PUBLIC")
    cycle = obligation["trials"][0]["cycles"][1]
    raw = json.loads((run / "observations.json").read_bytes())["trials"][0]
    arrivals = [e for e in raw["events"] if e.get("port") == "take.x"
                and e.get("stage") == "timeline" and e.get("phase") == "tick"
                and e.get("before") == 0 and e.get("after") and e["seq"] < cycle["edge"]["seq"]]
    change = arrivals[-1]
    assert cycle["edge"]["phase"] == "pre"
    checks = [c for c in report["checks"] if c.get("mode") == "instant"]
    assert len(checks) == 2 and all(x["status"] == "PASS" for x in checks)
    return dict(edge=cycle["edge"], requiredGt=obligation["windowGt"]["setup"],
                setupFrom=cycle["setupFrom"], actualInput=change,
                availableGt=cycle["edge"]["gt"]-change["gt"], outputs=checks)


def commits(comparison):
    previous = False
    writes = []
    for row in comparison["trials"][0]["edges"]:
        out = row["observed"]
        if previous != out["marker"]:
            writes.append([row["edgeIndex"], row["receivedInputs"]["datum"], out["held"]])
        previous = out["marker"]
    return writes


class Trials:
    def __init__(self, kit, folder):
        self.exe = kit / ("rsl.bat" if os.name == "nt" else "rsl")
        self.project = folder / "project"
        self.folder = folder
        self.records = {}
        self.runs = folder / "trials"
        project_copy(kit, self.project)

    def run(self, name, test, expected, *, frozen=None, split=False, late=False):
        folder = self.folder / name
        folder.mkdir()
        shutil.copytree(self.project / "src", folder / "src")
        print(name, "compile", flush=True)
        start = time.perf_counter()
        logical = None
        if test != "bench.delay.Boundary":
            logical = invoke(self.exe, self.project, ["logic-preview", test])
            assert logical["complete"] and logical["metrics"]["nativeTrials"] == 0
            save(folder / "preview.json", logical)
        args = ["compile", "--test", test]
        if late:
            save(folder / "late.json", {"late": True})
            args += ["--test-parameters", "@" + str(folder / "late.json")]
        if frozen:
            args = ["compile", "--spec-id", frozen["specId"], "--root-job-id", frozen["rootJobId"]]
        built = invoke(self.exe, self.project, args)
        save(folder / "compile.json", built)
        if built.get("status") != "STATIC_OK":
            raise RuntimeError(built.get("message", built.get("status")))
        assert frozen is None or frozen["specId"] == built["specId"]
        before = time.perf_counter()
        print(name, built["cells"], "cells, native", flush=True)
        if split and name == "slotFixed":
            os.environ["RSL_LOGIC_TRACE"] = "split"
        else:
            os.environ.pop("RSL_LOGIC_TRACE", None)
        report = invoke(self.exe, self.project, ["test", "--blueprint", built["blueprint"],
                        "--spec-id", built["specId"], "--root-job-id", built["rootJobId"],
                        "--results", str(self.runs)])
        duration = time.perf_counter()-before
        save(folder / "native.json", report)
        if not report.get("report") or report["status"] != expected:
            raise RuntimeError(f"{name} {report.get('status')} {report.get('message', '')} {report.get('report', '')}")
        run = Path(report["report"]).parent
        record = {k: report[k] for k in ("runId", "designId", "candidateId", "specId", "status", "advancedGt")}
        assert all(record[k] == built[k] for k in ("designId", "specId", "candidateId"))
        record.update(cells=built["cells"], split=split, prepareSeconds=before-start, testSeconds=duration)
        if split:
            assert (run / "internal-events.jsonl.gz").is_file() and report["history"]["internalEventsEmbedded"]
        if logical is not None:
            c = compare(logical, run)
            save(folder / "comparison.json", c)
            record["counts"] = counts = c["counts"]
            assert c["binding"]["status"] == "verified" and "evidenceGap" not in c["classification"]
            assert not any(counts[k] for k in ("driveDifferences", "edgeInputDifferences", "valueDifferences",
                                               "candidateOutputDifferences", "unresolved"))
            if test == "bench.slot.Issue":
                record["writes"] = commits(c)
                if expected == "PASS":
                    assert record["writes"] == [[2, True, True], [5, True, True], [7, False, False]]
                    assert counts["nativeMismatches"] == counts["logicMismatches"] == 0
                else:
                    assert counts["nativeMismatches"] == counts["logicMismatches"] == 7
                    assert counts["candidateFindings"] == 0 and c["firstFrozenFinding"]["firstViolationGt"] == 1488
                    assert record["writes"][1][0] == 3 and logical["firstMismatch"]["requestedGt"] == 1504
            else:
                assert counts["checks"] == 10 and counts["logicMismatches"] == counts["nativeMismatches"] == 0
                if expected == "ERROR":
                    v = c["firstWindowViolation"]
                    assert v["port"] == "write" and v["lateByGt"] == 1 and counts["candidateEdgesCompared"] == 1
                else:
                    assert counts["candidateEdgesCompared"] == 9
                    assert [e["observed"]["captured"] for e in c["trials"][0]["edges"]] == [7,9,11,13,5,13,0,0,0]
        else:
            r = receiver(run, report)
            save(folder / "receiver.json", r)
            assert r["availableGt"] == r["requiredGt"] - int(late)
            if late:
                assert any(d["code"] == "SETUP" and d["port"] == "take.x" and d["responsibility"] == "candidate"
                           for d in report["diagnostics"])
            record.update(availableGt=r["availableGt"], requiredGt=r["requiredGt"])
        self.records[name] = record
        save(self.folder / "results.json", self.records)
        print(name, expected, run.name, round(duration, 2), "seconds", flush=True)
        return built

    def mailbox(self):
        test = "bench.slot.Issue"
        src = self.project / "src/Mailbox.rsl"
        text = src.read_text("utf-8")
        base = self.run("slotBase", test, "PASS")
        try:
            src.write_text(replace_once(text, " & !seen", ""), encoding="utf-8", newline="\n")
            self.run("slotBad", test, "FAIL", frozen=base, split=True)
        finally:
            src.write_text(text, encoding="utf-8", newline="\n")
        repaired = self.run("slotFixed", test, "PASS", frozen=base, split=True)
        assert base["designId"] == repaired["designId"] != self.records["slotBad"]["designId"]

    def bank(self):
        test = "bench.bank.ReadWrite"
        src = self.project / "src/Bank.rsl"
        text = src.read_text("utf-8")
        good = self.run("bankGood", test, "PASS", split=True)
        changed = replace_once(text, "wait 46gt", "if i == 0 { wait 47gt } else { wait 46gt }")
        changed = replace_once(changed, "                wait 466gt",
                               "                if i == 0 { wait 465gt } else { wait 466gt }")
        try:
            src.write_text(changed, encoding="utf-8", newline="\n")
            late = self.run("bankLate", test, "ERROR", split=True)
        finally:
            src.write_text(text, encoding="utf-8", newline="\n")
        assert good["designId"] == late["designId"]

    def boundary(self):
        test = "bench.delay.Boundary"
        a = self.run("edgeFull", test, "PASS")
        b = self.run("edgeLate", test, "FAIL", late=True)
        assert a["designId"] == b["designId"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("kit", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("--suite", choices=("all", "bank", "mailbox", "boundary"), default="all")
    args = parser.parse_args()
    work = args.work.resolve()
    work.mkdir(parents=True, exist_ok=False)
    suite = Trials(args.kit.resolve(), work)
    for method in (suite.mailbox, suite.bank, suite.boundary):
        if args.suite in ("all", method.__name__):
            method()


if __name__ == "__main__":
    main()
