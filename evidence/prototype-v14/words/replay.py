"""Run the word-table examples with the installed RSL command and an isolated project copy."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

here = Path(__file__).resolve().parent
repo = here.parents[2] if (here.parents[2] / "gradlew.bat").exists() else here.parent
parser = argparse.ArgumentParser()
parser.add_argument("--rsl", type=Path, default=repo / "rsl.bat")
args = parser.parse_args()
source = (here / "src/Tables.rsl").read_text("utf-8")
results = {}


def preview(test, text):
    (project / "src/Tables.rsl").write_text(text, encoding="utf-8")
    command = [str(args.rsl.resolve()), "logic-preview", "bench.words." + test, "--project", str(project), "--json"]
    run = subprocess.run(command, cwd=repo, env=env, stdout=subprocess.PIPE, check=False)
    return json.loads(run.stdout)


work = repo / ".lab/proto-v14/words"
work.mkdir(parents=True, exist_ok=True)
with tempfile.TemporaryDirectory(dir=work) as temp:
    project = Path(temp) / "words"
    env = dict(os.environ, RSL_STATE_HOME=temp, RSL_JOBS=str(Path(temp) / "jobs"))
    (project / "src").mkdir(parents=True)
    (project / "profiles").mkdir()
    for filename in ["rsl.toml", "rsl.lock"]:
        shutil.copyfile(here / filename, project / filename)
    profile = "profiles/lab-fabric.json"
    shutil.copyfile(here.parent / "logic" / profile, project / profile)

    for test, checks, edges in [("ReadTable", 6, 0), ("FiveRows", 4, 0), ("Capture", 12, 6), ("Narrow", 4, 2)]:
        data = preview(test, source)
        if (data.get("kind") != "logic" or data.get("match") != checks or len(data["edges"]) != edges
                or data["mismatch"] or data["unresolved"] or data["unreached"] or data["metrics"]["nativeTrials"]):
            raise RuntimeError(test, data)
        outputs = {}
        for item in data["checkpoints"]:
            outputs.setdefault(item["object"], []).append(item["ideal"])
        results[test] = {"match": data["match"], "edges": len(data["edges"]), "outputs": outputs,
                         "nativeTrials": data["metrics"]["nativeTrials"]}

    for label, before, after, expected in [
        ("double", "rows[k] = reset", "rows[0] = reset", "MULTI_DRIVER"),
        ("dynamic", "rows[k] = reset", "rows[addr] = reset", "PHASE"),
        ("subword", "rows[k] = reset", "rows[k][0] = reset", "REGISTER_WORD"),
        ("wide", "3> = [7, 11, 13]", "3> = [7, 16, 13]", "WORD_INIT"),
        ("fallback", "rows, addr, 6", "rows, addr, Bits<3>(6)", "LOGIC_WIDTH"),
        ("discarded", "q = readWord(rows, addr, 6)",
         "q = true ? readWord(rows, addr, 6) : readWord(rows, addr, Bits<3>(6))", "LOGIC_WIDTH"),
        ("bounds", "last = rows[2]", "last = rows[3]", "LOGIC_INDEX"),
    ]:
        if source.count(before) != 1:
            raise ValueError(label, before)
        data = preview("Capture", source.replace(before, after))
        if data.get("status") != "ERROR" or data.get("code") != expected:
            raise RuntimeError(label, data)
        location = data["diagnostics"][0]["source"]
        results[label] = {"code": data["code"], "line": location["line"], "column": location["column"],
                          "message": data["message"]}

print(json.dumps(results, indent=2, ensure_ascii=False))
