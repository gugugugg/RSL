"""Build in isolation, compile both sides of the review set, and evaluate the generated scenarios."""
import concurrent.futures
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

here = Path(__file__).resolve().parent
root = here.parents[2]
os.chdir(root)
bin_dir = Path(sys.argv[1]) / "bin"
work = root / ".lab/phase1-v12/frozenvalues"
work.mkdir(parents=True, exist_ok=True)
profile = here.parent / "calibration/profile/profile.json"
example = root / "dist/RSL-0.1.0"
libraries = example / "tools/lib"
deps = [next(libraries.glob(name + "-*.jar")) for name in ("gson", "error_prone_annotations")]
inputs = json.loads((here / "inputs.json").read_text(encoding="utf-8"))


def replay(temp):
    classes = temp / "classes"
    classes.mkdir()
    cp = os.pathsep.join(map(str, (classes, *deps)))
    sources = [p for module in ("core", "compiler", "sim", "tools")
               for p in sorted(Path(f"rsl-{module}/src/main/java").rglob("*.java"))]
    sources.extend(sorted(here.glob("*.java")))
    sources.append(here.parent / "numbers/GenerationCases.java")
    args = temp / "sources.txt"
    args.write_text("".join(f'"{path.as_posix()}"\n' for path in sources), encoding="utf-8")
    subprocess.run([bin_dir / "javac", "-J-Dfile.encoding=UTF-8", "--release", "25", "-proc:none",
                    "-encoding", "UTF-8", "-d", classes, "-cp", cp, "@" + str(args)], check=True)
    java = [bin_dir / "java", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8",
            "-Dstderr.encoding=UTF-8", "-cp", cp]

    def run(name, *params):
        destination = work / f"{name}.txt"
        with destination.open("wb") as log:
            subprocess.run([*java, name, *params], stdout=log, check=True)
        return destination.read_text(encoding="utf-8").splitlines()

    probes = run("ProbeFx")
    if len(probes) != 33 or not all(row.endswith(" -> true") for row in probes):
        raise AssertionError("ProbeFx result mismatch")
    print("ProbeFx", len(probes), flush=True)
    extended = run("DeepValues", example / "examples/twin/profiles/lab-fabric.json")
    print("DeepValues", extended[-1], flush=True)

    def compile_case(job):
        case, kind = job
        project = temp / kind / case
        (project / "src").mkdir(parents=True)
        (project / "profiles").mkdir()
        for name in ("rsl.lock", "rsl.toml"):
            shutil.copyfile(here / name, project / name)
        os.link(profile, project / "profiles/lab-fabric.json")
        declarations = inputs["declarations"].get(case, inputs["declarations"]["common"])
        source = inputs[kind].replace("@defs@", declarations).replace("@expr@", inputs["cases"][case])
        (project / "src/rack.rsl").write_text(source, encoding="utf-8")
        command = [*java, "dev.rsl.tools.Main", "compile", "--json", "--project", project, "--out", project / "built"]
        if kind == "trial":
            command.extend(["--test", "Arrival"])
        result = subprocess.run(command, env=dict(os.environ, RSL_LIBRARY=str(root / "library"), RSL_HOME=str(root)),
                                cwd=project, stdout=subprocess.PIPE)
        report = json.loads(result.stdout)
        if result.returncode != 0 or report.get("status") != "STATIC_OK":
            raise AssertionError((case, kind, report))
        if kind == "generation":
            physical = json.loads((project / "built/ir/physical.json").read_text(encoding="utf-8"))
            cells = physical["cells"]
            if len(cells) != 1 or cells[0]["block"] != "minecraft:stone" or cells[0]["pos"] != dict(x=1, y=0, z=0):
                raise AssertionError((case, cells))
            return case, cells[0]

    jobs = [(label, kind) for label in inputs["cases"] for kind in ("generation", "trial")]
    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
        built = dict(item for item in pool.map(compile_case, jobs) if item is not None)
    results = dict(row.split(" => ", 1) for row in run("ReviewValues", temp / "trial"))
    if built.keys() != results.keys() or not all(value == "true" for value in results.values()):
        raise AssertionError(results)
    summary = ["case\tblock\tx\ty\tz\tfrozen"]
    for case, cell in built.items():
        pos = cell["pos"]
        summary.append(f"{case}\t{cell['block']}\t{pos['x']}\t{pos['y']}\t{pos['z']}\t{results[case]}")
    (work / "paired.tsv").write_text("\n".join(summary) + "\n", encoding="utf-8")
    print("CLI generation and frozen trial", len(results), flush=True)
    print(work)


with tempfile.TemporaryDirectory(dir=work, prefix="replay-") as directory:
    replay(Path(directory))
