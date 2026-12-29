"""Build the compiler in an isolated directory and replay the archived source inputs."""
from pathlib import Path
import os
import subprocess
import sys
import tempfile

here = Path(__file__).resolve().parent
root = here.parents[2]
jdk = Path(sys.argv[1]) / "bin"
work = root / ".lab/phase1-v12/eval"
work.mkdir(parents=True, exist_ok=True)
out = Path(tempfile.mkdtemp(prefix="replay-", dir=work))
classes = out / "classes"
classes.mkdir()
libraries = root / "dist/RSL-0.1.0/tools/lib"
jars = [next(libraries.glob(n + "-*.jar")) for n in ("gson", "error_prone_annotations")]
classpath = os.pathsep.join(map(str, [classes, *jars]))
files = [p for module in ("core", "compiler")
         for p in sorted((root / f"rsl-{module}/src/main/java").rglob("*.java"))]
files.append(here / "Replay.java")
sources = out / "sources.txt"
sources.write_text("".join(f'"{p.as_posix()}"\n' for p in files), encoding="utf-8")
print(out, flush=True)
subprocess.run([jdk / "javac", "-J-Dfile.encoding=UTF-8", "--release", "25", "-proc:none",
                "-encoding", "UTF-8", "-d", classes, "-cp", classpath, "@" + str(sources)],
               cwd=root, check=True)
subprocess.run([jdk / "java", "-Dfile.encoding=UTF-8", "-cp", classpath, "dev.rsl.compiler.Replay",
                here, out], cwd=root, check=True)
for name in ("results.tsv", "bindings.txt", "boundaries.txt"):
    archived = here / name
    if archived.is_file():
        old = archived.read_text(encoding="utf-8").splitlines()
        new = (out / name).read_text(encoding="utf-8").splitlines()
        changed = [i for i, (a, b) in enumerate(zip(old, new), 1) if a != b]
        changed.extend(range(min(len(old), len(new)) + 1, max(len(old), len(new)) + 1))
        print(name, f"changed lines {changed}" if changed else "unchanged")
