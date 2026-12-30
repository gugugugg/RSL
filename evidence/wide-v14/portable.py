"""Export real v1.4 runs, unpack and rejudge them with JDK 25, without starting Minecraft.

python -X utf8 evidence/wide-v14/portable.py KIT PROOF_ZIP NEW_WORK
Use --classes DIR to put a local javac build ahead of the kit's libraries.
"""
import argparse
import base64
import gzip
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
from zipfile import ZipFile


def require(ok, detail):
    if not ok:
        raise ValueError(detail)


def load(path):
    with path.open(encoding="utf-8") as stream:
        return json.load(stream)


def save(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def setup(proof, case, project):
    with ZipFile(proof) as z:
        root, = [p.removesuffix("worlds/results.json") for p in z.namelist() if p.endswith("worlds/results.json")]
        job = json.loads(z.read(root + "worlds/results.json"))[case]
        run = "worlds/trials/" + job["runId"] + "/"
        src = f"worlds/{case}/src/"
        for p in z.namelist():
            item = p.removeprefix(root)
            if p.endswith("/"):
                continue
            if item.startswith(run):
                path = project / "original" / Path(item).name
            elif item.startswith(src):
                path = project / "src" / Path(item).name
            elif item in ("logic/rsl.toml", "logic/rsl.lock", "logic/profiles/lab-fabric.json"):
                path = project / item.removeprefix("logic/")
            else:
                continue
            path.parent.mkdir(parents=True, exist_ok=True)
            with z.open(p) as f, path.open("xb") as dest:
                shutil.copyfileobj(f, dest)
    return job


def check(project, job, cli, privacy):
    run = project / "original"
    saved = load(run / "report.json")
    expected = load(run / "observations.json").get("logicTrace")
    require(bool(expected) == job["split"], "unexpected event scope")
    selected = ["--project", project, "--blueprint", run / "candidate.rsbp", "--spec", run / "acceptance.json"]
    package = project / "proof.rsproj"
    packed = cli("pack", package, *selected, "--runs", json.dumps([str(run)]))
    require(packed["runs"] == [job["runId"]], packed)
    dest = project / "restored"
    imported = cli("unpack", package, "--out", dest)
    require(not imported.get("missingAttachments"), imported)
    restored = dest / "out" / "runs" / job["runId"]
    require(load(restored / "observations.json").get("logicTrace") == expected, "observations changed")
    with gzip.open(restored / "history.rsev") as f:
        history = json.load(f)
    require(history["observations"].get("logicTrace") == expected, "embedded history changed")
    require(history["index"] == saved["history"], "history index changed")
    del history
    report = cli("test", "--report", restored / "report.json", status=saved["status"])
    for key in ("runId", "candidateId", "specId", "planId", "status", "checks", "diagnostics", "obligations", "history"):
        require(saved[key] == report[key], f"rejudged {key} changed")
    result = dict(runId=job["runId"], status=report["status"], assertions=report["assertions"],
                  split=job["split"], bytes=package.stat().st_size, rejudged=True)
    if expected:
        inner = expected["internal"]
        wire = base64.b64decode(inner["payload"], validate=True)
        with gzip.GzipFile(fileobj=io.BytesIO(wire)) as events:
            count = sum(1 for _ in events)
        require(count == inner["count"] == saved["history"]["internalEvents"], "internal count")
        result.update(internalEvents=count, compressedBytes=len(wire), identicalTraceCopies=True)
    if expected and privacy:
        # Only mutate a separate attachment copy. The original report and its replay stay untouched.
        scratch = project / "private"
        scratch.mkdir()
        shutil.copyfile(run / "report.json", scratch / "report.json")
        item = scratch / "observations.json"
        original = load(run / "observations.json")
        trace = original["logicTrace"]
        marker = "portable-private-example"
        trace["internal"]["token"] = marker
        trace["storage"][0]["source"]["file"] = "C:\\Users\\" + marker + "\\test.rsl"
        trace["storage"][0]["source"]["projectRoot"] = marker
        trace["storage"][0]["world"]["other"] = marker
        save(item, original)
        clean = scratch / "clean.rsproj"
        cli("pack", clean, *selected, "--extras", json.dumps([str(item)]))
        with ZipFile(clean) as zipfile:
            content = zipfile.read("out/runs/" + job["runId"] + "/observations.json")
        require(marker.encode() not in content, "private value leaked")
        require(json.loads(content)["logicTrace"]["internal"] == inner, "sanitizing changed the event stream")
        bad = scratch / "unsafe.rsproj"
        with gzip.GzipFile(fileobj=io.BytesIO(wire)) as events:
            row = json.loads(events.readline())
        row["accessToken"] = marker
        trace["internal"]["payload"] = base64.b64encode(gzip.compress((json.dumps(row) + "\n").encode())).decode()
        trace["internal"]["count"] = 1
        save(item, original)
        error = cli("pack", bad, *selected, "--extras", json.dumps([str(item)]), status="ERROR")
        require("INVALID_LOGIC_TRACE" in str(error) and not bad.exists(), error)
        result.update(privateFieldsRemoved=True, unsafePayloadRejected=True)
    return result


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("kit", type=Path)
    ap.add_argument("proof", type=Path)
    ap.add_argument("work", type=Path)
    ap.add_argument("--classes", type=Path)
    ap.add_argument("--case", nargs="+", default=["slotFixed", "edgeFull"])
    args = ap.parse_args()
    kit, work = args.kit.resolve(), args.work.resolve()
    work.mkdir(parents=True)
    env = dict(os.environ, RSL_HOME=str(kit), RSL_LIBRARY=str(kit / "library"), RSL_JOBS=str(work / "jobs"),
               RSL_STATE_HOME=str(work / "state"), TEMP=str(work), TMP=str(work))
    home = Path(env.get("JAVA_HOME", ""))
    java = home / "bin" / ("java.exe" if os.name == "nt" else "java")
    cp = [str(kit / "tools/lib/*")]
    if args.classes:
        cp.insert(0, str(args.classes.resolve()))

    def cli(*command, status=None):
        cmd = [java if java.is_file() else "java", "-XX:ActiveProcessorCount=2", "-Dfile.encoding=UTF-8",
               "-cp", os.pathsep.join(cp), "dev.rsl.tools.Main", *command, "--json"]
        proc = subprocess.run(cmd, cwd=work, env=env, stdout=subprocess.PIPE)
        data = json.loads(proc.stdout)
        require(data.get("status") == status if status else proc.returncode == 0, data)
        return data

    results = {}
    for name in args.case:
        project = work / name
        job = setup(args.proof, name, project)
        results[name] = check(project, job, cli, not any(v["split"] for v in results.values()))
        print(name, results[name], flush=True)
        save(work / "results.json", results)


if __name__ == "__main__":
    main()
