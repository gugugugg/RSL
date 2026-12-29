"""Replay the archived G01–G18 projects and a changed layout. Only a new output directory is written."""
from pathlib import Path
import json
import shutil
import zipfile
from verify_projects import arguments, invoke, read, run, save

def replay():
    kit, out, native = arguments()
    old = Path(__file__).resolve().parent.parent / "gap-v12"
    groups = read(old / "实测索引.json")["cases"]
    with zipfile.ZipFile(old / "复核材料.zip") as original:
        def project(label, name):
            path = out / label
            (path / "src").mkdir(parents=True)
            for part in ("rsl.toml", "src/rack.rsl"):
                (path / part).write_bytes(original.read(f"cases/{name}/{part}"))
            sample = kit / "examples/twin"
            shutil.copyfile(sample / "rsl.lock", path / "rsl.lock")
            shutil.copytree(sample / "profiles", path / "profiles")
            return path
        def build(folder, tag, *args):
            a = invoke(kit, folder, folder, tag, "compile", *args, "--out", folder / (tag + ".files"))
            print(folder.name, tag, a.get("status"), a.get("cells", ""), a.get("message", "")[:126], flush=True)
            return a
        def simulate(folder, label, candidate, *select):
            if native and "blueprint" in candidate:
                return run(kit, folder, folder, label, candidate, *select)
        for name, group in groups.items():
            folder = project(name, name)
            if name == "head":
                file = "explicit.parameters.json"
                (folder / file).write_bytes(original.read("cases/head/" + file))
                for tag, params in (("implicit", []), ("explicit", ["--parameters", "@" + file])):
                    a = build(folder, tag, "--test", "Arrival", *params)
                    simulate(folder, "game-" + tag, a)
                save(folder / "conflict.parameters.json", {"span":"3rt"})
                build(folder, "conflict", "--test", "Arrival", "--parameters", "@conflict.parameters.json")
                invoke(kit, folder, folder, "tree", "check", "src/rack.rsl", "--ast")
            elif name == "retake":
                prior = project("retake-6", name)
                (prior / "src/rack.rsl").write_bytes(original.read("cases/retake/evidence/earlier.rsl.txt"))
                before = build(prior, "before", "--test", "Arrival")
                saved = invoke(kit, prior, prior, "oldGame", "test", "--blueprint", before["blueprint"],
                               "--results", folder / "out/runs", "--offline") if native and "blueprint" in before else None
                after = build(folder, "after", "--test", "Arrival")
                if saved and saved.get("runId"):
                    simulate(folder, "historicalRef", after, "--spec-from-run", saved["runId"])
                    simulate(folder, "historicalFile", after, "--spec", before["spec"])
                    simulate(folder, "current", after, "Arrival")
            else:
                captured = next(c for c in group["calls"] if c["command"] == "compile")
                args = json.loads(original.read(captured["path"]).decode("utf-8-sig"))["args"]
                a = build(folder, "compile", *args[1:-1])
                if name in {"limit","slack","wait","sample","negative","oknone","skipbench"}:
                    simulate(folder, "run", a)
                if name in {"rank","bracket"}:
                    invoke(kit, folder, folder, "tree", "check", "src/rack.rsl", "--ast")
                if name == "relocate" and a.get("blueprint"):
                    for sibling in ("hold", "holder"):
                        b = read(out / sibling / "compile.json")["response"]
                        if "blueprint" in b:
                            invoke(kit, folder, folder, "compare-" + sibling, "diff", b["blueprint"], a["blueprint"])

        # Different entry, default, formal parameter, physical offset and local repeater coordinate.
        f = project("offset", "head")
        source = f / "src/rack.rsl"
        changes = [("PulseRack","LampChain"),("span","lastDelay"),("Spur","Strip"),("Arrival","OnTime"),
                   ("2rt)", "4rt)"),("lastDelay = 4rt", "lastDelay = 3rt"),("== 6gt", "== 8gt"),
                   ("as gate at (3, 0, 2)", "as gate at (-7, 0, 5)"),
                   ("0..=3, 0, 0","0..=4, 0, 0"),("self[3, 1, 0]", "self[4, 1, 0]"),
                   ("self[2, 1, 0] = repeater", "self[2, 1, 0] = mc.redstone_wire\n    self[3, 1, 0] = repeater")]
        text = source.read_text("utf-8")
        for pattern, replacement in changes:
            assert pattern in text, pattern
            text = text.replace(pattern, replacement)
        source.write_text(text,encoding="utf-8",newline="\n")
        manifest = f / "rsl.toml"
        manifest.write_text(manifest.read_text("utf-8").replace("PulseRack", "LampChain"), encoding="utf-8",newline="\n")
        a = build(f, "compile", "--test", "OnTime")
        simulate(f, "run", a)
if __name__ == "__main__":
    replay()

