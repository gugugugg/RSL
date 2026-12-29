"""Replay the first-stage project, package and lock checks through the offline CLI."""
import argparse
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[3]
REVISION = "rsl-1.0-draft.2"
parser = argparse.ArgumentParser()
parser.add_argument("--jdk", type=Path, help="JDK 25 home; otherwise use java and javac from PATH")
parser.add_argument("--classpath", help="Use an existing RSL CLI build instead of compiling the source tree")
args = parser.parse_args()
lab = ROOT / ".lab/phase1-v12/packages"
lab.mkdir(parents=True, exist_ok=True)
work = Path(tempfile.mkdtemp(dir=lab, prefix="replay-"))
library = ROOT / "library"
print(work, flush=True)
java = args.jdk / "bin/java" if args.jdk else "java"
if not args.classpath:
    javac = args.jdk / "bin/javac" if args.jdk else "javac"
    classes = work / "classes"
    classes.mkdir()
    jars = ROOT / "dist/RSL-0.1.0/tools/lib"
    deps = [next(jars.glob(name + "-*.jar")) for name in ("gson", "error_prone_annotations")]
    files = [file for module in ("core", "compiler", "sim", "tools")
             for file in sorted((ROOT / f"rsl-{module}/src/main/java").rglob("*.java"))]
    sources = work / "sources.txt"
    sources.write_text("".join(f'"{file.as_posix()}"\n' for file in files), encoding="utf-8")
    args.classpath = os.pathsep.join(map(str, [classes, *deps]))
    subprocess.run([javac, "-J-Dfile.encoding=UTF-8", "--release", "25", "-proc:none",
                    "-encoding", "UTF-8", "-d", classes, "-cp", args.classpath, "@" + str(sources)], check=True)
    print("Compiled", len(files), "Java files", flush=True)


def write(path, text):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8", newline="\n")


def run(label, *command, reject=None):
    process = subprocess.run(
        [java, "-Dfile.encoding=UTF-8", "-Drsl.library=" + str(library), "-cp", args.classpath,
         "dev.rsl.tools.Main", *map(str, command), "--json"], cwd=ROOT, capture_output=True)
    (work / (label + ".json")).write_bytes(process.stdout)
    if process.stderr:
        (work / (label + ".stderr")).write_bytes(process.stderr)
    result = json.loads(process.stdout)
    if reject is None:
        assert process.returncode == 0, (label, result)
    else:
        assert process.returncode != 0 and result["status"] == "ERROR", (label, result)
        assert all(key in str(result) for key in reject), (label, result)
    print(label, result.get("status", "OK"), flush=True)
    return result


def project(root, dependencies):
    write(root / "rsl.toml", '[project]\nname = "mylab"\nentry = "app.Main"\nlanguage = "1.0"\n'
          '[target]\nloader = "fabric"\nprofile = "target.json"\n[dependencies]\n' + dependencies)
    shutil.copyfile(ROOT / "examples/twin/profiles/lab-fabric.json", root / "target.json")


def package(root, name, version, text, dependencies="", loader="fabric"):
    folder = root / "lib" / name / version
    write(folder / "rsl.toml", f'[package]\nname = "{name}"\nversion = "{version}"\n'
          f'[target]\nloader = "{loader}"\n[dependencies]\n' + dependencies)
    write(folder / "src/part.rsl", text)
    return folder


def compile_project(label, root, *options, reject=None):
    return run(label, "compile", "--project", root, "--out", work / "build" / label, *options, reject=reject)


entries = work / "entries"
project(entries, '"rsl/std" = "0.1.0"\n')
entry_manifest = entries / "rsl.toml"
entry_text = entry_manifest.read_text("utf-8")
entry_source = entries / "src/local.rsl"
entry_code = "module app\nmachine Main { self[0,0,0] = mc.stone }\n"
write(entry_source, entry_code)
official = "std.timing.Lane"
run("entry-lock", "api", "lock_update", "--project", entries)
base = run("entry-inspect", "inspect", "--project", entries)
assert not any(item.endswith("/timing.rsl") for item in base["sources"])
via_arg = run("entry-explicit", "api", "design_compile", "--entry", official, "--project", entries,
              "--out", work / "build/entry-explicit")
checked = run("entry-check", "check", "--entry", official, "--project", entries)
assert checked["revision"] == via_arg["revision"] == base["revision"]
write(entry_manifest, entry_text.replace("app.Main", official))
via_manifest = compile_project("entry-manifest", entries)
assert via_manifest["revision"] == via_arg["revision"]
write(entry_manifest, entry_text)
write(entry_source, entry_code.replace("module app\n", "module app\nimport std.timing\n"))
via_import = compile_project("entry-import", entries, official)
assert via_import["revision"] != via_arg["revision"]
for chosen in [via_arg, checked, via_manifest, via_import]:
    assert chosen["entry"] == official and chosen["designId"] == via_arg["designId"]
    assert chosen["cells"] == 8
write(entry_source, "module app\nmachine Main { place timing.Lane() as path at (0,0,0) }\n")
run("entry-not-import", "check", "--entry", official, "--project", entries, reject=["UNKNOWN_OR_PRIVATE", "timing"])
write(entry_source, entry_code)
ordered = compile_project("entry-transitive", entries, "std.sorting.SlimeSorter")
assert ordered["entry"] == "std.sorting.SlimeSorter" and ordered["cells"] > 0

test_root = work / "explicit-test"
project(test_root, '"rsl/std" = { version = "probe", source = "project" }\n')
write(test_root / "src/local.rsl", entry_code)
fixture = package(test_root, "rsl/std", "probe", """module std.checks
import std.parts
environment Lab {
    world = empty(mc.overworld)
    chunks = loaded
    mount = Pos(0,80,0)
}
pub testbench Probe for parts.Target() in Lab() {
    timeline {
        wait 1gt
        expect true
    }
}
testbench Private for parts.Target() in Lab() {
    timeline {
        wait 1gt
        expect true
    }
}
""")
write(fixture / "src/parts.rsl", "module std.parts\npub machine Target { self[0,0,0] = mc.glass }\n")
run("test-lock", "api", "lock_update", "--project", test_root)
selected_test = compile_project("test-explicit", test_root, "--test", "std.checks.Probe")
assert selected_test["entry"] == "std.parts.Target" and selected_test["counts"] == {"minecraft:glass": 1}
checked_test = run("test-check", "check", "--test", "std.checks.Probe", "--project", test_root)
assert checked_test["entry"] == selected_test["entry"] and checked_test["designId"] == selected_test["designId"]
compile_project("test-private", test_root, "--test", "std.checks.Private", reject=["PRIVATE_ENTRY", "Private"])
test_build = work / "build/test-explicit"
frozen = compile_project("test-frozen", test_root, "--spec", test_build / "scenario.json")
assert all(frozen[k] == selected_test[k] for k in ("entry", "designId", "specId", "revision"))
packed = run("test-export", "pack", work / "fixture.rsproj", "--project", test_root,
             "--blueprint", test_build / "candidate.rsbp", "--spec", test_build / "scenario.json")
assert packed["entry"] == selected_test["entry"] and packed["currentSemantics"]

scope = work / "scope"
project(scope, '''one = { package = "alice/paint", version = "1" }
same = { package = "alice/paint", version = "1" }
two = { package = "alice/paint", version = "2" }
ext = { package = "bob/paint", version = "1" }
"rsl/std" = "0.1.0"
''')
body = '''module gates.parts
import std.math as number
type Width = Int[1..]
pub fn rows(items: Width, columns: Width) -> Int { return number.ceilDiv(items, columns) }
pub enum Color { Red, Blue }
pub fn offset(c: Color) -> Int { return c == Color.Blue ? 1 : 2 }
pub record Paint { n: Width }
pub fn thickness(p: Paint) -> Int { return p.n }
structure Layer { self[0,0,0] = mc.MATERIAL }
pub structure Unit { place Layer() as layer at (0,0,0) }
'''
for publisher, version, material in [("alice", "1", "stone"), ("alice", "2", "glass"), ("bob", "1", "dirt")]:
    package(scope, publisher + "/paint", version, body.replace("MATERIAL", material), '"rsl/std" = "0.1.0"\n')
imports = '''module app
import one.gates.parts
import same.gates.parts as again
import two.gates.parts as next
import ext.gates.parts as remote
'''
main = scope / "src/main.rsl"
peer = scope / "src/peer.rsl"
write(main, imports + '''machine Main {
    place parts.Unit() as first at (0,0,0)
    place next.Unit() as second at (1,0,0)
    place remote.Unit() as third at (2,0,0)
    self[row(),0,0] = mc.iron_block
    self[parts.offset(again.Color.Blue),1,0] = mc.stone
    self[parts.thickness(again.Paint(2)),1,0] = mc.stone
}
''')
write(peer, "module app\nimport one.gates.parts as local\nfn row() -> Int { return local.rows(5,2) }\n")
run("missing-lock", "check", "--project", scope, reject=["MISSING_LOCK", "rsl.toml"])
run("create-lock", "api", "lock_update", "--project", scope)
a = compile_project("materials", scope)
assert a["counts"] == {"minecraft:iron_block": 1, "minecraft:stone": 3, "minecraft:dirt": 1, "minecraft:glass": 1}
original = main.read_text("utf-8")
write(main, peer.read_text("utf-8"))
write(peer, original)
b = compile_project("swapped", scope)
assert (a["designId"], a["counts"]) == (b["designId"], b["counts"])
compile_project("private-entry", scope, "one.gates.parts.Layer", reject=["PRIVATE_ENTRY", "alice/paint/1"])
write(main, "module app\nfn row() -> Int { return parts.rows(5,2) }\n")
compile_project("leak", scope, reject=["UNKNOWN_OR_PRIVATE", "src/main.rsl"])
write(main, "module app\n")
write(peer, imports + '''machine Main {
    let start = 2
    for i in 0..<2 {
        let start = start + i
        place parts.Unit() as tile at (start,0,0)
    }
    self[start,1,0] = mc.glass
}
''')
block = compile_project("block", scope)
assert block["counts"] == {"minecraft:stone": 2, "minecraft:glass": 1}
write(peer, imports + '''machine Main {
    if true { place parts.Unit() as internal at (0,0,0) }
    internal[0,0,0] = mc.glass
}
''')
compile_project("outside-block", scope, reject=["UNKNOWN_OR_PRIVATE", "internal", "src/peer.rsl"])
write(peer, imports + '''record Hidden { n: Int }
pub fn leak(value: Hidden) -> Int { return value.n }
machine Main { self[leak(Hidden(1)),0,0] = mc.stone }
''')
compile_project("private-signature", scope, reject=["PRIVATE_TYPE", "Hidden"])
for label, code, expect in [
    ("private-member", "place parts.Layer() as x at (0,0,0)", ["PRIVATE_DECLARATION", "alice/paint/1"]),
    ("private-type", "let x: parts.Width = 1", ["PRIVATE_DECLARATION", "parts.Width"]),
    ("limited", "self[parts.rows(0,2),0,0] = mc.stone", ["1.."]),
    ("different-version", "self[parts.offset(next.Color.Blue),0,0] = mc.stone", ["TYPE_MISMATCH", "alice/paint/1", "alice/paint/2"]),
    ("different-publisher", "self[parts.thickness(remote.Paint(2)),0,0] = mc.stone", ["TYPE_MISMATCH", "alice/paint/1", "bob/paint/1"]),
    ("wildcard", "place Unit() as x at (0,0,0)", ["UNKNOWN_OR_PRIVATE", "Unit"]),
    ("no-math", "self[math.ceilDiv(5,2),0,0] = mc.stone", ["UNKNOWN_OR_PRIVATE", "math"]),
]:
    write(peer, imports + "machine Main { " + code + " }\n")
    compile_project(label, scope, reject=expect)

nested = work / "nested"
project(nested, '"studio/panels" = "1"\n"rsl/std" = "0.1.0"\n')
for version, material in [("1", "iron_block"), ("2", "glass")]:
    package(nested, "studio/panels", version, "module gates\nimport tile.tiles as inner\n"
            "pub structure Panel { place inner.Tile() as part at (0,0,0) }\n", f'"metal/tile" = "{version}"\n')
    leaf = package(nested, "metal/tile", version, "module tiles\npub structure Tile { self[0,0,0] = mc." + material + " }\n")
    write(leaf / "src/spare.rsl", "module tiles\npub fn spare() -> Int { return 7 }\n")
write(nested / "src/work.rsl", '''module app
import panels.gates as g
import std.math as numbers
machine Main { self[0,0,0] = mc.glass }
machine Selected {
    place g.Panel() as front at (0,0,0)
    self[numbers.ceilDiv(5,2),0,0] = mc.stone
}
environment Lab {
    world = empty(mc.overworld)
    chunks = loaded
    mount = Pos(0, 80, 0)
}
testbench Check for Selected() in Lab() {
    timeline {
        wait 1gt
        expect true
    }
}
''')
lock = run("lock", "api", "lock_update", "--project", nested)
before = compile_project("selected", nested, "app.Selected", "--test", "app.Check")
zip_path = work / "project.rsproj"
build = work / "build/selected"
summary = run("pack", "pack", zip_path, "--project", nested, "--blueprint", build / "candidate.rsbp",
              "--spec", build / "scenario.json")
assert summary["entry"] == "app.Selected" and summary["currentSemantics"] and not summary["missingRevisions"]
incomplete = work / "incomplete.rsproj"
conflicting = work / "conflicting.rsproj"
with ZipFile(zip_path) as archive:
    with ZipFile(io.BytesIO(archive.read(summary["blueprint"]))) as blueprint:
        meta = json.loads(blueprint.read("manifest.json"))["metadata"]
    deps = json.loads(archive.read(summary["spec"]))["dependencies"]
    assert meta["lock"] == json.loads(deps["dependencies"]) == json.loads(archive.read("rsl.lock")) == lock
    assert meta["semanticRevision"] == deps["semanticRevision"] == lock["semanticRevision"] == REVISION
    with ZipFile(incomplete, "w") as bad:
        for name in archive.namelist():
            if not name.endswith("/src/spare.rsl"):
                bad.writestr(name, archive.read(name))
    with ZipFile(conflicting, "w") as bad:
        for name in archive.namelist():
            contents = archive.read(name)
            if name == "rsl.lock":
                contents = json.dumps({**lock, "semanticRevision": "rsl-1.0-draft.1"}).encode()
            bad.writestr(name, contents)

original_lock = (nested / "rsl.lock").read_bytes()
project(nested, '"studio/panels" = "2"\n"rsl/std" = "0.1.0"\n')
preview = run("preview", "api", "lock_preview", "--project", nested)
assert set(preview["changed"]) == set(preview["affectedPackages"]) == {"studio/panels", "metal/tile"}
assert (nested / "rsl.lock").read_bytes() == original_lock
run("pinned", "inspect", "--project", nested, reject=["studio/panels@1", "studio/panels@2"])
run("updated", "api", "lock_update", "--project", nested)
assert compile_project("upgraded", nested, "app.Selected")["counts"] == {"minecraft:glass": 1, "minecraft:stone": 1}
project(nested, '"studio/panels" = "2"\n"metal/tile" = "1"\n"rsl/std" = "0.1.0"\n')
run("conflict", "api", "lock_preview", "--project", nested, reject=["mylab -> metal/tile@1", "studio/panels@2 -> metal/tile@2"])
project(nested, '"studio/panels" = "2"\n"rsl/std" = "0.1.0"\n')
write(leaf / "rsl.toml", (leaf / "rsl.toml").read_text("utf-8").replace("fabric", "other"))
run("loader", "api", "lock_preview", "--project", nested, reject=["studio/panels@2 -> metal/tile@2", "loader=other"])

library = work / "empty-library"
library.mkdir()
restored = work / "offline"
unpack = run("unpack", "unpack", zip_path, "--out", restored)
assert unpack["currentSemantics"] and not unpack["missingDependencies"] and not unpack["missingDependencySources"]
after = compile_project("rebuilt", restored, "--test", "app.Check")
assert all(before[key] == after[key] for key in ("designId", "specId", "entry", "counts"))
missing = run("missing-source", "unpack", incomplete, "--out", work / "damaged")
assert missing["missingDependencies"] == ["metal/tile"]
assert missing["missingDependencySources"] == [".rsl/packages/project/metal/tile/1/src/spare.rsl"]
run("damaged", "inspect", "--project", work / "damaged", reject=["spare.rsl"])
mixed = run("mismatch", "unpack", conflicting, "--out", work / "mixed")
assert not mixed["currentSemantics"] and mixed["revisionConflict"] and mixed["lockConflict"]
run("wrong-revision", "inspect", "--project", work / "mixed", reject=["semanticRevision"])
historical = ROOT / "evidence/07/archive/twin-pass.rsproj"
old = run("legacy", "unpack", historical, "--out", work / "old")
assert not old["currentSemantics"] and len(old["missingRevisions"]) == 3
old_lock = (work / "old/rsl.lock").read_bytes()
renewed = compile_project("recompiled", work / "old", "--test", "demo.twin.Timing")
assert renewed["semanticRevision"] == REVISION and renewed["warnings"]
assert (work / "old/rsl.lock").read_bytes() == old_lock
print("PASS", work)
