"""Prepare isolated E2 work from an unpacked kit and two previously frozen public specifications."""
import argparse
import json
from pathlib import Path
import shutil

p = argparse.ArgumentParser()
p.add_argument("kit", type=Path)
p.add_argument("dest", type=Path)
p.add_argument("--cpu", type=Path, required=True)
p.add_argument("--meter", type=Path, required=True)
p.add_argument("--iron", type=Path, default=Path(__file__).resolve().parents[3] / "六台机器/U2-超高速刷铁机")
args = p.parse_args()
out = args.dest.resolve()
kit = args.kit.resolve()
out.mkdir(parents=True, exist_ok=False)
tools = out / "kit"
shutil.copytree(kit, tools, ignore=shutil.ignore_patterns(".rsl", "out", "r16", "__pycache__"))
shutil.copytree(kit / "examples/r16", tools / "examples/r16", ignore=shutil.ignore_patterns(".rsl", "out", "__pycache__"))
requests = {}
for key, file, source, old, replacement in (
        ("processor", args.cpu, "R16.rsl", "(op == 26) & request & !seen & !busy", "(op == 26) & request & !busy"),
        ("yard", args.meter, "Meter.rsl", "(commit ? total : last)", "(commit ? total : amount)")):
    b = json.loads(file.read_bytes())
    parent = Path(b["blueprint"]).parents[3]
    project = tools / "examples/r16" if key == "processor" else out / key
    if key != "processor":
        shutil.copytree(parent, project, ignore=shutil.ignore_patterns(".rsl", "out", "__pycache__"))
    path = project / "src" / source
    raw = path.read_bytes()
    if raw.count(old.encode()) != 1:
        raise ValueError(path)
    path.write_bytes(raw.replace(old.encode(), replacement.encode()))
    specs = Path(".rsl/acceptance/specs")
    (project / specs).mkdir(parents=True)
    shutil.copy2(parent / specs / (b["specId"] + ".json"), project / specs)
    requests[key] = {"project": project.relative_to(out).as_posix(), "specId": b["specId"]}
iron = out / "iron"
iron.mkdir()
for part in ("src", "profiles"):
    shutil.copytree(args.iron / part, iron / part)
for name in ("rsl.lock", "rsl.toml"):
    shutil.copy2(args.iron / name, iron / name)
requests["array"] = {"project": "iron"}
(out / "tasks.json").write_text(json.dumps(requests, indent=2) + "\n", encoding="utf8")
print(out)
