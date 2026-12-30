"""Run the RSL testbench through the kit's logic-preview command, one image at a time.

    python -X utf8 verify.py KIT WORK
    python -X utf8 verify.py KIT WORK --case sample fib handshake --unit-time 900gt
    python -X utf8 verify.py KIT WORK --read 0001

WORK/0001 contains the exact project, requests, responses, traces and coverage.
The hand-written expectations and input schedules are part of the RSL project.
"""
import argparse
from collections import Counter, defaultdict
import csv
import json
import os
from pathlib import Path
import shutil
import subprocess

HERE = Path(__file__).resolve().parent
TEST = "bench.r16.Trace"
OPS = ("HALT LDI LHI LD ST LDX STX TAX TXA ADD SUB ADDI AND OR XOR ANDI NOT "
       "SHL SHR JMP JZ JNZ JN JNN JC JNC IN OUT NOP").split()
# Edges, retired instructions, acknowledgement edges, writes (edge, port, value).
CASES = {
    "sample": (6, 6, [0], [(4, 0, 23)]),
    "fib": (46, 46, [0], [(6, 0, 0), (14, 0, 1), (22, 0, 1), (30, 0, 2), (38, 0, 3)]),
    "data": (33, 33, [], []),
    "branches": (17, 17, [], []),
    "ports": (22, 21, [], [(2, 0, 33317), (4, 1, 65529), (5, 1, 65529), (7, 2, 1), (9, 3, 511),
                            (11, 4, 16639), (13, 5, 63), (15, 6, 65472), (18, 7, 11), (20, 7, 5)]),
    "handshake": (29, 18, [2, 7, 19, 21], [(13, 0, 13), (26, 0, 8)]),
    "wrap": (7, 7, [0, 4], []),
}
IMAGES = {
    "sample": "D000 2005 8800 7005 D800 0000",
    "fib": ("D000 A015 2000 0801 2002 1801 D800 4802 2001 1800 5FFF 2000 A015 "
            "1802 D800 4801 2002 1800 5FFF 2000 A805 0000"),
}


def require(ok, detail):
    if not ok:
        raise ValueError(detail)


def save(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def load(path):
    with path.open(encoding="utf-8-sig") as f:
        return json.load(f)


def prepare(args):
    kit, work = args.kit.resolve(), args.work.resolve()
    exe = kit / ("rsl.bat" if os.name == "nt" else "rsl")
    require(exe.is_file() and any((kit / "tools/lib").glob("rsl-tools-*.jar")), f"missing RSL kit: {kit}")
    number = max((int(p.name) for p in work.glob("[0-9]*") if p.name.isdigit()), default=0) + 1
    root = work / f"{number:04}"
    project = root / "project"
    (project / "profiles").mkdir(parents=True)
    shutil.copytree(HERE / "src", project / "src")
    for name in ("rsl.toml", "rsl.lock"):
        shutil.copyfile(HERE / name, project / name)
    profile = "profiles/lab-fabric.json"
    shutil.copyfile(kit / "examples/twin" / profile, project / profile)
    settings = dict(RSL_STATE_HOME=str(root / "state"), RSL_JOBS=str(root / "state/jobs"),
                    RSL_LIBRARY=str(kit / "library"),
                    JAVA_TOOL_OPTIONS="-Xmx800m -XX:TieredStopAtLevel=1 -XX:+UseParallelGC -XX:CICompilerCount=3")
    save(root / "input.json", dict(kit=str(kit), cases=args.case, cwd=str(Path.cwd()), env=settings))
    print(root, flush=True)
    for name in args.case:
        folder = root / name
        folder.mkdir()
        params = dict(choice=list(CASES).index(name))
        if args.unit_time:
            params["unitTime"] = args.unit_time
        save(folder / "parameters.json", params)
        argv = [str(exe), "logic-preview", TEST, "--project", str(project), "--test-parameters",
                "@" + str(folder / "parameters.json"), "--json"]
        save(folder / "command.json", dict(argv=argv))
        raw = folder / "preview.json"
        with raw.open("wb") as out, (folder / "preview.stderr").open("wb") as err:
            result = subprocess.run(argv, stdout=out, stderr=err, env={**os.environ, **settings})
        save(folder / "command.json", dict(argv=argv, exitCode=result.returncode))
        if result.returncode:
            raise RuntimeError(f"{raw}: {load(raw).get('message') if raw.stat().st_size else 'see preview.stderr'}")
        print(name, "recorded", flush=True)
    return root


def assertions(name, p):
    require(p["kind"] == "logic" and p["test"] == TEST and p["complete"] and p["verdict"] is None, name)
    require(p["semanticRevision"] == "rsl-1.0-draft.4", p["semanticRevision"])
    require(p["mismatch"] == p["unresolved"] == p["unreached"] == 0,
            (name, p["firstMismatch"], p["firstUnresolved"], p["firstUncovered"]))
    require(all(p["metrics"][k] == 0 for k in ("simulationTicks", "nativeTrials", "candidates")), p["metrics"])
    require(int(p["testParameters"]["choice"]["value"]) == list(CASES).index(name), "test selection")
    image = [int(word["value"]) for word in p["parameters"]["image"] if word["type"] == "Bits<16>"]
    require(len(image) == 256, "expected 256 instruction words")
    if name in IMAGES:
        known = [int(word, 16) for word in IMAGES[name].split()]
        require(image == known + [0] * (256 - len(known)), f"unexpected {name} image")
    checks = defaultdict(set)
    reports = []
    for point in p["checkpoints"]:
        i = point["edgeIndex"]
        port = point["object"].removeprefix("dut.")
        value = p["edges"][i]["outputs"][port]
        require(value == point["ideal"] and point["phase"] == "post", point)
        if point["mode"] == "report":
            require(port == "commitWord" and point["status"] == "report", point)
            reports.append(i)
        else:
            require(point["status"] == "match" and point["expected"] == value, point)
            checks[i].add(port)
    require(reports == list(range(len(p["edges"]))) and p["match"] + len(reports) == len(p["checkpoints"]),
            f"incomplete trace: {name}")
    for i, edge in enumerate(p["edges"]):
        out = edge["outputs"]
        required = set("commit pc a c x lamps waiting ack halted memRead memWrite portWrite".split())
        if out["commit"]:
            required.update(("commitPc", "commitWord"))
            require(image[out["commitPc"]] == out["commitWord"], (name, i, out))
        if out["memRead"] or out["memWrite"]:
            required.update(("memAddr", "memData"))
        if out["portWrite"]:
            required.update(("port", "portData"))
        require(edge["edgeIndex"] == i and checks[i] == required, (name, i, required - checks[i]))


def inspect(name, folder, counts, paths):
    p = load(folder / "preview.json")
    assertions(name, p)
    acks, writes, trace = [], [], []
    commits = 0
    for e in p["edges"]:
        i, inputs, out = e["edgeIndex"], e["inputs"], e["outputs"]
        row = dict(edge=i, gt=e["requestedGt"], **inputs, **out, opcode="")
        if out["commit"]:
            commits += 1
            word = out["commitWord"]
            op = word >> 11
            row["opcode"] = OPS[op]
            counts[op] += 1
            if 20 <= op <= 25:
                target, fall = word & 255, (out["commitPc"] + 1) & 255
                require(out["pc"] in (target, fall) and target != fall, (name, i, "ambiguous branch"))
                paths[op]["taken" if out["pc"] == target else "fallThrough"] += 1
        if out["ack"]:
            acks.append(i)
        if out["portWrite"]:
            writes.append((i, out["port"], out["portData"]))
        trace.append(row)
    require((len(trace), commits, acks, writes) == CASES[name], (name, commits, acks, writes))
    require(trace[-1]["halted"], f"{name} did not halt")
    with (folder / "trace.tsv").open("w", encoding="utf-8", newline="") as f:
        writer = csv.DictWriter(f, fieldnames=trace[0].keys(), delimiter="\t")
        writer.writeheader()
        writer.writerows(trace)
    print(name, len(trace), "edges", commits, "commits", p["match"], "matches", flush=True)
    return dict(jobId=p["jobId"], designId=p["designId"], modelId=p["modelId"], revision=p["revision"],
                compilerBuild=p["compilerBuild"], profileId=p["profileId"], unitTime=p["parameters"]["unitTime"],
                edges=len(trace), commits=commits, reports=len(trace), matches=p["match"], acknowledgements=acks,
                portWrites=writes, final={k: trace[-1][k] for k in ("pc", "a", "c", "x", "lamps", "halted")})


def verify(root):
    counts, paths = Counter(), defaultdict(Counter)
    cases = load(root / "input.json")["cases"]
    results = {name: inspect(name, root / name, counts, paths) for name in cases}
    for key in ("revision", "profileId", "compilerBuild"):
        require(len({v[key] for v in results.values()}) == 1, f"different {key}")
    if set(cases) == set(CASES):
        require(set(counts) == set(range(29)), counts)
        require(all(paths[op]["taken"] and paths[op]["fallThrough"] for op in range(20, 26)), paths)
    totals = {k: sum(v[k] for v in results.values()) for k in ("edges", "commits", "matches", "reports")}
    coverage = dict(cases=results, totals=totals, operations={OPS[k]: counts[k] for k in sorted(counts)},
                    branches={OPS[k]: dict(paths[k]) for k in sorted(paths)})
    save(root / "coverage.json", coverage)
    print(totals, len(counts), "opcodes", root / "coverage.json")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("kit", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("--case", choices=CASES, nargs="+", default=list(CASES))
    parser.add_argument("--unit-time", help="RSL clock unit, e.g. 900gt")
    parser.add_argument("--read", help="verify a previously recorded directory, e.g. 0001")
    args = parser.parse_args()
    verify(args.work / args.read if args.read else prepare(args))


if __name__ == "__main__":
    main()
