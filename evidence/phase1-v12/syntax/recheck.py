"""Replay R102 from source, keeping all generated files under .lab."""
import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
from zipfile import ZipFile

here = Path(__file__).resolve().parent
root = here.parents[2]
parser = argparse.ArgumentParser()
parser.add_argument("--jdk", type=Path, required=True, help="JDK 25 root")
parser.add_argument("--classpath", help="Optional existing compiler build including dependencies")
args = parser.parse_args()
jdk = args.jdk.resolve() / "bin"
scratch = root / ".lab/phase1-v12/syntax"
scratch.mkdir(parents=True, exist_ok=True)
out = Path(tempfile.mkdtemp(prefix="replay-", dir=scratch))
classes = out / "classes"
classes.mkdir()
print(out, flush=True)

dist = root / "dist/RSL-0.1.0"
cases = out / "cases"
with ZipFile(root / "evidence/gap-v12/复核材料.zip") as archive:
    for path in archive.namelist():
        if re.fullmatch(r"cases/[\w-]+/(?:src/[\w-]+\.rsl|rsl\.(?:lock|toml))", path):
            archive.extract(path, out)
for case in ("rank", "bracket", "newrows", "together", "impl", "policy", "map"):
    profiles = cases / case / "profiles"
    profiles.mkdir()
    shutil.copyfile(here.parent / "calibration/profile/profile.json", profiles / "lab-fabric.json")

files = sorted(here.glob("*.java"))
cp = args.classpath
if not cp:
    lib = dist / "tools/lib"
    cp = os.pathsep.join(str(next(lib.glob(name + "-*.jar"))) for name in ("gson", "error_prone_annotations"))
    for module in ("core", "compiler"):
        files += sorted((root / f"rsl-{module}/src/main/java").rglob("*.java"))
sources = out / "sources.txt"
sources.write_text("".join(f'"{p.as_posix()}"\n' for p in files), encoding="utf-8")
subprocess.run([jdk / "javac", "-J-Dfile.encoding=UTF-8", "--release", "25", "-encoding", "UTF-8",
                "-proc:none", "-cp", cp, "-d", classes, "@" + str(sources)], cwd=root, check=True)
print(f"javac {len(files)} files", flush=True)
run = subprocess.run([jdk / "java", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8",
                      "-Drsl.library=" + str(root / "library"), "-cp", str(classes) + os.pathsep + cp,
                      "Replay", cases], cwd=root, stdout=subprocess.PIPE)
result = out / "results.txt"
result.write_bytes(run.stdout)
print(run.stdout.decode("utf-8").replace("\r\n", "\n"), end="")
run.check_returncode()
old = here / "results.txt"
if old.exists():
    before = old.read_text(encoding="utf-8").splitlines()
    after = result.read_text(encoding="utf-8").splitlines()
    print("Output unchanged" if before == after else f"Output changed, compare {result}")
