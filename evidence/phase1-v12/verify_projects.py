"""Rebuild the release's projects and optionally exercise every included testbench on its own server."""
import argparse
import json
import os
from pathlib import Path
import subprocess

def save(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

def read(path):
    return json.loads(Path(path).read_text("utf-8-sig"))

def invoke(kit, project, folder, label, *args):
    argv = [str(item) for item in args] + ["--json"]
    result = subprocess.run([str(kit / "rsl.bat"), *argv], cwd=project, capture_output=True,
                            env=dict(os.environ, RSL_LIBRARY=str(kit / "library")))
    answer = json.loads(result.stdout.decode("utf-8-sig"))
    save(folder / (label + ".json"), dict(args=argv, exit=result.returncode, response=answer))
    if result.stderr:
        (folder / (label + ".log")).write_bytes(result.stderr)
    return answer

def run(kit, project, folder, name, candidate, *select):
    item = invoke(kit, project, folder, name, "test", "--blueprint", candidate["blueprint"],
                  "--results", folder / "runs", "--offline", *select)
    print(project.name, name, item.get("status"), item.get("runId", ""), str(item.get("message", ""))[:180],
          flush=True)
    return item

def arguments():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("kit", type=Path)
    parser.add_argument("out", type=Path)
    parser.add_argument("--native", action="store_true", help="Run the installed offline GameTest engine")
    args = parser.parse_args()
    kit, out = args.kit.resolve(), args.out.resolve()
    out.mkdir(exist_ok=False, parents=True)
    return kit, out, args.native

def projects():
    kit, out, native = arguments()
    for manifest in sorted((kit / "examples").glob("*/rsl.toml")):
        project = manifest.parent
        base = out / project.name
        info = invoke(kit, project, base, "check", "check")
        print(project.name, "check", info.get("status"), info.get("cells"), flush=True)
        for qualified in info.get("tests", []):
            case = qualified.rsplit(".", 1)[-1]
            folder = base / case
            candidate = invoke(kit, project, folder, "compile",
                               "compile", "--test", qualified, "--out", folder / "built")
            if "blueprint" in candidate and native:
                run(kit, project, folder, "sim", candidate)
            else:
                print(project.name, case, candidate.get("status"), candidate.get("message", ""), flush=True)

if __name__ == "__main__":
    projects()

