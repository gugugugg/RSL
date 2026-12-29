import time
from rsl import Client

p = "examples/retake"
with Client() as client:
    b = client.design_compile(project=p, test="field.delay.Arrival")
    g = client.spec_freeze(b["candidateId"], project=p, revision=b["revision"],
                           tests=["field.delay.Arrival", "field.delay.Quiescent"])
    job = client.sim_run(b["candidateId"], project=p, spec_id=g["specId"],
                         budget={"work": 10000, "simulationTicks": 96}, offline=True)
    while not client.job_status(job["jobId"])["done"]:
        time.sleep(0.5)
    state = client.job_result(job["jobId"])
    print(state["budget"])
    if state.get("result", {}).get("members"):
        run = state["result"]["members"][1]["runId"]
        same = client.spec_read(project=p, spec_from_run=run)
        print(same["specId"], same["rule"])
assert same["specId"] == g["specId"] and state["result"]["status"]=="PASS" and len(state["result"]["members"])==2
