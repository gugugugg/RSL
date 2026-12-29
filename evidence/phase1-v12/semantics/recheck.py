"""Run the semantic checks and real entry-point compilations in a clean JDK 25 output directory."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile

here = Path(__file__).resolve().parent
project = here.parents[2]
os.chdir(project)
bin_dir = Path(sys.argv[1]) / "bin"
dist = project / "dist/RSL-0.1.0"
profile = dist / "examples/twin/profiles/lab-fabric.json"
deps = [next((dist / "tools/lib").glob(f"{name}-*.jar")) for name in ("gson", "error_prone_annotations")]
sources = [src for module in ("core", "compiler")
           for src in sorted(Path(f"rsl-{module}/src/main/java").rglob("*.java"))]
sources.append(here / "Verify.java")
work = project / ".lab/phase1-v12/semantics"
work.mkdir(parents=True, exist_ok=True)
with tempfile.TemporaryDirectory(dir=work, prefix="verify-") as output:
    args = Path(output) / "sources.txt"
    args.write_text("".join(f'"{path.as_posix()}"\n' for path in sources), encoding="utf-8")
    cp = os.pathsep.join(map(str, [output, *deps]))
    subprocess.run([bin_dir / "javac", "-J-Dfile.encoding=UTF-8", "--release", "25",
                    "-encoding", "UTF-8", "-proc:none", "-d", output, "-cp", cp, "@" + str(args)], check=True)
    result = work / "recheck.txt"
    with result.open("wb") as log:
        subprocess.run([bin_dir / "java", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8",
                        "-Dstderr.encoding=UTF-8", "-Drsl.library=" + str(project / "library"),
                        "-cp", cp, "dev.rsl.compiler.Verify",
                        profile, here / "inputs.txt"], stdout=log, check=True)
    print(result.read_text(encoding="utf-8").splitlines()[-1], flush=True)
