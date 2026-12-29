"""Recompile the current sources and compare public compiler observations with this archive."""
from collections import Counter
from pathlib import Path
import json
import os
import subprocess
import sys
import tempfile
import zipfile

here = Path(__file__).resolve().parent
root = here.parents[2]
jdk = Path(sys.argv[1]).resolve() / "bin"
profile = Path(sys.argv[2]).resolve() if len(sys.argv)>2 else here.parent / "calibration/profile/profile.json"
work = root / ".lab/phase1-v12/instances"
work.mkdir(parents=True, exist_ok=True)
out = Path(tempfile.mkdtemp(prefix="replay-", dir=work))
classes = out / "classes"
classes.mkdir()
with zipfile.ZipFile(root / "evidence/gap-v12/复核材料.zip") as archive:
    for name in "uniform newrows dup unbound private exposed pair policy impl used map skip holder limit slack head".split():
        (out / (name+".rsl")).write_bytes(archive.read("cases/"+name+"/src/rack.rsl"))

lib = root / "dist/RSL-0.1.0/tools/lib"
jars = [next(lib.glob(n+"-*.jar")) for n in ("gson","error_prone_annotations")]
cp = os.pathsep.join(map(str,[classes,*jars]))
files = [p for m in ("core","compiler") for p in sorted((root/f"rsl-{m}/src/main/java").rglob("*.java"))]
sources = out / "sources.txt"
sources.write_text("".join(f'"{p.as_posix()}"\n' for p in [*files, here/"Replay.java"]),encoding="utf-8")
print(out,len(files),"source files + Replay.java",flush=True)
subprocess.run([jdk/"javac","-J-Dfile.encoding=UTF-8","-encoding","UTF-8","--release","25","-proc:none",
                "-classpath",cp,"-d",classes,"@"+str(sources)],cwd=root,check=True)
subprocess.run([jdk/"java","-Dfile.encoding=UTF-8","-cp",cp,"Replay",here,out,profile],cwd=root,check=True)

def rows(directory,name):
    return dict(line.split("\t",1) for line in (directory/name).read_text(encoding="utf-8").splitlines())

def selected(directory,name):
    return json.loads((directory/name).read_text(encoding="utf-8"))

for name in ("results.tsv","review.tsv"):
    print(name,Counter(row.split("\t",1)[0] for row in rows(out,name).values()))
for name,read in [("results.tsv",rows),("selection.json",selected),("review.tsv",rows),("review.json",selected)]:
    if (here/name).exists():
        old,new = read(here,name),read(out,name)
        changes = sorted(key for key in old.keys()|new.keys() if old.get(key)!=new.get(key))
        print(name,"changed "+str(changes) if changes else "unchanged")

