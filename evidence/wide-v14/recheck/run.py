"""I4. Prepare, then run the isolated part, one diagnostic trial and the full frozen group via MCP."""
import argparse
import json
import os
from pathlib import Path
import shutil
import sys
import time

HERE = Path(__file__).resolve().parent
PROBE, QUIET, UNIT = ["bench.recheck." + key for key in ("Probe", "Quiet", "Isolated")]


def require(ok, detail):
    if not ok:
        raise ValueError(detail)


def load(path):
    return json.loads(path.read_text(encoding="utf-8"))


def save(path, obj):
    path.write_text(json.dumps(obj, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return obj


class Run:
    def __init__(self, args):
        self.kit, self.work = args.kit.resolve(), args.work.resolve()
        self.project = self.work / "project"
        self.source = self.project / "src/Junction.rsl"
        self.runs = self.work / "runs"
        sys.path.insert(0, str(self.kit / "sdk/python"))
        import rsl
        self.sdk = rsl
        self.work.mkdir(parents=True, exist_ok=True)
        if args.phase == "prepare":
            self.create()
        require(load(self.work / "kit.json")["kit"] == str(self.kit), self.kit)
        os.environ.update(RSL_HOME=str(self.kit), RSL_LIBRARY=str(self.kit / "library"))
        java = args.java or Path(os.environ["JAVA_HOME"]) / "bin/java"
        self.command = [str(java), "-Xmx192m", "-XX:ActiveProcessorCount=1", "-XX:TieredStopAtLevel=1",
                        "-Dfile.encoding=UTF-8", "-cp", str(self.kit / "tools/lib/*"), "dev.rsl.tools.Main"]

    def create(self):
        self.source.parent.mkdir(parents=True)
        template = self.kit / "examples/logic-lab"
        shutil.copytree(template / "profiles", self.project / "profiles")
        shutil.copyfile(template / "rsl.lock", self.project / "rsl.lock")
        text = (template / "rsl.toml").read_text(encoding="utf-8")
        text = text.replace("bench.word.WordStep", "bench.recheck.Junction").replace("bench.word", "bench.recheck")
        (self.project / "rsl.toml").write_text(text, encoding="utf-8", newline="\n")
        self.source.write_text((HERE / "Junction.rsl").read_text(encoding="utf-8"), encoding="utf-8", newline="\n")
        save(self.work / "kit.json", dict(kit=str(self.kit)))

    def call(self, phase):
        with self.sdk.Client(self.command, cwd=self.project, mcp=True, journal=self.work / "mcp.jsonl") as client:
            self.client = client
            if phase == "prepare":
                self.prepare()
            else:
                self.native(phase)

    def record(self, name, value):
        print(name, {k: value[k] for k in ("status", "entry", "specId", "candidateId", "runId", "attempt")
                     if k in value}, flush=True)
        return save(self.work / (name + ".json"), value)

    def read(self, name):
        return load(self.work / (name + ".json"))

    def prepare(self):
        c, p = self.client, self.project
        tools = {item["name"]: item["inputSchema"] for item in c.tools()}
        require("view" in tools["design_diff"]["properties"], "kit lacks impact view")
        info = self.record("inspect", c.project_inspect(p))
        base = self.record("base", c.design_compile(project=p, test=PROBE, revision=info["revision"]))
        root = base["rootJobId"]
        group = self.record("group", c.spec_freeze(base["blueprint"], project=p, tests=[PROBE, QUIET],
                                                  revision=info["revision"], root_job_id=root))
        text = self.source.read_text(encoding="utf-8")
        require(text.count("= mc.glass") == 1, "unexpected fixture")
        changed = text.replace("= mc.glass", "= repeater(output = +Z, delay = 1rt)")
        self.source.write_text(changed, encoding="utf-8", newline="\n")
        child = self.record("changed", c.design_compile(project=p, spec_id=group["specId"],
                                                      incremental_from=base["blueprint"], root_job_id=root))
        require(child["cells"] == base["cells"] and child["specId"] == group["specId"], "changed binding")
        for name, spec in (("impact-group", group["specId"]), ("impact-single", base["specId"])):
            page = self.record(name, c.design_diff(base["blueprint"], child["blueprint"], project=p,
                                                  view="impact", spec=spec, limit=100))
            require(page["next"] is None and page["regression"]["binding"] == "COMPATIBLE", name)
        impact = self.read("impact-group")
        rows = [r for r in impact["items"] if "trialIndex" in r]
        require([(r["memberIndex"], r["test"], r["trial"]) for r in rows] ==
                [(0, PROBE, "case-1"), (0, PROBE, "case-2"), (1, QUIET, "case-1")], rows)
        require(rows[0]["planId"] != rows[2]["planId"] and all(r["role"] == "dut" for r in rows), rows)
        require("recommendation" not in impact["regression"] and
                impact["regression"]["requiredOperation"] == "sim_run", impact["regression"])
        single = self.read("impact-single")["regression"]
        rec = single["recommendation"]
        require(rec["operation"] == "sim_batch" and rec["arguments"]["spec"] == base["specId"]
                and rec["arguments"]["blueprint"] == child["blueprint"]
                and {"trial": "case-1"} in rec["arguments"]["cases"], rec)
        isolated = self.record("isolated", c.design_compile(project=p, test=UNIT, root_job_id=root))
        original = load(Path(isolated["spec"]))["trials"][0]
        # Both members retain their names, but the meaning of case-1 changes in the live workspace.
        current = changed.replace("in [true, false]", "in [false, true]").replace("in [true]", "in [false]")
        self.source.write_text(current, encoding="utf-8", newline="\n")
        info = self.record("edited", c.project_inspect(p))
        newer = self.record("workspace", c.spec_freeze(child["blueprint"], project=p, tests=[PROBE, QUIET],
                                                    revision=info["revision"], root_job_id=root))
        frozen = self.record("frozen", c.spec_read(project=p, blueprint=child["blueprint"], spec_id=group["specId"]))
        one = self.record("single", c.spec_read(project=p, blueprint=child["blueprint"], spec_id=base["specId"]))
        require(frozen["members"] == group["members"] and frozen["members"][:1] == one["members"], "frozen group")
        require(newer["specId"] != frozen["specId"] and all(x != y for x, y in zip(newer["members"], frozen["members"])),
                "test mutation did not change both members")
        active = one["members"][0]["scenario"]["trials"][0]
        def data(t):
            return [(a["gt"], a["data"]["value"]) for a in t["actions"] if a.get("port") == "data"]
        require(data(original) == data(active) and original["warmup"] == active["warmup"] and
                original["duration"] == active["duration"], [data(original), data(active), original["duration"], active["duration"]])
        self.record("prepared", dict(rootJobId=root, data=data(active), warmup=active["warmup"],
                                     duration=active["duration"], firstArm=active["actions"][2]["data"]["value"]))

    def wait(self, name, submitted):
        self.record(name + "-submission", submitted)
        job = submitted["jobId"]
        while True:
            state = self.client.job_status(job, project=self.project)
            if state["done"]:
                break
            time.sleep(0.5)
        self.record(name + "-status", state)
        full = self.client.job_result(job, project=self.project)
        result = self.record(name, full["result"])
        require(result["attempt"] == submitted["attempt"], "wrong attempt")
        return result

    def native(self, phase):
        c, p = self.client, self.project
        info = self.read("prepared")
        common = dict(project=p, root_job_id=info["rootJobId"], results=self.runs, offline=True)
        child = self.read("changed")["blueprint"]
        group = self.read("frozen")
        if phase == "unit":
            part = self.read("isolated")
            result = self.wait(phase, c.sim_run(part["blueprint"], spec_id=part["specId"], **common))
            require(result["status"] == "PASS", result.get("message", result["status"]))
        elif phase == "batch":
            require(self.read("unit")["status"] == "PASS", "run the component first")
            args = self.read("impact-single")["regression"]["recommendation"]["arguments"]
            trial = next(case for case in args["cases"] if case["trial"] == "case-1")
            result = self.wait(phase, c.sim_batch(args["blueprint"], spec=args["spec"], cases=[trial], **common))
            require(result.get("baseSpecId") == args["spec"] and len(result["completed"]) == 1,
                    result.get("message", "not an independent diagnostic trial"))
        elif phase == "whole":
            self.read("batch")
            result = self.wait(phase, c.sim_run(child, spec_id=group["specId"], **common))
            require(result.get("specId") == group["specId"] and len(result["members"]) == 2,
                    result.get("message", "not the complete original group"))
        elif phase == "ambiguity":
            member = self.read("whole")["members"][0]
            for label, selector in (("reject-group", dict(spec=group["specId"])),
                                    ("reject-member", dict(spec_from_run=member["runId"]))):
                submitted = c.sim_batch(child, project=p, results=self.runs, offline=True,
                                        cases=[{"trial": "case-1"}], budget={"simulationTicks": 1}, **selector)
                denied = self.wait(label, submitted)
                require(denied.get("status") == "ERROR" and "批次诊断须选一项基准" in denied["message"], denied)
                require(not denied["budget"]["counts"].get("SIMULATION", 0) and not denied.get("completed"), label)
        elif phase == "rejudge":
            before = set(self.runs.glob("run-*"))
            for label, result in (("unit", self.read("unit")), ("batch", self.read("batch")["completed"][0]),
                                  ("whole", self.read("whole"))):
                replay = self.record(label + "-rejudge", c.sim_run(project=p, report=result["report"]))
                for key in ("status", "specId", "runId"):
                    require(replay[key] == result[key], (label, key))
                blueprint = self.read("isolated")["blueprint"] if label == "unit" else child
                spec = Path(result["report"]).with_name("acceptance.json") if label == "batch" else result["specId"]
                reuse = c.reuse_check(blueprint, project=p, spec=spec, report=result["report"])
                self.record(label + "-reuse", reuse["evidenceReuse"])
            require(set(self.runs.glob("run-*")) == before, "rejudging unexpectedly created a trial")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("kit", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("--java", type=Path)
    parser.add_argument("--phase", required=True, choices=["prepare", "unit", "batch", "whole", "ambiguity", "rejudge"])
    options = parser.parse_args()
    Run(options).call(options.phase)
