from pathlib import Path
import time
from rsl import Client

project = str(Path("examples/twin").resolve())
with Client() as rsl:
    print(rsl.assistant_search(project, query="Lane")["components"])
    trial = rsl.assistant_generate(project, test="Timing")
    if trial["status"] == "FAIL":
        first = trial["candidates"][0]
        target = dict(blueprint=first["blueprint"], report=first["report"])
        print(rsl.assistant_locate(project, **target)["diagnostics"])
        job = rsl.assistant_repair(project, **target, backend="off",
                                   root_job_id=trial["rootJobId"])
        while not rsl.job_status(job["jobId"], project=project)["done"]:
            time.sleep(0.5)
        state = rsl.job_result(job["jobId"], project=project)
        fixed = state.get("result") or state
        print(fixed["status"], fixed.get("changes"), fixed.get("stopReason"))
assert fixed["status"]=="PASS" and job["jobId"] == trial["rootJobId"]
