"""Check the comparison against current sources or a packaged command-line kit, without Gradle or Minecraft."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

here = Path(__file__).resolve().parent
root = here.parents[3]
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("jdk", type=Path, help="JDK 25 home")
parser.add_argument("--kit", type=Path, help="Use packaged tools/lib jars instead of compiling rsl-core")
parser.add_argument("--gson", type=Path, help="Gson jar for compilation when the Gradle cache is unavailable")
args = parser.parse_args()
lab = root / ".lab/phase1-v12/cal"
lab.mkdir(parents=True, exist_ok=True)
work = Path(tempfile.mkdtemp(prefix="profile-overlap-", dir=lab))
sdk = work / "sdk"
sdk.mkdir()
(work / "variants").mkdir()
for name in ("candidate.rsbp", "scenario.json"):
    shutil.copy2(here / "bank" / name, sdk)
shutil.copy2(here.parents[1] / "calibration/profile/profile.json", sdk)
sources = [here / "CatalogOverlap.java", here / "ScopedUses.java", here.parent / "Variants.java"]
if args.kit:
    lib = args.kit.resolve() / "tools/lib/*"
else:
    cache = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle"))
    jars = cache / "caches/modules-2/files-2.1/com.google.code.gson/gson/2.15.0"
    lib = args.gson.resolve() if args.gson else next(jars.glob("*/gson-2.15.0.jar"))
    sources.extend(sorted((root / "rsl-core/src/main/java").rglob("*.java")))
java = args.jdk.resolve() / "bin"
subprocess.run([java / "javac", "-proc:none", "-encoding", "UTF-8", "-cp", lib, "-d", work, *sources],
               cwd=work, check=True)
run = [java / "java", f"-Djava.io.tmpdir={work}", "-cp", os.pathsep.join(map(str, (work, lib)))]
subprocess.run([*run, "CatalogOverlap", work], cwd=work, stdout=subprocess.DEVNULL, check=True)
subprocess.run([*run, "Variants", sdk / "profile.json", work / "variants"], cwd=work, check=True)
subprocess.run([*run, "ScopedUses", work, root / "evidence"], cwd=work, check=True)
actual = json.loads((work / "results.json").read_text(encoding="utf-8"))
expected = json.loads((here / "results.json").read_text(encoding="utf-8"))
print(work)
different = sorted(k for k in actual.keys() | expected.keys() if actual.get(k) != expected.get(k))
if different:
    raise SystemExit("Changed results: " + ", ".join(different))
print(f"{len(actual)} archived reports matched")
if args.kit:
    for case, profile, code in (("stone-tag", "stone_tag.json", 0), ("both", "variants/both.json", 3)):
        call = subprocess.run([java / "java", "-Dfile.encoding=UTF-8", f"-Djava.io.tmpdir={work}", "-cp", lib,
                               "dev.rsl.tools.Main", "profile-compare", sdk / "candidate.rsbp",
                               "--compiledProfile", sdk / "profile.json", "--spec", sdk / "scenario.json",
                               "--profile", work / profile, "--json"], cwd=work, stdout=subprocess.PIPE)
        if call.returncode != code or json.loads(call.stdout) != expected[case]:
            raise SystemExit(f"Unexpected CLI result {case}, exit {call.returncode}")
        print(f"CLI {case}: exit {call.returncode}, {expected[case]['status']}")
