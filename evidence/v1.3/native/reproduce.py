"""Run the physical cases through a built distribution and its public MCP client."""
from pathlib import Path
import argparse
import json
import os
import shutil
import sys
import time

from verify import BASE, CASES, check, read

parser = argparse.ArgumentParser()
parser.add_argument("kit", type=Path, help="unpacked RSL distribution")
parser.add_argument("work", type=Path, help="new directory for projects and server runs")
parser.add_argument("--case", action="append", choices=CASES)
args = parser.parse_args()
kit = args.kit.resolve()
work = args.work.resolve()
work.mkdir(parents=True)
sys.path.insert(0, str(kit / "sdk" / "python"))
from rsl import Client

os.environ.update(RSL_HOME=str(kit), RSL_LIBRARY=str(kit / "library"),
                  RSL_STATE_HOME=str(work / "state"), RSL_JOBS=str(work / "jobs"), RSL_DIRECT_ENGINE="1")
command = kit / ("rsl.bat" if os.name == "nt" else "rsl")
for name in args.case or CASES:
    source, project = BASE / name, work / name
    shutil.copytree(source / "src", project / "src")
    for filename in ("rsl.toml", "rsl.lock"):
        shutil.copyfile(source / filename, project / filename)
    (project / "profiles").mkdir()
    shutil.copyfile(kit / "examples/twin/profiles/lab-fabric.json", project / "profiles/lab-fabric.json")
    expected = read(BASE / "kit05" / name / "summary.json")
    with Client([command], cwd=work, mcp=True) as client:
        head = client.project_inspect(str(project))
        build = client.design_compile(project=str(project), test=expected["test"].split(".")[-1],
                                      revision=head["revision"], profile_id=head["profileId"])
        ticket = client.sim_run(build["blueprint"], project=str(project), spec_id=build["specId"],
                                root_job_id=build["rootJobId"], offline=True)
        job = ticket["jobId"]
        while not client.job_status(job, project=str(project))["done"]:
            time.sleep(0.75)
        result = client.job_result(job, project=str(project))
        (project / "job-result.json").write_text(json.dumps(result, ensure_ascii=False, indent=2), "utf-8")
        report = result["result"]
        raw = read(Path(report["report"]).parent / "observations.json")
        trial = raw["trials"][0]
        summary = {key: raw[key] for key in ("runId", "candidateId", "profileId", "planId", "specId", "semanticRevision")}
        summary.update(status=report["status"], test=report["test"], trial=trial["id"], trialIndex=0,
                       readbacks=[], slotRequests=trial["slotRequests"], players=raw["players"],
                       transport=report["transport"], sampleCoverage=report["sampleCoverage"])
        check(trial["history"], summary, raw)
        assert report["status"] == expected["status"], report.get("diagnostics")
        assert report["profileId"] == expected["profileId"]
        assert report["specId"] == expected["specId"]
