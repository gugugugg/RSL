"""Recompile the four Java modules in isolation and replay the archived G10 inputs."""
from pathlib import Path
from zipfile import ZipFile
import json
import os
import shutil
import subprocess
import sys
import tempfile


here = Path(__file__).resolve().parent
root = here.parents[2]
os.chdir(root)
jdk = Path(sys.argv[1]) / "bin"
dist = root / "dist/RSL-0.1.0"
libraries = dist / "tools/lib"
profile = dist / "examples/twin/profiles/lab-fabric.json"
work = root / ".lab/phase1-v12/numbers"
work.mkdir(parents=True, exist_ok=True)
out = Path(tempfile.mkdtemp(prefix="recheck-", dir=work))
classes = out / "classes"
classes.mkdir()
print(out, flush=True)

deps = [next(libraries.glob(name + "-*.jar")) for name in ("gson", "error_prone_annotations")]
java_files = [source for module in ("core", "compiler", "sim", "tools")
              for source in sorted(Path(f"rsl-{module}/src/main/java").rglob("*.java"))]
java_files += sorted(here.glob("*.java"))
sources = out / "sources.txt"
sources.write_text("".join(f'"{path.as_posix()}"\n' for path in java_files), encoding="utf-8")
classpath = os.pathsep.join(map(str, [classes, *deps]))
subprocess.run([jdk / "javac", "-J-Dfile.encoding=UTF-8", "--release", "25", "-proc:none",
                "-encoding", "UTF-8", "-d", classes, "-cp", classpath, "@" + str(sources)], check=True)
java = [jdk / "java", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8",
        f"-Drsl.library={root / 'library'}", "-cp", classpath]


def run_cases(name, *args):
    path = out / (name + ".txt")
    with path.open("wb") as log:
        subprocess.run([*java, name, *args], stdout=log, check=True)
    print(name, path.read_text(encoding="utf-8").splitlines()[-1], flush=True)


run_cases("NumericCases")
reports = {}
candidates = []
with ZipFile("evidence/gap-v12/复核材料.zip") as archive:
    for case in ("int8", "widen", "widenBoth"):
        project = out / case
        for item in ("src/rack.rsl", "rsl.toml", "rsl.lock"):
            target = project / item
            target.parent.mkdir(exist_ok=True, parents=True)
            target.write_bytes(archive.read(f"cases/{case}/{item}"))
        (project / "profiles").mkdir()
        shutil.copyfile(profile, project / "profiles/lab-fabric.json")
        cmd = [*java, "dev.rsl.tools.Main", "compile", "--project", project, "--json"]
        result = subprocess.run(cmd, stdout=subprocess.PIPE)
        (project / "cli.json").write_bytes(result.stdout)
        response = json.loads(result.stdout)
        if case == "int8":
            source = response.get("diagnostics", [{}])[0].get("source", {})
            if (result.returncode != 2 or response.get("status") != "ERROR" or
                    (source.get("file"), source.get("line"), source.get("column")) != ("src/rack.rsl", 3, 35) or
                    "200 outside Int8" not in response["diagnostics"][0]["message"]):
                raise AssertionError(response)
        else:
            if (result.returncode != 0 or response.get("status") != "STATIC_OK" or
                    response["counts"] != {"minecraft:glass": 1}):
                raise AssertionError(response)
            candidate = Path(response["blueprint"])
            candidates.append(candidate)
            response["blueprint"] = candidate.relative_to(out).as_posix()
        reports[case] = {"exit": result.returncode, "response": response}
        print(case, response["status"])
(out / "G10.json").write_text(json.dumps(reports, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
run_cases("GenerationCases", profile, *candidates)
run_cases("StaticCases", profile, root / "evidence/phase1-v12/calibration/profile/profile.json")

# Each compiler invocation allocates fresh candidate IDs. Compare occurrences consistently
# between the CLI record and the decoded blueprint, keeping the original files intact.
archive = json.loads((here / "G10.json").read_text(encoding="utf-8"))
for name in ("NumericCases.txt", "GenerationCases.txt", "StaticCases.txt", "G10.json"):
    saved = (here / name).read_text(encoding="utf-8")
    current = (out / name).read_text(encoding="utf-8")
    for case in ("widen", "widenBoth"):
        current = current.replace(reports[case]["response"]["candidateId"], archive[case]["response"]["candidateId"])
    same = json.loads(current) == json.loads(saved) if name.endswith(".json") else current == saved
    print(name, "matches archive" if same else "differs from archive", flush=True)
