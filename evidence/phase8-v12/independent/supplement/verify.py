"""R811 supplemental T28/U24 audit. Run from the repository with an unpacked public kit."""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time
import zipfile


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[3]
LAB = ROOT / ".lab/phase8-v12/unseen-supp"
LANE = LAB.parent / "lane.py"
PRIMARY = ["DispatchTime", "SafeWindow", "DispatchTime"]
OLD = ["FAIL", "PASS", "FAIL"]
NEW = ["PASS", "PASS", "PASS"]
MCP_OPERATIONS = {"design_diagnose", "design_repair_preview", "design_repair"}


def load(path):
    return json.loads(Path(path).read_bytes())


def save(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n",
                    encoding="utf8", newline="\n")


def fields(v, *keys):
    return {k: v[k] for k in keys if k in v}


def xyz(v):
    return tuple(v[k] for k in "xyz")


class Audit:
    def __init__(self, origin, label):
        self.origin = origin
        self.label = label
        self.work = LAB / label
        self.out = HERE / label
        self.kit = self.work / "kit"
        self.base = self.work / "盐场 出货"
        self.extra = self.work / "诊断 副本"
        self.summary = self.out / "summary.json"
        manifest = load(origin / "manifest.json")
        if not self.work.exists():
            self.work.mkdir(parents=True)
            self.out.mkdir()
            for name in ["manifest.json", *(row["name"] for row in manifest["files"])]:
                target = self.kit / name
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(origin / name, target)
            shutil.copytree(HERE / "seal", self.base)
            (self.base / "profiles").mkdir()
            shutil.copy2(self.kit / "examples/bank/profiles/lab-fabric.json",
                         self.base / "profiles/lab-fabric.json")
            save(self.summary, {"kit": {"source": origin.name, **fields(manifest, "build", "version",
                                                                            "minecraft", "semanticRevision")}})
        self.report = load(self.summary)
        assert self.report["kit"]["source"] == origin.name
        for item in manifest["files"]:
            name = item["name"]
            assert (origin / name).read_bytes() == (self.kit / name).read_bytes(), name
        assert (origin / "manifest.json").read_bytes() == (self.kit / "manifest.json").read_bytes()
        self.report["kit"]["matchedFilesIncludingManifest"] = len(manifest["files"]) + 1
        os.environ["RSL_LIBRARY"] = str(self.kit / "library")
        os.environ["RSL_STATE_HOME"] = str(self.work / "state")
        os.environ["RSL_JOBS"] = str(self.work / "jobs")
        os.environ["RSL_BIN"] = str(self.kit / "rsl.bat")
        os.environ.setdefault("RSL_ENGINE_HOME", str(ROOT / ".lab/engine-portable-test/备用引擎"))
        os.environ["PYTHONDONTWRITEBYTECODE"] = "1"
        os.environ["PYTHONUTF8"] = "1"
        self.ticket = {}

    def note(self, key, value):
        self.report[key] = value
        save(self.summary, self.report)

    def pair(self, stage, names, body):
        # Keep related short measurements serial within one engine slot.
        if not os.environ.get("RSL_ENGINE_QUEUE_PARENT") and any(
                not (self.work / (name + ".json")).exists() for name in names):
            print("queue", stage, flush=True)
            subprocess.run([sys.executable, "-B", str(LANE), str(HERE / "verify.py"),
                            str(self.origin), "--label", self.label, "--through", stage],
                           cwd=ROOT, check=True)
            self.report = load(self.summary)
        body()

    def api(self, name, op, *, project=None, native=False, **params):
        project = project or self.base
        data = {"project": str(project), **params}
        if native:
            data["offline"] = True
        request = self.work / (name + ".request.json")
        output = self.work / (name + ".json")
        if output.exists() and load(request) == data:
            result = load(output)
        else:
            assert not output.exists(), "Use a new label for a different request: " + name
            save(request, data)
            if op in MCP_OPERATIONS:
                cmd = [str(HERE / "repair_mcp.py"), str(self.kit), op, str(request)]
                if not native:
                    cmd = [sys.executable, "-B", *cmd]
            else:
                cmd = [str(self.kit / "rsl.bat"), "api", op, "@" + str(request), "--json"]
            if native:
                cmd = [sys.executable, "-B", str(LANE), *cmd]
                print("queue", name, op, flush=True)
            start = time.monotonic()
            proc = subprocess.run(cmd, cwd=self.kit, capture_output=True)
            text = proc.stdout.decode("utf-8-sig")
            if text.startswith("running engine-"):
                text = text.split("\n", 1)[1]
            if proc.stderr:
                (self.work / (name + ".stderr.txt")).write_bytes(proc.stderr)
            with (self.work / "calls.jsonl").open("a", encoding="utf8") as fp:
                fp.write(json.dumps({"step": name, "operation": op, "native": native, "code": proc.returncode,
                                     "transport": "mcp" if op in MCP_OPERATIONS else "cli",
                                     "seconds": round(time.monotonic() - start, 3), "command": cmd},
                                    ensure_ascii=False) + "\n")
            try:
                result = json.loads(text)
            except ValueError:
                (self.work / (name + ".stdout.txt")).write_bytes(proc.stdout)
                print(text[:500], proc.stderr[-350:], flush=True)
                raise
            save(output, result)
        print(name, fields(result, "status", "code", "specId", "runId", "stopReason", "candidateId"),
              str(result.get("message", ""))[:160], flush=True)
        return result

    def freeze(self):
        c = self.api("compiled", "design_compile")
        assert c["status"] == "STATIC_OK" and c["cells"] == 14
        self.parent = c
        self.ticket = {"rootJobId": c["rootJobId"]}
        a = self.api("baseline", "spec_freeze", blueprint=c["candidateId"],
                     revision=c["revision"], group={"all": PRIMARY}, **self.ticket)
        assert len(a["members"]) == 3
        self.spec = a["specId"]
        self.primary = a
        plans = [x["scenario"] for x in a["members"]]
        assert plans[0] == plans[2] and plans[0]["specId"] != plans[1]["specId"]
        assert all(not p["conditions"].get("probes") for p in plans)
        self.note("primary", {"candidateId": c["candidateId"], "designId": c["designId"],
                              "revision": c["revision"], "specId": self.spec,
                              "rule": a["rule"], "tests": PRIMARY,
                              "memberSpecs": [p["specId"] for p in plans],
                              "rootJobId": c["rootJobId"]})

    def check_group(self, record, candidate, expected):
        rows = []
        raw = load(record["report"])
        assert raw["specId"] == self.spec and raw["runId"] == record["runId"]
        assert raw["bindings"] == {"dut": candidate}
        assert [m["status"] for m in raw["members"]] == expected
        assert len({m["runId"] for m in raw["members"]}) == 3
        for i, member in enumerate(raw["members"]):
            path = Path(record["report"]).parent.parent / member["runId"]
            m = load(path / "report.json")
            assert m["member"] == i and m["role"] == "dut" and m["groupRunId"] == raw["runId"]
            assert m["specId"] == self.spec and m["specRevision"] == self.primary["revision"]
            assert m["candidateId"] == candidate and m["runId"] == member["runId"]
            assert m["test"].split(".")[-1] == PRIMARY[i]
            assert m["status"] == expected[i] and m["advancedGt"] == 22 and "branch" not in m
            baseline = load(path / "acceptance.json")
            assert baseline["rule"] == self.primary["rule"] and baseline["members"] == self.primary["members"]
            observations = load(path / "observations.json")
            assert observations["receipt"]["runId"] == m["runId"]
            assert not observations.get("spatialSamples")
            samples = observations["trials"][0]["samples"]
            at = next(s["gt"] for s in samples if s["gt"] >= 0 and s["phase"] == "pre" and s["values"]["ready"] > 0)
            assert at == (8 if expected == OLD else 6)
            row = fields(m, "runId", "test", "member", "role", "status", "candidateId", "specId", "specRevision",
                         "planId", "advancedGt", "observedEdges")
            row["measuredFirstHighPreGt"] = at
            row["reservation"] = load(path / "reservation.json")["allocation"]
            rows.append(row)
        return {**fields(raw, "runId", "specId", "bindings", "status", "complete"),
                "unchangedChecks": True, "members": rows}

    def original(self):
        self.old = self.api("original", "sim_run", blueprint=self.parent["candidateId"],
                            specId=self.spec, native=True, **self.ticket)
        assert self.old["status"] == "FAIL"
        members = self.old["members"]
        assert [m["status"] for m in members] == OLD
        assert all(m["candidateId"] == self.parent["candidateId"] and m["specId"] == self.spec for m in members)
        assert len({m["runId"] for m in members}) == 3
        self.note("reported", self.check_group(self.old, self.parent["candidateId"], OLD))
        self.sel = dict(blueprint=self.parent["candidateId"], report=members[0]["runId"])
        view = self.api("location", "design_diagnose", **self.sel)
        assert "jobId" not in view
        d = view["diagnostics"][0]
        assert (d["code"], d["expectedGt"], d["observedGt"], d["evaluatedGt"]) == ("TIMING_LATE", 6, 8, 12)
        trace, point = view["trace"], view["location"]
        assert trace["runId"] == members[0]["runId"]
        assert [(s["gt"], s["phase"], s["port"]) for s in trace["samples"]] == [
            (t, phase, "ready") for t in range(4, 13) for phase in ("pre", "post")]
        assert xyz(point["world"]) == (-32, 83, 49) and xyz(point["upstreamWorld"]) == (-29, 83, 49)
        assert point["upstreamSource"]["path"] == "chute.dwell"
        self.note("location", {"summary": fields(d, "code", "port", "trial", "expectedGt", "firstViolationGt",
                                                     "observedGt", "evaluatedGt", "observedPhase", "memberRunId"),
                               **fields(trace, "runId", "candidateId", "specId", "samples"),
                               **fields(point, "world", "upstreamWorld", "upstreamStatus", "upstreamSource",
                                        "upstreamValue")})

    def diagnostic_specs(self):
        if not self.extra.exists():
            shutil.copytree(self.base, self.extra, ignore=shutil.ignore_patterns(".rsl", "out"))
            source = self.extra / "src/gantry.rsl"
            source.write_bytes(source.read_bytes() + b"\n" + (HERE / "inspect.rsl").read_bytes())
        src = self.base / "src/gantry.rsl"
        assert src.read_bytes() == (HERE / "seal/src/gantry.rsl").read_bytes()
        assert (self.extra / "src/gantry.rsl").read_bytes() == src.read_bytes() + b"\n" + (HERE / "inspect.rsl").read_bytes()
        self.diagnostics = {}
        for test in ("ToothGauge", "DelayedCart"):
            d = self.api("freeze-" + test, "spec_freeze", project=self.extra,
                         blueprint=self.parent["blueprint"], test=test, **self.ticket)
            assert d["retestAvailable"] and d["rootJobId"] == self.parent["rootJobId"]
            assert d["revision"] != self.primary["revision"]
            self.diagnostics[test] = d
        assert len({self.spec, *(d["specId"] for d in self.diagnostics.values())}) == 3
        probes = self.diagnostics["ToothGauge"]["members"][0]["scenario"]["conditions"]["probes"]
        assert {xyz(r["pos"]) for r in probes} == {(7, 1, -4), (8, 1, -4)}
        self.note("separateFreezes", {test: {**fields(d, "specId", "revision"),
                                           "probes": d["members"][0]["scenario"]["conditions"].get("probes", [])}
                                       for test, d in self.diagnostics.items()})

    def diagnostic(self, label, test, candidate, expected):
        spec = self.diagnostics[test]
        run = self.api(label, "sim_run", native=True, blueprint=candidate,
                       spec=spec["spec"], **self.ticket)
        assert run["status"] == expected, (label, run.get("diagnostics"))
        assert run["specId"] == spec["specId"] and run["candidateId"] == candidate
        assert run["rootJobId"] == self.parent["rootJobId"]
        raw = load(Path(run["report"]).with_name("observations.json"))
        t = raw["trials"][0]
        at = next(s["gt"] for s in t["samples"] if s["gt"] >= 0 and s["phase"] == "pre" and s["values"]["ready"] > 0)
        requested = next(s["gt"] for s in t["samples"] if s["gt"] >= 0 and s["phase"] == "post" and s["values"]["request"] > 0)
        row = fields(run, "runId", "candidateId", "specId", "specRevision", "status", "test",
                     "advancedGt", "observedEdges", "diagnostics")
        row.update(firstHighPreGt=at, requestedPostGt=requested)
        if test == "ToothGauge":
            assert requested == 0 and at == (8 if expected == "PASS" else 6)
            readings = [v for v in raw["spatialSamples"] if v["gt"] == 12 and v["phase"] == "post"]
            assert len(readings) == 2
            dust, relay = sorted(readings, key=lambda r: xyz(r["pos"]))
            assert (dust["block"], xyz(dust["world"])) == ("minecraft:redstone_wire", (-30, 83, 49))
            assert (relay["block"], xyz(relay["world"])) == ("minecraft:repeater", (-29, 83, 49))
            assert str(relay["state"]["delay"]) == ("3" if expected == "PASS" else "2")
            row["readings"] = readings
        else:
            assert (requested, at) == (2, 10 if candidate == self.parent["candidateId"] else 8)
        self.note(label, row)
        return run

    def before_repair(self):
        old = self.parent["candidateId"]
        self.probe = self.diagnostic("probe", "ToothGauge", old, "PASS")
        self.cart = self.diagnostic("delayed", "DelayedCart", old, "PASS")

    def repair(self):
        view = self.api("preview", "design_repair_preview", **self.sel, **self.ticket)
        assert view["status"] == "PREVIEW"
        patch = view["lastPreview"]
        assert len(view["physicalChanges"]) == 1
        fixed = self.api("repair", "design_repair", native=True, proposalId=patch["proposalId"],
                         checkpoints=[3], **self.sel, **self.ticket)
        job = load(self.work / "repair-job.json")
        assert job["done"] and job["status"] == "SUCCEEDED" and job["operation"] == "design_repair"
        assert job["rootJobId"] == self.ticket["rootJobId"] == load(self.work / "repair-handle.json")["jobId"]
        self.note("mcp", {"operations": list(load(self.work / "mcp-tools.json")),
                          "repairJob": fields(job, "jobId", "rootJobId", "status", "done", "operation", "attempt")})
        assert fixed["status"] == "PASS" and fixed["stopReason"] == "SATISFIED"
        assert [a["stage"] for a in fixed["attempts"]] == ["reproduce", "full_fresh_baseline"]
        reproduce, fresh = fixed["attempts"]
        self.child = fresh["candidateId"]
        assert self.child != self.parent["candidateId"]
        assert fixed["rootJobId"] == self.parent["rootJobId"]
        assert fixed["physicalChanges"] == view["physicalChanges"]
        edit, = fixed["physicalChanges"]
        assert (edit["sourcePath"], edit["property"], edit["before"], edit["after"],
                xyz(edit["pos"])) == ("chute.dwell", "delay", "3", "2", (8, 1, -4))
        self.note("patch", {**fields(fixed, "changes", "physicalChanges", "stopReason", "status"),
                            "proposalId": patch["proposalId"], "rootJobId": fixed["rootJobId"]})
        self.note("reproduced", self.check_group(reproduce, self.parent["candidateId"], OLD))
        self.fresh = self.check_group(fresh, self.child, NEW)
        self.note("corrected", self.fresh)
        all_members = [m for k in ("reported", "reproduced", "corrected") for m in self.report[k]["members"]]
        assert len({r["runId"] for r in all_members}) == len({r["reservation"] for r in all_members}) == 9

    def after_repair(self):
        self.stale = self.diagnostic("old-gauge-on-new", "ToothGauge", self.child, "FAIL")
        self.new_cart = self.diagnostic("delayed-on-new", "DelayedCart", self.child, "PASS")
        source = self.fresh["members"][2]["runId"]
        self.restored = self.api("restore", "history_restore", native=True, runId=source,
                                 at=3, **self.ticket)
        assert self.restored["specId"] == self.spec and self.restored["candidateId"] == self.child
        assert self.restored["status"] == "PASS"
        branch = self.restored["branch"]
        assert branch["parentRunId"] == source and branch["comparison"] == "MATCH"
        assert branch["baseMember"] == 2 and branch["mode"] == "L3"
        self.note("restored", {**fields(self.restored, "runId", "candidateId", "specId", "status", "level"),
                               "branch": fields(branch, "parentRunId", "baseMember", "baseGroupRunId",
                                                "baseSpecRevision", "at", "phase", "mode", "comparison")})

    def review(self):
        current = self.fresh["members"]
        first, guard, last = [m["runId"] for m in current]
        previous = self.old["members"][1]["runId"]
        addenda = [self.stale["runId"], self.new_cart["runId"]]
        excluded = self.restored["runId"]
        others = [first, previous, excluded, *addenda]
        checks = [
            ("missing-repeat", [first, guard, *others], 2),
            ("missing-window", [first, last, *others], 1),
            ("whole", [self.fresh["runId"], *others], None),
        ]
        sys.path.insert(0, str(self.kit / "sdk/python"))
        from rsl import Client
        reviews = {}
        with Client(cwd=self.kit, mcp=True, journal=self.work / "mcp.jsonl") as cli:
            for name, reports, missing in checks:
                v = self.api(name, "acceptance_review", blueprint=self.child,
                             specId=self.spec, reports=reports)
                result = cli.acceptance_review(reports, project=self.base,
                                               blueprint=self.child, spec_id=self.spec)
                assert result == v
                assert v["freshRuns"] == 0 and v["originalRuns"] == (3 if missing is None else 2)
                assert v["attempt"] == self.fresh["runId"] and v["complete"] == (missing is None)
                assert v["status"] == ("PASS" if missing is None else "INCONCLUSIVE")
                assert [m["member"] for m in v["unexecuted"]] == ([] if missing is None else [missing])
                assert {r["runId"]: r["reason"] for r in v["excluded"]} == {
                    first: "DUPLICATE_RUN", excluded: "BRANCH"}
                assert [(r["runId"], r["status"]) for r in v["previousCandidates"]] == [(previous, "PASS")]
                assert [(r["runId"], r["status"]) for r in v["supplemental"]] == [
                    (addenda[0], "FAIL"), (addenda[1], "PASS")]
                assert not any(m.get("directCounterexamples") for m in v["members"])
                for member in v["members"]:
                    idx = member["member"]
                    assert member["executed"] == (idx != missing)
                    if idx != missing:
                        assert member["runId"] == current[idx]["runId"]
                reviews[name] = {**fields(v, "specId", "status", "summary", "complete", "originalRuns",
                                           "freshRuns", "unexecuted", "attempt"),
                                 "cliMatchesMcp": True, "submitted": reports,
                                 "members": [fields(m, "member", "test", "status", "runId", "executed")
                                             for m in v["members"]]}
                for key in ("previousCandidates", "excluded", "supplemental"):
                    reviews[name][key] = [fields(r, "test", "runId", "candidateId", "specId", "status",
                                                  "reason", "compared") for r in v[key]]
        self.note("review", reviews)
        by_id = self.api("after-spec", "spec_read", specId=self.spec)
        by_run = self.api("after-member", "spec_read", specFromRun=last)
        for recorded in [by_id, by_run, load(self.primary["spec"])]:
            assert all(recorded[k] == self.primary[k] for k in ("specId", "revision", "rule", "members"))
        assert (self.base / "src/gantry.rsl").read_bytes() == (HERE / "seal/src/gantry.rsl").read_bytes()
        self.note("originalChecksIntact", True)

    def package(self):
        all_groups = [load(self.old["report"])]
        all_groups += [load(a["report"]) for a in load(self.work / "repair.json")["attempts"]]
        native = [m for g in all_groups for m in g["members"]]
        native.extend([self.probe, self.cart, self.stale, self.new_cart, self.restored])
        assert len({m["runId"] for m in native}) == 14
        root = self.parent["rootJobId"]
        assert all(m["rootJobId"] == root for m in native)
        total = sum(m["advancedGt"] for m in native)
        assert total == 312
        # Keep the original native observations with the CLI requests. Do not bundle a runtime.
        with zipfile.ZipFile(self.out / "records.zip", "w", compression=zipfile.ZIP_DEFLATED) as archive:
            for group in all_groups:
                where = Path(group["report"]).parent
                for f in ("acceptance.json", "report.json"):
                    archive.write(where / f, "runs/" + group["runId"] + "/" + f)
            for row in native:
                where = Path(row["report"]).parent
                for f in ("acceptance.json", "report.json", "observations.json", "reservation.json",
                          "history.rsev", "scenario.json", "candidate.rsbp", "installation.json",
                          "tick-usage.json", "branch.json", "history/0/pre-3.rssp"):
                    if (where / f).is_file():
                        archive.write(where / f, "runs/" + row["runId"] + "/" + f)
            calls = [json.loads(s) for s in (self.work / "calls.jsonl").read_text("utf8").splitlines()]
            archive.write(self.work / "calls.jsonl", "calls.jsonl")
            for name in ("mcp-tools.json", "repair-handle.json", "repair-job.json"):
                archive.write(self.work / name, "mcp/" + name)
            for row in calls:
                for ext in (".request.json", ".json"):
                    f = self.work / (row["step"] + ext)
                    archive.write(f, row["transport"] + "/" + f.name)
        with zipfile.ZipFile(self.out / "records.zip") as archive:
            for row in native:
                obs = json.loads(archive.read("runs/" + row["runId"] + "/observations.json"))
                assert obs["runId"] == row["runId"] and obs["receipt"]["rootJobId"] == root
        self.note("accounting", {"rootJobId": root, "advancedGt": total, "nativeRuns": len(native),
                                 "groupMembers": 9, "separateDiagnostics": 4, "restores": 1,
                                 "acceptedMemberSlots": 3, "freshRunsFromReview": 0})
        self.note("overall", "PASS")
        print("verified", self.summary, flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("dist", type=Path)
    parser.add_argument("--label", default=time.strftime("supp-%Y%m%d-%H%M%S"))
    parser.add_argument("--through", choices=["freeze", "original", "before", "repair", "after", "full"], default="full")
    args = parser.parse_args()
    audit = Audit(args.dist.resolve(), args.label)
    audit.freeze()
    if args.through == "freeze":
        return
    audit.original()
    if args.through == "original":
        return
    audit.diagnostic_specs()
    audit.pair("before", ["probe", "delayed"], audit.before_repair)
    if args.through == "before":
        return
    audit.repair()
    if args.through == "repair":
        return
    audit.pair("after", ["old-gauge-on-new", "delayed-on-new", "restore"], audit.after_repair)
    if args.through == "after":
        return
    audit.review()
    audit.package()


if __name__ == "__main__":
    main()
