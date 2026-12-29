"""Open historical twin runs with the present CLI, Java, local SDK and MCP."""
from pathlib import Path
import json
import os
import subprocess
import sys
from verify_projects import arguments, invoke, read, save

kit, out, _ = arguments()
root = Path(__file__).resolve().parents[2]
java = Path(os.environ["JAVA_HOME"]) / "bin/java.exe"
records = []
for name in ("twin", "repair", "tamper", "alternative"):
    old = root / "evidence/02/release" / name
    dest = out / name
    candidate = old / "candidate.rsbp"
    report = old / "report.json"
    data = read(report)
    answer = invoke(kit, root, dest, "cli", "test", "--blueprint", candidate, "--report", report)
    assert answer["status"] == "HISTORICAL" and answer["historicalStatus"] == data["status"], answer
    assert read(dest / "cli.json")["exit"] == 3
    subprocess.run([java, "-cp", str(kit / "tools/lib/*"), kit / "scripts/ReadCandidate.java",
                    old, dest / "java-results.json"], check=True)
    raw = subprocess.check_output([sys.executable, "-B", kit / "sdk/python/verify_a02.py", "--blueprint", candidate,
                                   "--report", report, "--out", dest, "--command", kit / "rsl.bat"])
    observation = json.loads(raw.decode("utf-8-sig"))
    assert observation["matched"] and observation["historicalOnly"]
    a, b, c = [read(dest / (transport + "-results.json")) for transport in ("java","sdk","mcp")]
    assert a["verified"] == answer
    for operation in ("design_query","source_locate","trace_read"):
        assert a[operation] == b[operation] == c[operation]
    assert a["design_query"]["historicalStatus"] == data["status"]
    records.append(dict(case=name, runId=data["runId"], warnings=answer["warnings"], **observation))
    print(name, data["status"], "->", answer["status"])
save(out / "comparison.json", records)
