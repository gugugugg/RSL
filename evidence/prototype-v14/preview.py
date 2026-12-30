"""Compare a normal CLI invocation with the Python SDK over MCP, including old result pages."""
from pathlib import Path
import argparse
import json
import os
import shutil
import subprocess
import sys
import time

HERE = Path(__file__).resolve().parent
TEST = "bench.word.Issue"


def save(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def project_copy(kit, target):
    (target / "src").mkdir(parents=True)
    for name in ("rsl.lock", "rsl.toml"):
        shutil.copyfile(HERE / "logic" / name, target / name)
    for source in sorted((HERE / "logic/src").glob("*.rsl")):
        shutil.copyfile(source, target / "src" / source.name)
    (target / "profiles").mkdir()
    profile = Path("profiles/lab-fabric.json")
    shutil.copyfile(kit / "examples/twin" / profile, target / profile)


def replace_once(text, old, new):
    if text.count(old) != 1:
        raise ValueError(f"Expected exactly one source occurrence of {old!r}")
    return text.replace(old, new)


def invoke(launcher, project, args):
    proc = subprocess.run([str(launcher), *args, "--project", str(project), "--json"], stdout=subprocess.PIPE)
    value = json.loads(proc.stdout)
    if proc.returncode and not value.get("status") in ("ERROR", "FAIL"):
        raise RuntimeError(value)
    return value


def collect(client, project, *, first_job=None):
    info = client.project_inspect(project)
    assert info["semanticRevision"] == "rsl-1.0-draft.4"
    job = client.logic_preview(project, TEST, revision=info["revision"], profile_id=info["profileId"])
    job_id = job["jobId"]
    while not client.job_status(job_id, project=project)["done"]:
        time.sleep(0.05)
    query = dict(project=project, view="logic", attempt=job["attempt"], limit=7)
    page = first = client.job_result(job_id, **query)
    rows = []
    while True:
        assert page["kind"] == "logic" and page["verdict"] is None and page["complete"]
        assert page["revision"] == info["revision"] and page["offset"] == len(rows)
        assert page["pageRef"] == first["pageRef"]
        rows.extend(page["checkpoints"])
        if page["next"] is None:
            break
        page = client.job_result(job_id, **query, offset=page["next"], page_ref=page["pageRef"])
    assert len(rows) == first["total"] == 31
    result = client.job_result(job_id, project=project)["result"]
    assert rows == result["checkpoints"] and result["verdict"] is None
    assert all(result["metrics"][k] == 0 for k in ("simulationTicks", "nativeTrials", "candidates"))
    if first_job:
        restored = client.job_result(first_job["jobId"], **query, offset=7, page_ref=first_job["pageRef"])
        assert restored["modelId"] == first_job["modelId"]
    return first, result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("kit", type=Path)
    parser.add_argument("work", type=Path)
    args = parser.parse_args()
    kit, work = args.kit.resolve(), args.work.resolve()
    work.mkdir(parents=True, exist_ok=False)
    sys.path.insert(0, str(kit / "sdk/python"))
    import rsl
    launcher = kit / ("rsl.bat" if os.name == "nt" else "rsl")
    project = work / "word"
    project_copy(kit, project)
    file = project / "src/WordStep.rsl"
    original = file.read_bytes().decode("utf-8")
    other = replace_once(original, "[0, 1, 3, 2]", "[3, 1, 0, 2]")
    cases = {
        "base": original,
        "noSeen": replace_once(original, " & !seen", ""),
        "otherImage": other,
        "newExpectation": replace_once(other, ", 2, 2, 13]", ", 28, 28, 13]"),
    }
    cli = invoke(launcher, project, ["logic-preview", TEST])
    assert cli["match"] == 31
    save(work / "cli.json", cli)
    summary, saved = {}, None
    with rsl.Client(launcher, mcp=True) as client:
        exposed = {t["name"]: t for t in client.tools()}
        assert "logic_preview" in exposed
        save(work / "tool.json", exposed["logic_preview"])
        for name, text in cases.items():
            file.write_text(text, encoding="utf-8", newline="\n")
            first, result = collect(client, str(project), first_job=saved)
            if name == "base":
                saved = first
                for key in ("checkpoints", "edges", "drives", "profileId", "revision", "modelId"):
                    assert cli[key] == result[key], key
            if name == "noSeen":
                try:
                    client.job_result(first["jobId"], project=str(project), view="logic", attempt=first["attempt"],
                                      page_ref=saved["pageRef"], offset=7, limit=7)
                except rsl.RslError as exc:
                    assert "REFERENCE_MISMATCH" in str(exc.error), exc.error
                    save(work / "foreign-page.json", exc.error)
                else:
                    raise AssertionError("a page from a different submission was accepted")
            failures = [{key: row[key] for key in ("edgeIndex", "requestedGt", "object", "expected", "ideal")}
                        for row in result["checkpoints"] if row["status"] == "mismatch"]
            assert len(failures) == result["mismatch"]
            summary[name] = {key: result[key] for key in
                             ("revision", "designId", "modelId", "match", "mismatch", "metrics", "semanticRevision")}
            summary[name]["differences"] = failures
            summary[name]["last"] = result["checkpoints"][-1]["ideal"]
            save(work / (name + ".json"), result)
            print(name, result["match"], result["mismatch"], failures[:1], flush=True)
    file.write_text(original, encoding="utf-8", newline="\n")
    assert summary["base"]["match"] == summary["newExpectation"]["match"] == 31
    assert summary["noSeen"]["differences"][0] == dict(edgeIndex=2, requestedGt=5600, object="dut.cursor",
                                                       expected=1, ideal=2)
    assert summary["otherImage"]["differences"] == [
        dict(edgeIndex=i, requestedGt=i*2400+800, object="dut.result", expected=2, ideal=28) for i in (7,8)]
    assert summary["base"]["last"] == summary["otherImage"]["last"] == 13
    assert summary["base"]["modelId"] != summary["otherImage"]["modelId"] == summary["newExpectation"]["modelId"]
    assert not list((project / "out").rglob("*.rsbp"))
    physical = invoke(launcher, project, ["compile", "--test", TEST])
    save(work / "physical.json", physical)
    summary["physical"] = {k: physical.get(k) for k in ("status", "cells", "message", "candidateId")}
    save(work / "summary.json", summary)
    print("physical", summary["physical"])


if __name__ == "__main__":
    main()
