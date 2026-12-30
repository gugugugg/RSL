"""Write ordinary negative and positive coordinates, change one block, then move only the source lines."""
import json, os, shutil, sys, time, zipfile
from pathlib import Path

kit, work = (Path(name).resolve() for name in sys.argv[1:])
sys.path.insert(0, str(kit/"sdk/python"))
from rsl import Client, RslError

work.mkdir(parents=True)
project = work/"单元 复核"
src = project/"src/Board.rsl"
src.parent.mkdir(parents=True)
example = kit/"examples/logic-lab"
shutil.copyfile(example/"rsl.lock", project/"rsl.lock")
config = (example/"rsl.toml").read_text("utf-8")
(project/"rsl.toml").write_text(config.replace("bench.word.WordStep", "relay.board.Board")
                                .replace("bench.word", "relay.board"), encoding="utf-8")
shutil.copytree(example/"profiles", project/"profiles")
profile = project/"profiles/lab-fabric.json"
env = {"RSL_STATE_HOME":work/"state", "RSL_JOBS":work/"state/jobs", "RSL_LIBRARY":kit/"library"}
os.environ.update({k:str(v) for k,v in env.items()})
cmd = ["java", "-Xmx1400m", "-XX:ActiveProcessorCount=3", "-cp", str(kit/"tools/lib/*"), "dev.rsl.tools.Main"]


def read(path):
    return json.loads(path.read_text("utf-8-sig"))


def emit(edited, extra_line):
    lines = ["module relay.board", "", "machine Board {"]
    if extra_line:
        lines += [""]
    for z in range(-20,20):
        for x in range(-32,32):
            block = "cyan_concrete" if edited and (x,z)==(-1,0) else "lime_concrete"
            lines.append(f'    self[{x}, 0, {z}] = block("minecraft:{block}")')
    src.write_text("\n".join([*lines,"}",""]), encoding="utf-8", newline="\n")


def direct(client, name, parent=None):
    b = client.design_compile("relay.board.Board", project=str(project), incremental_from=parent)
    assert b["status"] == "STATIC_OK" and b["cells"] == 2560
    archive = Path(b["blueprint"])
    (work/(name+".json")).write_text(json.dumps(b,ensure_ascii=False),encoding="utf8")
    page = client.blueprint_read(b["candidateId"], project=str(project), full=True)
    cells = page["cells"]
    assert len(cells) == b["cells"]
    ir = archive.parent/"ir"
    for stage in ("structure","logic"):
        assert read(ir/(stage+".json"))["frame"]["localWrites"] == cells, stage
    assert read(ir/"physical.json")["cells"] == cells
    layout = read(ir/"layout.json")
    assert len(layout["stamps"]) == len(cells)
    assert len({tuple(c["pos"][k] for k in "xyz") for c in cells}) == len(cells)
    with zipfile.ZipFile(archive) as bp:
        assert bp.testzip() is None
    count = sum(cell["block"]=="minecraft:cyan_concrete" for cell in cells)
    assert count == (0 if name=="base" else 1)
    print(name, b.get("reusedArchiveSections",0), b.get("incremental",{}).get("literalExpansion",{}).get("reusedBatches"), flush=True)
    results[name] = {k:b[k] for k in ("candidateId","revision","designId","cells","reusedArchiveSections","incremental") if k in b}
    return b["blueprint"], cells


def same_time_profile(client):
    raw, stat = profile.read_bytes(), profile.stat()
    key = read(profile)["profileId"].encode()
    changed = raw.replace(key,key[:-1] + (b"0" if key[-1:]!=b"0" else b"1"))
    assert changed != raw and len(changed)==len(raw)
    def write(data):
        profile.write_bytes(data)
        os.utime(profile,ns=(stat.st_atime_ns,stat.st_mtime_ns))
        assert profile.stat().st_mtime_ns==stat.st_mtime_ns
    original = client.project_inspect(str(project))
    write(changed)
    try:
        try:
            client.project_inspect(str(project))
            raise AssertionError("altered profile accepted")
        except RslError as e:
            assert "Target profile ID mismatch" in str(e),e
    finally:
        write(raw)
    again = client.project_inspect(str(project))
    assert original["profileId"] == again["profileId"]
    results["profile"] = dict(sameSize=True,sameTime=True,modifiedRejected=True,originalRestored=True)


results = {}
with Client(cmd, mcp=True) as c:
    emit(False,False)
    base, first = direct(c,"base")
    same_time_profile(c)
    emit(True,False)
    edited, second = direct(c,"edited",base)
    _, cold = direct(c,"cold")
    assert cold==second and results["edited"]["reusedArchiveSections"]>0
    assert sum(u["block"]!=v["block"] for u,v in zip(first,second)) == 1
    emit(True,True)
    _, shifted = direct(c,"shifted",edited)
    _, control = direct(c,"shifted-cold")
    assert shifted == control and shifted != second
    assert results["shifted"]["reusedArchiveSections"]==0
    assert all(v["sources"]["block"]["line"]==u["sources"]["block"]["line"]+1 for u,v in zip(second,shifted))
    results["checked"] = dict(wholeCellLists=5,sourceLinesMoved=len(shifted),editedBlocks=1)
(work/"results.json").write_text(json.dumps(results,indent=2,ensure_ascii=False)+"\n",encoding="utf8")
