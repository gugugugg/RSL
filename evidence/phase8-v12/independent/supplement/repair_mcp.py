"""Call a public design operation from a fresh packaged MCP client."""
import json
from pathlib import Path
import sys
import time


def write(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf8")


def run():
    home, operation, request = sys.argv[1:]
    kit = Path(home)
    path = Path(request)
    work = path.parent
    data = json.loads(path.read_bytes())
    selected = {k: data[k] for k in ("project", "report", "blueprint")}
    sys.path.insert(0, str(kit / "sdk/python"))
    from rsl import Client

    with Client(cwd=kit, mcp=True, journal=work / "repair-mcp.jsonl") as client:
        if operation == "design_diagnose":
            names = ("design_diagnose", "design_repair_preview", "design_repair", "acceptance_review")
            tools = {v["name"]: v["inputSchema"] for v in client.tools() if v["name"] in names}
            write(work / "mcp-tools.json", tools)
            assert set(tools) == set(names)
            return client.design_diagnose(**selected)
        selected["root_job_id"] = data["rootJobId"]
        if operation == "design_repair_preview":
            return client.design_repair_preview(**selected)
        if operation != "design_repair":
            raise ValueError(operation)
        handle = client.design_repair(**selected, proposal_id=data["proposalId"],
                                      checkpoints=data["checkpoints"], offline=data["offline"])
        write(work / "repair-handle.json", handle)
        task = handle["jobId"]
        while not client.job_status(task, project=data["project"])["done"]:
            time.sleep(1)
        reply = client.job_result(task, project=data["project"])
        write(work / "repair-job.json", {k: reply[k] for k in ("jobId", "rootJobId", "attempt",
                                                               "operation", "done", "status", "budget")})
        return reply.get("result", reply)


if __name__ == "__main__":
    print(json.dumps(run(), ensure_ascii=False))
