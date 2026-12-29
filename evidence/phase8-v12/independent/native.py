"""Run public RSL measurement commands serially. Called via lane.py on the shared host."""
from __future__ import annotations

import json
import subprocess
import sys
from pathlib import Path


def measure(dist, output, args):
    cmd = [str(dist / "rsl.bat"), *args, "--json"]
    result = subprocess.run(cmd, cwd=dist, capture_output=True)
    output.write_bytes(result.stdout)
    if result.stderr:
        output.with_suffix(".stderr.txt").write_bytes(result.stderr)
    with (output.parent / "measurements.jsonl").open("a", encoding="utf-8") as log:
        log.write(json.dumps({"file": output.name, "argv": cmd, "exit": result.returncode},
                             ensure_ascii=False) + "\n")
    try:
        record = json.loads(result.stdout)
        print(output.name, {k: record[k] for k in ("status", "candidateId", "specId", "runId",
                                                   "error", "message") if k in record}, flush=True)
    except ValueError:
        print(result.stdout[-800:], result.stderr[-800:])
        raise
    return record, result.returncode


def campaign(work, recovery_only=False):
    from verify import other_revision

    dist, project = work / "kit", work / "port"

    def read(label):
        return json.loads((work / (label + ".json")).read_bytes())

    def api(label, op, params):
        data = {"project": str(project), "offline": True, "background": False, **params}
        argv = work / (label + "-arguments.json")
        argv.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
        return measure(dist, work / (label + ".json"), ["api", op, "@" + str(argv)])

    b, other, fixed = map(read, ("base", "changed-goal", "fixed"))
    if not recovery_only and not (work / "original.json").exists():
        q, r = project / "src/quay.rsl", project / "src/relay.rsl"
        text, hardware = q.read_bytes(), r.read_bytes()
        changed_quay, changed_relay = other_revision(text, hardware)
        try:
            q.write_bytes(changed_quay)
            r.write_bytes(changed_relay)
            base, rc = measure(dist, work / "original.json", [
                "test", "--project", str(project), "--blueprint", b["candidateId"],
                "--spec", b["specId"], "--offline"])
            assert rc == 1, rc
        finally:
            q.write_bytes(text)
            r.write_bytes(hardware)
    if not recovery_only and not (work / "retake.json").exists():
        base = read("original")
        assert base["status"] == "FAIL" and base["candidateId"] == b["candidateId"]
        # Leave the altered helper on disk as well as in this candidate's source revision.
        file = project / "src/quay.rsl"
        old = file.read_bytes()
        assert old.count(b"return 14gt") == 1
        try:
            file.write_bytes(old.replace(b"return 14gt", b"return 16gt"))
            retake, rc = measure(dist, work / "retake.json", [
                "test", "--project", str(project), "--blueprint", other["candidateId"],
                "--spec-from-run", base["runId"], "--offline"])
            assert rc == 1, rc
        finally:
            file.write_bytes(old)
    if not (work / "corrected.json").exists():
        api("corrected", "sim_run", {"blueprint": fixed["candidateId"], "specId": b["specId"],
                                     "checkpoints": [8]})
    restored_from = read("corrected")
    if not (work / "restore.json").exists():
        api("restore", "history_restore", {"runId": restored_from["runId"], "at": 8})


def import_restore(work):
    info = json.loads((work / "import-fixed.json").read_bytes())
    project = work / "quay-fixed-import"
    runs = info["indexedRuns"]
    reports = [json.loads((project / "out/runs" / rid / "report.json").read_bytes()) for rid in runs]
    parent, = [r for r in reports if "branch" not in r]
    request = work / "portable-arguments.json"
    request.write_text(json.dumps({"project": str(project), "runId": parent["runId"], "at": 8,
                                   "offline": True, "background": False}, ensure_ascii=False), encoding="utf-8")
    _, rc = measure(work / "kit", work / "portable.json", ["api", "history_restore", "@" + str(request)])
    return rc


if __name__ == "__main__":
    if sys.argv[1] == "--import-restore":
        sys.exit(import_restore(Path(sys.argv[2])))
    elif sys.argv[1] in {"--campaign", "--recovery-only"}:
        campaign(Path(sys.argv[2]), recovery_only=sys.argv[1] == "--recovery-only")
    else:
        dist, out = map(Path, sys.argv[1:3])
        _, code = measure(dist, out, ["test", *sys.argv[3:], "--offline"])
        sys.exit(code)
