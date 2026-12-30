"""Compile the same unpartitioned project under different physical schedules."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import zipfile

here = Path(__file__).resolve().parent
parser = argparse.ArgumentParser()
parser.add_argument("kit", type=Path)
parser.add_argument("work", type=Path)
parser.add_argument("--reference", type=Path, help="older unpacked v1.4 kit without slice scheduling")
args = parser.parse_args()
kit, work = args.kit.resolve(), args.work.resolve()
work.mkdir(parents=True, exist_ok=False)


def read(path):
    return json.loads(path.read_bytes())


def write(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def build(tool, width):
    root = work / str(width or "reference")
    src = root / "src"
    src.mkdir(parents=True)
    sample = kit / "examples/logic-lab"
    shutil.copyfile(here / "Boundary.rsl", src / "Boundary.rsl")
    shutil.copyfile(sample / "rsl.lock", root / "rsl.lock")
    shutil.copytree(sample / "profiles", root / "profiles")
    config = (sample / "rsl.toml").read_text(encoding="utf-8")
    config = config.replace("bench.word", "bench.slice").replace("WordStep", "Boundary")
    (root / "rsl.toml").write_text(config, encoding="utf-8")
    opt = "-Xmx460m -XX:ActiveProcessorCount=3" + (" -Drsl.sliceSections=" + str(width) if width else "")
    cmd = [str(tool / ("rsl.bat" if os.name == "nt" else "rsl")), "compile",
           "--project", str(root), "--entry", "bench.slice.Boundary", "--json"]
    write(root / "request.json", dict(argv=cmd, JDK_JAVA_OPTIONS=opt))
    with (root / "summary.json").open("wb") as output, (root / "error.log").open("wb") as err:
        subprocess.run(cmd, env=dict(os.environ, JDK_JAVA_OPTIONS=opt), stdout=output, stderr=err, check=True)
    summary = read(root / "summary.json")
    file = Path(summary["blueprint"])
    ir = file.parent / "ir"
    layout, physical = read(ir / "layout.json"), read(ir / "physical.json")
    assert summary["status"] == "STATIC_OK" and summary["cells"] == len(physical["cells"]) == 30
    seen = {}
    for stamp, cell in zip(layout["stamps"], physical["cells"], strict=True):
        assert cell == {**layout["templates"][stamp["template"]], "pos": stamp["at"]}
        key = (cell["part"], *(cell["pos"][axis] for axis in "xyz"))
        assert key not in seen
        seen[key] = cell
    assert seen["yard", 16, 0, 0]["block"] == "minecraft:stone"
    assert seen["vault", 16, 0, 0]["block"] == "minecraft:gold_block"
    assert all(seen[p, 0, 0, 0]["block"] == "minecraft:repeater" and
               seen[p, 0, -1, 0]["block"] == "minecraft:stone" for p in ("yard", "vault"))
    assert [seen["yard", x, 0, 16]["state"]["part"] for x in (-1, 0)] == ["foot", "head"]
    assert [seen["vault", 31, y, 15]["state"]["half"] for y in (15, 16)] == ["lower", "upper"]
    shared, = physical["metadata"]["shared"]
    assert shared["owners"] == [s["block"]["path"] for s in shared["sources"]] == ["yard.a","yard.b"]
    cart, = physical["entities"]
    assert cart["travel"]["boxes"][0]["lo"]["x"] == 12 and cart["clearance"]["boxes"][0]["hi"]["x"] == 19
    assert len(physical["ports"]) == 4 and physical["blockEntities"]
    with zipfile.ZipFile(file) as z:
        manifest = json.loads(z.read("manifest.json"))
        assert manifest["cellCount"] == len(physical["cells"])
        tables = manifest["metadata"]["traceData"]
        for key, count in manifest["traceCounts"].items():
            tables[key] = [None] * count
        for section in manifest["sections"]:
            for key, table in section["traceTables"].items():
                indices = [i for row in table["order"] for i in range(row["start"], row["start"]+row["count"])]
                for i, value in zip(indices, json.loads(z.read(table["file"])), strict=True):
                    assert tables[key][i] is None
                    tables[key][i] = value
        assert manifest["metadata"] == physical["metadata"]
    schedule = physical.get("materialization")
    if width:
        assert schedule["sectionsPerAxis"] == width and schedule["reusedCells"] == 0
        assert schedule["assembledCells"] == 30 and schedule["peakActiveSlices"] == 1
    facts = {k: physical[k] for k in ("designId","profileId","cells","ports","parts","entities","blockEntities",
                                     "metadata","instances","placements","networks","operations","unchecked")}
    return facts, dict(candidateId=summary["candidateId"], schedule=schedule, cells=30,
                       shared=shared["owners"], work=summary["budget"]["counts"])


reference = None
result = {}
for width in ([None] if args.reference else []) + [1, 2, 8]:
    data, record = build(args.reference.resolve() if width is None else kit, width)
    if reference is None:
        reference = data
    else:
        different = [k for k in reference if reference[k] != data[k]]
        if different:
            raise ValueError((width, different, [k for k,v in reference["metadata"].items() if v != data["metadata"].get(k)]))
    result[str(width or "reference")] = record
assert result["1"]["schedule"]["slices"] > result["2"]["schedule"]["slices"]
write(work / "results.json", dict(equal=list(reference), results=result))
print({k: (v["schedule"] or {}).get("slices") for k,v in result.items()})
