"""Independent, portable-package QA for port.quay. Use Python 3.10+ and Java 25."""
from __future__ import annotations

import argparse
from collections import Counter
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
LAB = ROOT / ".lab/phase8-v12/independent"
LANE = LAB.parent / "lane.py"
COUNTS = {"minecraft:chest": 1, "minecraft:stone": 13,
          "minecraft:repeater": 6, "minecraft:redstone_wire": 6}
LOCATIONS = {"tugCall": (-21, 85, 27), "ferryCall": (-15, 85, 27),
             "tugBell": (-21, 85, 32), "ferryBell": (-15, 85, 32)}
TRIM = {"path": "ferry.trim", "before": "4rt", "value": "3rt"}
IDENTITY = ("candidateId", "designId", "revision", "specId", "profileId")


def keep(record, *fields):
    return {k: record[k] for k in fields if k in record}


def xyz(obj):
    return tuple(obj[k] for k in "xyz")


def load(path):
    return json.loads(path.read_bytes())


def save(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n",
                    encoding="utf-8", newline="\n")
    return data


def edit(source, old, new):
    assert source.count(old) == 1, old
    return source.replace(old, new)


def other_revision(quay, relay):
    """Simulate ongoing edits after selecting a candidate."""
    quay = edit(quay, b"return 14gt", b"return 16gt")
    quay = edit(quay, b"(-17, 84, 30)", b"(116, 72, 125)")
    quay = edit(quay, b"(2, 0, -3)", b"(5, 0, -7)")
    quay = edit(quay, b"trim = 4rt", b"trim = 1rt")
    relay = edit(relay.replace(b"mc.stone", b"mc.cobblestone"), b"mc.paper, 9", b"mc.paper, 7")
    return quay, relay


class Audit:
    def __init__(self, dist, label):
        self.origin = dist.resolve()
        self.work = LAB / label
        self.result = HERE / label
        self.dist = self.work / "kit"
        self.project = self.work / "port"
        self.results = self.result / "results.json"
        self.commands = self.work / "steps.jsonl"
        if self.work.exists():
            assert self.results.is_file(), "Use a new label to start a fresh verification."
            self.summary = load(self.results)
            assert self.summary["kit"]["directory"] == self.origin.name
        else:
            self.result.mkdir()
            self.work.mkdir(parents=True)
            # Copy the actual release, without inheriting another workspace's runtime files.
            for name in ["manifest.json", *(row["name"] for row in load(self.origin / "manifest.json")["files"])]:
                target = self.dist / name
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(self.origin / name, target)
            shutil.copytree(HERE / "quay", self.project)
            # The only resource taken from a packaged project is the documented version profile.
            target = self.project / "profiles"
            target.mkdir()
            shutil.copyfile(self.dist / "examples/bank/profiles/lab-fabric.json",
                            target / "lab-fabric.json")
            m = load(self.dist / "manifest.json")
            self.summary = {"kit": {"directory": self.origin.name,
                                    **keep(m, "version", "build", "minecraft", "semanticRevision")}}
            save(self.results, self.summary)
        # Bind the evidence to the supplied package, including a resumed check.
        files = load(self.origin / "manifest.json")["files"]
        assert (self.origin / "manifest.json").read_bytes() == (self.dist / "manifest.json").read_bytes()
        for entry in files:
            name = entry["name"]
            assert (self.origin / name).read_bytes() == (self.dist / name).read_bytes(), name
        self.summary["kit"]["identicalFiles"] = len(files)
        self.summary["kit"]["matchedFilesIncludingManifest"] = len(files) + 1
        os.environ["RSL_BIN"] = str(self.dist / "rsl.bat")
        os.environ["RSL_LIBRARY"] = str(self.dist / "library")
        os.environ["RSL_STATE_HOME"] = str(self.work / "state")
        os.environ["RSL_JOBS"] = str(self.work / "jobs")
        os.environ.setdefault("RSL_ENGINE_HOME", str(ROOT / ".lab/engine-portable-test/备用引擎"))
        os.environ["PYTHONUTF8"] = "1"
        sys.path.insert(0, str(self.dist / "sdk/python"))
        import rsl
        self.rsl = rsl

    def client(self, mcp=False):
        return self.rsl.Client(cwd=self.dist, mcp=mcp,
                               journal=self.work / ("mcp.jsonl" if mcp else "sdk.jsonl"))

    def note(self, key, data):
        self.summary[key] = data
        save(self.results, self.summary)
        print(key, str(data)[:255], flush=True)

    def record(self, name, data):
        return save(self.work / (name + ".json"), data)

    def read(self, name):
        return load(self.work / (name + ".json"))

    def command(self, name, *args, expected=0):
        argv = [*args, "--project", str(self.project)]
        path = self.work / (name + ".json")
        cmd = [str(self.dist / "rsl.bat"), *argv, "--json"]
        result = subprocess.run(cmd, cwd=self.dist, capture_output=True)
        path.write_bytes(result.stdout)
        if result.stderr:
            path.with_suffix(".stderr.txt").write_bytes(result.stderr)
        with self.commands.open("a", encoding="utf-8") as log:
            log.write(json.dumps({"name": name, "argv": cmd, "exit": result.returncode},
                                 ensure_ascii=False) + "\n")
        assert result.returncode == expected, (name, result.returncode, path)
        return load(path)

    def static(self):
        p = self.project
        check = self.command("check", "check", "--test", "Rendezvous")
        b = self.command("base", "compile", "--test", "Rendezvous")
        assert b["status"] == check["status"] == "STATIC_OK"
        assert check["editableParameters"] == ["ferry.trim"]
        assert b["counts"] == COUNTS and b["cells"] == 26
        assert b["entry"] == "port.quay.TideBell"
        self.note("compiled", keep(b, *IDENTITY, "entry", "ports", "cells", "counts", "compilerBuild"))
        ref = b["candidateId"]
        ins = self.command("install", "installation", ref, "--spec", b["specId"])
        assert ins["status"] == "BOUND" and ins["specId"] == b["specId"]
        projection = ins["projections"][ref]
        run, = ins["runs"]
        assert projection["counts"] == COUNTS and len(projection["cells"]) == 26
        assert "fixtures" not in projection
        assert {x["port"]["name"]: xyz(x["world"]) for x in run["ports"]} == LOCATIONS
        assert {x["port"]: xyz(x["world"]) for x in run["fixtures"]} == {
            "tugCall": (-21, 85, 26), "ferryCall": (-15, 85, 26)}
        chest, = projection["blockEntities"]
        stack, = chest["inventory"]
        assert stack["id"] == "minecraft:paper" and stack["count"] == 9 and stack["slot"] == 4
        self.note("installation", {"worldPorts": LOCATIONS, "fixtures": run["fixtures"],
                                   "ticketStock": stack, "planId": run["planId"]})
        q, r = p / "src/quay.rsl", p / "src/relay.rsl"
        text, hardware = q.read_bytes(), r.read_bytes()
        with self.client() as sdk:
            bp = sdk.blueprint_read(ref, project=p, full=True)
            self.record("read", bp)
            assert len(bp["cells"]) == 26 and bp["blockEntities"] == projection["blockEntities"]
            relays = {xyz(x["pos"]): x for x in bp["cells"] if x["block"] == "minecraft:repeater"}
            assert all(x["state"]["facing"] == "north" for x in relays.values())
            assert {pos: int(v["state"]["delay"]) for pos, v in relays.items()} == {
                (-4, 1, -2): 4, (-4, 1, 0): 1, (-4, 1, 1): 2,
                (2, 1, -2): 1, (2, 1, 0): 1, (2, 1, 1): 4}
            src = relays[(2, 1, 1)]["sources"]["delay"]
            assert src["path"] == "ferry.trim" and src["file"] == "src/quay.rsl" and src["line"] == 6
            self.note("trimSource", src)
            try:
                delta = edit(text, b"return 14gt", b"return 16gt")
                changed_quay, changed_relay = other_revision(text, hardware)
                q.write_bytes(changed_quay)
                r.write_bytes(changed_relay)
                changed = self.record("altered", sdk.design_compile(project=p, test="Rendezvous"))
                assert changed["counts"]["minecraft:cobblestone"] == 13
                other = sdk.installation_read(changed["candidateId"], project=p, spec_id=changed["specId"])
                altered_stock = other["projections"][changed["candidateId"]]["blockEntities"][0]["inventory"]
                assert altered_stock[0]["count"] == 7 and other["runs"][0]["ports"] != run["ports"]
                old = self.record("install-after", sdk.installation_read(ref, project=p, spec_id=b["specId"]))
                assert old == ins and sdk.blueprint_read(ref, project=p, full=True) == bp
                self.note("sourceIsolation", {"oldInstallationUnchanged": True, "oldReadUnchanged": True,
                                             "newStock": altered_stock, "newCounts": changed["counts"],
                                             "newWorldPorts": {v["port"]["name"]: xyz(v["world"])
                                                               for v in other["runs"][0]["ports"]}})
                r.write_bytes(hardware)
                errors = []
                for code, bad, line in [
                    ("DELAY", edit(text, b"trim = 4rt", b"trim = 5rt"), 14),
                    ("PRIVATE_DECLARATION", edit(text, b"gear.Tickets()", b"gear.Pier()"), 7),
                    ("TYPE_MISMATCH", edit(text, b"[4rt, 1rt]", b"[4rt]"), 5),
                ]:
                    q.write_bytes(bad)
                    try:
                        sdk.design_compile(project=p, test="Rendezvous")
                    except self.rsl.RslError as e:
                        err = self.record(code, e.error)
                        assert err["code"] == code and err["diagnostics"][0]["source"]["line"] == line
                        errors.append(keep(err, "code", "message"))
                    else:
                        raise AssertionError("Accepted invalid project " + code)
                q.write_bytes(delta)
                t = self.record("changed-goal", sdk.design_compile(project=p, test="Rendezvous"))
                diff = sdk.design_diff(ref, t["candidateId"], project=p)
                assert not diff["physicalChanges"] and b["designId"] == t["designId"]
                assert t["specId"] != b["specId"] and b["revision"] != t["revision"]
                self.note("changedGoal", {**keep(t, *IDENTITY), "physicalChanges": diff["physicalChanges"]})
                try:
                    sdk.design_patch(b["revision"], [TRIM], project=p, blueprint=ref, spec_id=b["specId"])
                except self.rsl.RslError as e:
                    err = self.record("STALE_REVISION", e.error)
                    assert err["code"] == "STALE_REVISION" and q.read_bytes() == delta
                    errors.append(keep(err, "code", "message"))
                else:
                    raise AssertionError("Patch based on a stale source revision was accepted")
            finally:
                q.write_bytes(text)
                r.write_bytes(hardware)
            binding = dict(project=p, blueprint=ref, spec_id=b["specId"])
            try:
                sdk.design_patch(b["revision"], [{"path": "tug.trim", "before": "2rt", "value": "1rt"}],
                                 **binding)
            except self.rsl.RslError as e:
                err = self.record("OUT_OF_SCOPE", e.error)
                assert err["code"] == "OUT_OF_SCOPE" and "tug.trim" in err["message"]
                errors.append(keep(err, "code", "message"))
            else:
                raise AssertionError("Unapproved tug edit accepted")
            self.note("rejections", errors)
            fixed = self.record("fixed", sdk.design_patch(b["revision"], [TRIM], **binding))
            assert q.read_bytes() == text and r.read_bytes() == hardware
            assert fixed["parentCandidateId"] == ref and fixed["specId"] == b["specId"]
            diff = self.record("fixed-diff", sdk.design_diff(ref, fixed["candidateId"], project=p))
            ch, = diff["physicalChanges"]
            assert xyz(ch["pos"]) == (2, 1, 1) and ch["sourcePath"] == "ferry.trim"
            assert (ch["property"], ch["before"], ch["after"]) == ("delay", "4", "3")
            self.note("fixed", {**keep(fixed, *IDENTITY, "parentCandidateId"), "physicalChanges": [ch]})
        with self.client(mcp=True) as mcp:
            assert mcp.blueprint_read(ref, project=p, full=True) == bp
            assert mcp.installation_read(ref, project=p, spec_id=b["specId"]) == ins
            self.note("static", "PASS")

    def archive(self, run=None):
        b = self.read("base")
        ref = b["candidateId"]
        label = "with-history" if run else "saved"
        archive = self.work / (label + ".rsproj")
        target = self.work / (label + "-project")
        with self.client() as sdk:
            exported = self.record(label + "-export", sdk.project_export(
                ref, archive, project=self.project, spec_id=b["specId"],
                runs=[run["runId"]] if run else None))
            assert exported["candidateId"] == ref
        with self.client(mcp=True) as mcp:
            imported = self.record(label + "-import", mcp.project_import(archive, target))
            assert imported["currentSemantics"] and imported["canRead"] and imported["canRetest"]
            assert not any(imported[k] for k in ("missingFiles", "missingDependencies", "missingDependencySources"))
            assert mcp.blueprint_read(ref, project=target, full=True) == self.read("read")
            assert mcp.installation_read(ref, project=target, spec_id=b["specId"]) == self.read("install")
            fresh = mcp.design_compile(project=target, test="Rendezvous")
            assert all(fresh[k] == b[k] for k in ("revision", "designId", "profileId", "specId"))
            diff = mcp.design_diff(ref, fresh["candidateId"], project=target)
            assert not diff["physicalChanges"]
            summary = {**keep(imported, "candidateId", "specId", "canRead", "canCompile", "canRetest",
                              "missingFiles", "missingDependencies", "indexedRuns"),
                       "unchangedInstallation": True, "unchangedBlueprint": True,
                       "rebuilt": keep(fresh, *IDENTITY), "physicalChanges": diff["physicalChanges"]}
            if run:
                replay = self.record("archive-replay", mcp.sim_run(ref, project=target, report=run["runId"]))
                assert replay["status"] == "FAIL" and replay["specId"] == b["specId"]
                summary["replay"] = keep(replay, "status", "specId", "runId", "candidateId")
                shutil.copyfile(archive, self.result / "quay.rsproj")
            self.note(label, summary)

    def archive_pair(self, source=None):
        """Check that selecting a restored child preserves its relationship to the parent."""
        source = source or self.work
        parent = load(source / "corrected.json")
        child = load(source / "restore.json")
        ref, spec = parent["candidateId"], parent["specId"]
        runs = [parent["runId"], child["runId"]]
        path = Path(parent["history"]["trials"][0]["snapshots"][0]["path"])
        snapshot = source / "port/out/runs" / runs[0] / path
        archive = self.work / "quay-fixed.rsproj"
        target = self.work / "quay-fixed-import"
        with self.client() as sdk:
            exp = self.record("export-fixed", sdk.project_export(
                ref, archive, project=source / "port", spec_id=spec, runs=runs, extras=[str(snapshot)]))
            assert exp["candidateId"] == ref and exp["specId"] == spec
        with self.client(mcp=True) as mcp:
            imp = self.record("import-fixed", mcp.project_import(archive, target))
            assert set(imp["indexedRuns"]) == set(runs) and not imp["missingFiles"]
            location = target / "out/runs" / runs[0] / path
            assert location.is_file() and location.stat().st_size
            assert load(snapshot) == load(location)
            record = mcp.history_show(runs[0], 8, project=target, phase="pre")["trials"][0]
            available, = record["history"]["snapshots"]
            assert available["saved"] and available["available"]
            branch = load(target / "out/runs" / runs[1] / "report.json")["branch"]
            assert branch["parentRunId"] == runs[0] and not branch["exploratory"]
            assert branch["baseSpecId"] == spec and branch["mode"] == "L3"
            comparison = mcp.history_compare(*runs, project=target)
            assert comparison["identical"] and comparison["range"] == "complete"
            history = []
            for rid in runs:
                spec_read = mcp.spec_read(project=target, spec_from_run=rid)
                assert spec_read["specId"] == spec and spec_read["revision"] == parent["specRevision"]
                verdict = mcp.sim_run(ref, project=target, report=rid)
                assert verdict["status"] == "PASS" and verdict["runId"] == rid
                history.append(keep(verdict, "candidateId", "specId", "runId", "status"))
            rebuilt = mcp.design_compile(project=target, test="Rendezvous")
            changes = mcp.design_diff(ref, rebuilt["candidateId"], project=target)["physicalChanges"]
            assert not changes and rebuilt["designId"] == parent["designId"]
        self.note("archivePair", {"indexedRuns": imp["indexedRuns"], "comparison": comparison,
                                  "branch": keep(branch, "parentRunId", "baseSpecId", "at", "phase",
                                                 "mode", "exploratory", "comparison"),
                                  "replays": history, "physicalChanges": changes, "snapshot": path.as_posix(),
                                  "snapshotStatus": keep(available, "gt", "phase", "saved", "available"),
                                  "snapshotBytes": location.stat().st_size, "sameSnapshotData": True,
                                  "sameSnapshotBytes": snapshot.read_bytes() == location.read_bytes()})
        shutil.copyfile(archive, self.result / archive.name)

    def archive_without_snapshot(self):
        parent, child = self.read("corrected"), self.read("restore")
        with self.client() as sdk:
            for label, selected in [("child-only", child), ("parent-only", parent)]:
                if label in self.summary:
                    continue
                archive, project = self.work / (label + ".rsproj"), self.work / label
                request = [selected["runId"]]
                exp = sdk.project_export(parent["candidateId"], archive, project=self.project,
                                         spec_id=parent["specId"], runs=request)
                imp = sdk.project_import(archive, project)
                assert set(imp["indexedRuns"]) == set(request + [parent["runId"]])
                assert not list(project.rglob("*.rssp"))
                trial = sdk.history_show(parent["runId"], 8, phase="pre", project=project)["trials"][0]
                snap, = trial["history"]["snapshots"]
                assert snap["saved"] and not snap["available"]
                assert snap["availabilityReason"] == "SNAPSHOT_FILE_MISSING"
                self.note(label, {"requested": request, "exported": exp["runs"], "imported": imp["indexedRuns"],
                                  "snapshot": keep(snap, "gt", "phase", "saved", "available", "availabilityReason")})

    def portable_restore(self):
        if not (self.work / "portable.json").exists():
            cmd = [sys.executable, "-B", str(HERE / "native.py"), "--import-restore", str(self.work)]
            if LANE.exists():
                cmd.insert(2, str(LANE))
            subprocess.run(cmd, cwd=ROOT, check=True)
        new = self.read("portable")
        project = self.work / "quay-fixed-import"
        link = self.summary["archivePair"]["branch"]
        original = load(project / "out/runs" / link["parentRunId"] / "report.json")
        assert new["status"] == "PASS" and new["level"] == "L3"
        assert new["runId"] not in self.summary["archivePair"]["indexedRuns"]
        assert new["branch"]["parentRunId"] == link["parentRunId"] and new["branch"]["comparison"] == "MATCH"
        assert new["branch"]["checkpoint"]["cursorVerified"] and new["branch"]["checkpoint"]["applied"]
        assert Path(new["branch"]["snapshot"]).resolve().is_relative_to(project.resolve())
        assert all(new[k] == original[k] for k in ("candidateId", "profileId", "specId", "specRevision", "planId"))
        data = load(Path(new["report"]).with_name("observations.json"))
        assert data["receipt"]["runId"] == new["runId"]
        assert data["receipt"]["specRevision"] == original["specRevision"]
        with self.client() as sdk:
            comp = sdk.history_compare(original["runId"], new["runId"], project=project)
            assert comp["identical"] and comp["range"] == "complete"
        self.note("portableRestore", {**keep(new, "runId", "level", "specId", "candidateId", "profileId",
                                              "planId", "specRevision", "status", "observedEdges"),
                                      "snapshotInImportedProject": True, "comparison": comp})

    def measure(self, recovery_only):
        mode = "--recovery-only" if recovery_only else "--campaign"
        cmd = [sys.executable, "-B", str(HERE / "native.py"), mode, str(self.work)]
        if LANE.exists():
            cmd.insert(2, str(LANE))
        print("Running serial native trials through", cmd[2], flush=True)
        subprocess.run(cmd, cwd=ROOT, check=True)

    def check_run(self, label, candidate, edge, status):
        run, design, base = map(self.read, (label, candidate, "base"))
        obs = load(Path(run["report"]).with_name("observations.json"))
        ids = ("candidateId", "specId", "runId", "planId")
        assert all(run[k] == obs[k] == obs["receipt"][k] for k in ids)
        assert run["candidateId"] == design["candidateId"] and run["candidateRevision"] == design["revision"]
        assert run["specId"] == base["specId"]
        if label != "restore":
            assert run["specRevision"] == obs["receipt"]["specRevision"] == base["revision"]
        assert run["profileId"] == base["profileId"] and run["profileCheck"]["status"] == "COMPATIBLE"
        assert run["status"] == status and run["complete"] and not run["unexecuted"]
        assert run["ports"] == {"tugCall": "PASS", "ferryCall": "PASS",
                                "tugBell": "PASS", "ferryBell": status}
        assert all(c["status"] == "PASS" for c in run["checks"] if c["ports"] != ["ferryBell"])
        assert obs["minecraft"] == "26.4.1" and xyz(obs["mounts"]["main"]) == (-17, 84, 30)
        assert Counter(v["block"] for v in obs["cells"]) == COUNTS
        assert all(v["canSurvive"] and v["block"] in v["actualState"] for v in obs["cells"])
        assert {k: xyz(v["world"]) for k, v in obs["ports"].items()} == LOCATIONS
        assert {xyz(v["drive"]) for v in obs["ports"].values() if "drive" in v} == {
            (-21, 85, 26), (-15, 85, 26)}
        relays = {xyz(c["world"]): c["actualState"] for c in obs["cells"]
                  if c["block"] == "minecraft:repeater"}
        for point, setting in {(-21, 85, 28): 4, (-21, 85, 30): 1, (-21, 85, 31): 2,
                               (-15, 85, 28): 1, (-15, 85, 30): 1, (-15, 85, 31): 4 if edge == 16 else 3}.items():
            assert f"delay={setting}" in relays[point] and "facing=north" in relays[point]
        tr, = obs["trials"]
        assert tr["complete"] and tr["duration"] == 19 and tr["warmup"] == 20
        assert {(c["x"], c["z"]) for c in tr["chunks"] if c["loaded"]} >= {
            (-2, 1), (-2, 2), (-1, 1), (-1, 2)}
        chest, = obs["initialContentsByTrial"][0]
        assert xyz(chest["world"]) == (-18, 85, 29)
        assert chest["inventory"] == [{"id": "minecraft:paper", "count": 9, "slot": 4}]
        remaining, = tr["history"]["endingInventory"]
        assert (remaining["holder"], remaining["count"], remaining["item"]) == (
            "main@-1,1,-1#4", 9, "minecraft:paper")
        drives = [v for v in tr["driveReadbacks"] if v["stage"] == "timeline"]
        assert [(v["port"], v["gt"], v["effectiveGt"], v["contact"]) for v in drives] == [
            ("tugCall", 0, 0, 15), ("ferryCall", 4, 4, 15)]
        # Derive each level directly from the hand-calculated delay, independently of the verdict.
        samples = [s for s in tr["samples"] if s["gt"] >= 0]
        assert [(s["gt"], s["phase"]) for s in samples] == [
            (gt, phase) for gt in range(20) for phase in ("pre", "post")]
        for sample in samples:
            gt, post = sample["gt"], sample["phase"] == "post"
            assert {k: bool(v) for k, v in sample["values"].items()} == {
                "tugCall": gt > 0 or post, "ferryCall": gt > 4 or (gt == 4 and post),
                "tugBell": gt >= 14, "ferryBell": gt >= edge}, sample
        edges = {c["edge"]["port"]: c["edge"] for c in run["checks"] if "edge" in c}
        for port, gt in (("tugBell", 14), ("ferryBell", edge)):
            e = edges[port]
            assert (e["kind"], e["expected"], e["gt"], e["phase"]) == ("firstRise", 14, gt, "pre")
        if status == "FAIL":
            diag, = run["diagnostics"]
            assert (diag["code"], diag["port"], diag["expectedGt"], diag["observedGt"]) == (
                "TIMING_LATE", "ferryBell", 14, 16)
        initial, = [e for e in tr["events"] if e["kind"] == "item.initial"]
        item, = [e for e in tr["history"]["events"] if e["kind"] == "initial"]
        key = ("seq", "gt", "phase")
        with self.client() as sdk:
            zero = sdk.trace_read(run["runId"], project=self.project, view="events", start=0, end=0, phase="pre")
            following = sdk.trace_read(run["runId"], project=self.project, view="events", start=0, end=0, phase="post")
            pre = sdk.history_show(run["runId"], 0, project=self.project, phase="pre")["trials"][0]
        # Outer phase describes the native segment. The nested phase identifies a sampling boundary.
        at_zero = [keep(e, *key, "samplePhase") for e in zero["events"] if e["kind"] == "item.initial"]
        history_event, = [e for e in pre["history"]["events"] if e["kind"] == "initial"]
        boundary, = pre["history"]["boundaries"]
        stock, = boundary["inventory"]
        clock_ok = (initial["phase"] == "tick" and initial["gt"] == 0 and item["phase"] == "pre"
                    and ("samplePhase" not in initial or initial["samplePhase"] == "pre")
                    and keep(initial, "seq", "gt") == keep(item, "seq", "gt")
                    and keep(initial["data"], *key) == keep(item, *key) == keep(history_event, *key)
                    and keep(boundary, *key) == keep(item, *key)
                    and stock == {"holder": "main@-1,1,-1#4", "item": "minecraft:paper", "count": 9}
                    and at_zero == [keep(initial, *key, "samplePhase")]
                    and not any(e["kind"] == "item.initial" for e in following["events"]))
        summary = {**keep(run, *ids, "designId", "profileId", "candidateRevision", "specRevision",
                          "status", "ports", "advancedGt", "sampleCoverage"),
                   "nativeObservation": {"minecraft": obs["minecraft"], "stock": chest,
                                         "remaining": remaining, "mounts": obs["mounts"],
                                         "actualStates": [keep(c, "world", "actualState", "canSurvive")
                                                          for c in obs["cells"] if c["block"] == "minecraft:repeater"],
                                         "drives": [keep(v, "port", "effectiveGt", "contact", "contactWorld")
                                                    for v in drives], "starts": edges,
                                         "allFourPortsMatchAtBoundaries": len(samples)},
                   "initialClock": {"event": keep(initial, *key, "samplePhase"), "nested": keep(initial["data"], *key),
                                    "inventory": keep(item, *key), "traceAtZero": at_zero,
                                    "sampleAtZero": boundary,
                                    "status": "PASS" if clock_ok else "FAIL"}}
        self.note(label, summary)
        save(self.result / (label + "-waveform.json"), {
            **keep(run, *ids), "samples": [keep(v, "gt", "phase", "values") for v in samples],
            "events": [keep(e, "seq", "gt", "phase", "kind", "port", "world", "before", "after")
                       for e in tr["events"]], "checks": run["checks"]})

    def clients(self):
        x = self.read("original")
        rid, ref, p = x["runId"], x["candidateId"], self.project
        args = ("--report", rid, "--port", "ferryBell")
        loc = self.command("cli-location", "locate", ref, *args)
        trace = self.command("cli-trace", "trace", rid, "--port", "ferryBell", "--from", "13gt", "--to", "17gt")
        replay = self.command("cli-replay", "test", "--blueprint", ref, "--report", rid, expected=1)
        assert replay["status"] == "FAIL" and replay["runId"] == rid
        assert xyz(loc["world"]) == (-15, 85, 32) and xyz(loc["upstreamWorld"]) == (-15, 85, 31)
        assert loc["upstreamSource"]["path"] == "ferry.trim" and loc["upstreamValue"] == "4rt"
        assert [(v["gt"], v["phase"], bool(v["value"])) for v in trace["samples"]] == [
            (gt, phase, gt >= 16) for gt in range(13, 18) for phase in ("pre", "post")]
        for tag in ("python", "mcp"):
            with self.client(mcp=tag == "mcp") as client:
                q = client.design_query(ref, project=p, report=rid, port="ferryBell")
                assert q["candidateId"] == ref and q["specId"] == x["specId"] and q["status"] == "FAIL"
                assert client.spec_read(project=p, spec_from_run=rid)["specId"] == x["specId"]
                loc2 = client.source_locate(ref, project=p, report=rid, port="ferryBell")
                trace2 = client.trace_read(rid, project=p, port="ferryBell", start=13, end=17)
                assert loc2 == loc and trace2 == trace
                rejudged = client.sim_run(ref, project=p, report=rid)
                assert rejudged["checks"] == replay["checks"] == x["checks"]
                boundary = client.history_show(rid, 4, project=p, phase="post")
                assert boundary["trials"][0]["samples"][0]["values"]["ferryCall"] == 15
                self.note(tag, {**keep(rejudged, "candidateId", "specId", "runId", "status"),
                                "sameChecks": True, "sameTrace": True, "sameSource": True,
                                "history": keep(boundary, "level", "gt", "phase")})
        self.note("cli", {**keep(loc, "candidateId", "specId", "runId", "gt", "phase", "world",
                                "upstreamWorld", "upstreamValue", "upstreamSource"), "samples": trace["samples"]})

    def history_views(self, project, rid):
        views = []
        with self.client() as sdk:
            for gt, phase, port in [(0, "pre", None), (0, "post", "tugCall"),
                                    (4, "post", "ferryCall"), (14, "pre", None), (16, "pre", None)]:
                h = sdk.history_show(rid, gt, project=project, phase=phase)["trials"][0]
                t = sdk.trace_read(rid, project=project, start=gt, end=gt, phase=phase, view="events")
                fields = ("seq", "gt", "phase", "samplePhase", "kind", "world", "port")
                events = [keep(e, *fields) for e in h["events"]]
                traced = [keep(e, *fields) for e in t["events"]]
                drives = [keep(d, "gt", "port", "contact", "status") for d in h["driveReadbacks"]]
                assert events and events == traced, (gt, phase, events, traced)
                assert drives == ([] if port is None else [
                    {"gt": gt, "port": port, "contact": 15, "status": "APPLIED"}])
                views.append({"gt": gt, "phase": phase, "matchedTrace": True, "events": events,
                              "driveReadbacks": drives})
        self.note("historyViews", {"runId": rid, "views": views})

    def recovery(self):
        before, after = self.read("corrected"), self.read("restore")
        branch = after["branch"]
        assert before["runId"] != after["runId"] and branch["parentRunId"] == before["runId"]
        assert before["checks"] == after["checks"] and before["planId"] == after["planId"]
        assert (after["level"], branch["mode"], branch["comparison"]) == ("L3", "L3", "MATCH")
        saved, = before["history"]["trials"][0]["snapshots"]
        loaded, = after["history"]["trials"][0]["snapshots"]
        assert saved["saved"] and (Path(before["report"]).parent / saved["path"]).is_file()
        assert loaded["applied"] and loaded["cursorVerified"] and loaded["parentRunId"] == before["runId"]
        assert (loaded["gt"], loaded["phase"]) == (8, "pre")
        state, = loaded["coverage"]
        assert state["inventories"] == 1 and len(state["chunks"]) == 4
        assert sorted(t["remaining"] for t in state["blockTicks"] if t["id"] == "minecraft:repeater") == [2, 6]
        traces = [load(Path(r["report"]).with_name("observations.json")) for r in (before, after)]
        trials = [o["trials"][0] for o in traces]
        assert trials[0]["samples"] == trials[1]["samples"]
        def ordered_events(trial):
            return [keep(e, "gt", "phase", "seq", "kind", "world", "before", "after", "port", "actionSeq")
                    for e in trial["events"]]
        assert ordered_events(trials[0]) == ordered_events(trials[1])
        with self.client() as sdk:
            comp = sdk.history_compare(before["runId"], after["runId"], project=self.project)
            assert comp["identical"] and comp["range"] == "complete"
            lookup = sdk.spec_read(project=self.project, spec_from_run=after["runId"])
            assert lookup["specId"] == after["specId"]
            by_id = sdk.spec_read(project=self.project, spec_id=after["specId"])
            assert by_id["revision"] == self.read("base")["revision"]
            replay = sdk.sim_run(after["candidateId"], project=self.project, report=after["runId"])
            assert replay["status"] == "PASS" and replay["checks"] == after["checks"]
        revisions = {"bySpec": by_id["revision"], "byRestoredRun": lookup.get("revision"),
                     "reported": after.get("specRevision"), "receipt": traces[1]["receipt"].get("specRevision")}
        revisions["status"] = "PASS" if len(set(revisions.values())) == 1 else "FAIL"
        self.note("readback", {"level": after["level"], "comparison": comp, "checkpoint": loaded,
                              "tickUsage": traces[1]["tickUsage"], "specRevision": revisions,
                              "equalRecordedBoundaries": len(trials[0]["samples"]),
                              "equalOrderedEvents": len(trials[0]["events"])})

    def evaluate(self, recovery_only=False):
        labels = ["corrected", "restore"]
        if not recovery_only:
            self.check_run("original", "base", 16, "FAIL")
            self.check_run("retake", "changed-goal", 16, "FAIL")
            labels.extend(["original", "retake"])
        self.check_run("corrected", "fixed", 14, "PASS")
        self.check_run("restore", "fixed", 14, "PASS")
        runs = [self.summary[name] for name in labels]
        assert len({r["runId"] for r in runs}) == len(labels) and len({r["specId"] for r in runs}) == 1
        if not recovery_only:
            self.clients()
            self.history_views(self.project, self.summary["original"]["runId"])
        self.recovery()
        findings = []
        if any(r["initialClock"]["status"] != "PASS" for r in runs):
            findings.append("Initial inventory event disagrees with the timeline or is absent at 0gt.")
        if self.summary["readback"]["specRevision"]["status"] != "PASS":
            findings.append("The restored run does not preserve the original specification revision.")
        self.note("findings", findings)
        return findings


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("dist", type=Path, help="Unpacked delivery kit directory")
    parser.add_argument("--label", default=time.strftime("quay-%Y%m%d-%H%M%S"))
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--static-only", action="store_true")
    mode.add_argument("--recovery-only", action="store_true")
    options = parser.parse_args()
    if Path(options.label).name != options.label or options.label in {"", ".", ".."}:
        parser.error("label must be a single directory name")
    audit = Audit(options.dist, options.label)
    if audit.summary.get("static") != "PASS":
        audit.static()
    if "saved" not in audit.summary:
        audit.archive()
    if not options.static_only:
        if not (audit.work / "restore.json").exists() or (
                not options.recovery_only and not (audit.work / "retake.json").exists()):
            audit.measure(options.recovery_only)
        findings = audit.evaluate(options.recovery_only)
        if not options.recovery_only and "with-history" not in audit.summary:
            audit.archive(audit.read("original"))
        if not options.recovery_only and "archivePair" not in audit.summary:
            audit.archive_pair()
        if not options.recovery_only:
            audit.archive_without_snapshot()
            audit.portable_restore()
        audit.note("recoveryOnly" if options.recovery_only else "overall", "FAIL" if findings else "PASS")
        if findings:
            raise SystemExit(str(audit.results) + "\n" + "\n".join(findings))
    print(audit.results)


if __name__ == "__main__":
    main()
