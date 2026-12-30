"""E1. Compare old project bindings with a v1.3 kit, then migrate copies and replay transfer evidence."""
import argparse
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time
from zipfile import ZipFile

HERE = Path(__file__).resolve().parent
V2, V3, V4 = ("rsl-1.0-draft." + str(n) for n in (2, 3, 4))


def save(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def prepare(source, project, profile, lock):
    shutil.copytree(source / "src", project / "src")
    shutil.copyfile(source / "rsl.toml", project / "rsl.toml")
    if lock:
        shutil.copyfile(lock, project / "rsl.lock")
    (project / "profiles").mkdir()
    shutil.copyfile(profile, project / "profiles/lab-fabric.json")


def preview(client, project, test):
    job = client.logic_preview(project, test)
    while not client.job_status(job["jobId"], project=project)["done"]:
        time.sleep(0.04)
    return client.job_result(job["jobId"], project=project, view="logic", attempt=job["attempt"])


def physical(build):
    with ZipFile(build["blueprint"]) as z:
        return {k: z.read(k) for k in z.namelist() if not k.endswith("/") and
                k.startswith(("blocks/", "ports/", "block_entities/", "entities/"))}


def migration_delta(old, new):
    """Keep legacy-to-legacy byte checks. A draft change can add the NAND pulse filter."""
    assert old["ports"] == new["ports"]
    a, b = physical(old), physical(new)
    if a == b:
        return []
    assert {k: v for k, v in a.items() if not k.startswith("blocks/")} == {
        k: v for k, v in b.items() if not k.startswith("blocks/")}
    def ir(build):
        return json.loads((Path(build["blueprint"]).parent / "ir/physical.json").read_bytes())
    before, after = ir(old), ir(new)
    for name in ("ports", "parts", "blockEntities", "entities"):
        assert before[name] == after[name]
    assert len(before["cells"]) == len(after["cells"])
    changes = []
    for previous, current in zip(before["cells"], after["cells"]):
        if previous == current:
            continue
        assert previous["block"] == "minecraft:repeater"
        assert previous["sources"]["block"]["reason"] == "logic.nand"
        assert previous["state"]["delay"] == "1"
        assert dict(previous, state=dict(previous["state"], delay="3")) == current
        changes.append(dict(pos=current["pos"], part=current["part"], owner=current["owner"],
                            previousRt=1, currentRt=3, source=previous["sources"]["block"]))
    assert changes
    return changes


def offsets(build):
    found = {}
    for row in build["obligations"]:
        for m in row.get("measurements", []):
            if m["kind"] == "portOffset":
                assert row["status"] == "PASS" and m["axis"] == m["installedAxis"]
                axis = m["axis"]
                a, b = (m[k]["pos"][axis[1].lower()] for k in ("sourceContact", "destinationContact"))
                assert b - a == m["measuredValue"]
                found[axis] = (m["measuredValue"], row["comparison"], int(row["limit"]["value"]))
    assert found == {"+X": (4, ">=", 4), "+Y": (0, "==", 0), "+Z": (0, "==", 0)}
    return found


def transfers(kit, work, jdk):
    # Exercise the same archived histories and independently checked transfer totals as v1.3.
    root = HERE.parent / "v1.3"
    spec = importlib.util.spec_from_file_location("flow_replay", root / "flow/replay.py")
    flow = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(flow)
    java, javac = (str(jdk / "bin" / tool) if jdk else tool for tool in ("java", "javac"))
    cp = os.pathsep.join(map(str, (work, kit / "tools/lib/*")))
    subprocess.run([javac, "-encoding", "UTF-8", "-cp", cp, "-d", work, root / "flow/FlowProbe.java"], check=True)

    def paired(requests):
        assert all(r["semanticRevision"] == V3 for r in requests)
        rows = flow.probe(java, cp, requests + [dict(r, semanticRevision=V4) for r in requests])
        copied = rows[len(requests):]
        for old, new in zip(rows, copied):
            assert dict(json.loads(old), semanticRevision=V4) == json.loads(new)
        return copied

    return dict(inbound=flow.inbound(paired), routing=flow.routing(paired, root / "native"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("kit", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("--legacy", type=Path, default=HERE.parents[1] / "dist/RSL-0.1.0-v1.3")
    parser.add_argument("--jdk", type=Path, help="JDK 25 home")
    args = parser.parse_args()
    kit, work, legacy = args.kit.resolve(), args.work.resolve(), args.legacy.resolve()
    work.mkdir(parents=True, exist_ok=False)
    jdk = args.jdk
    if not jdk and os.name == "nt":
        jdk = next((Path(os.environ["ProgramFiles"]) / "Eclipse Adoptium").glob("jdk-25*"), None)
    if jdk:
        os.environ["JAVA_HOME"] = str(jdk)
    os.environ["JAVA_TOOL_OPTIONS"] = (os.environ.get("JAVA_TOOL_OPTIONS", "") + " -Xmx256m -XX:TieredStopAtLevel=1").strip()
    sys.dont_write_bytecode = True
    sys.path.insert(0, str(kit / "sdk/python"))
    import rsl
    profile = kit / "examples/twin/profiles/lab-fabric.json"
    projects = {
        "custom": (HERE / "compat", "works.archive.Check", V2),
        "twin": (legacy / "examples/twin", "demo.twin.Timing", V2),
        "berth": (legacy / "examples/berth", "demo.berth.Crossing", V3),
        "routes": (HERE.parent / "v1.3/native/routes", "relay.sample.Paths", V3),
    }
    split = json.loads((HERE.parent / "v1.3/flow/split.json").read_bytes())
    split.pop("semanticRevision")
    baseline, migrated, rejected = {}, {}, {}

    def session(package, label):
        os.environ.update(RSL_LIBRARY=str(package / "library"), RSL_STATE_HOME=str(work / (label + "-state")))
        return rsl.Client(package / ("rsl.bat" if os.name == "nt" else "rsl"), cwd=work, mcp=True,
                          journal=work / (label + ".jsonl"))

    def reject(name, expected, op, *pos, **kw):
        try:
            result = op(*pos, **kw)
        except rsl.RslError as exc:
            result = exc.error
        assert result.get("code") == expected, (name, result)
        rejected[name] = dict(code=expected, message=result["message"])

    for label, package in (("legacy", legacy), ("current", kit)):
        with session(package, label) as client:
            default = client.call("logistics_review", **split)
            explicit = client.call("logistics_review", **split, semanticRevision=V3)
            if label == "legacy":
                old_default, old_explicit = default, explicit
            else:
                assert default == old_default == client.call("logistics_review", **split, semanticRevision=V2)
                assert explicit == old_explicit
                assert dict(explicit, semanticRevision=V4) == client.call("logistics_review", **split, semanticRevision=V4)
                assert [x["status"] for x in explicit["checks"]] == ["PASS", "FAIL", "INCONCLUSIVE"]
            for name, (source, test, version) in projects.items():
                project = work / label / name
                lock = source / "rsl.lock"
                prepare(source, project, profile, lock if lock.exists() else None)
                old = client.design_compile(project=project, test=test)
                assert old["status"] == "STATIC_OK" and old["semanticRevision"] == version
                save(work / (label + "-" + name + ".json"), old)
                if label == "legacy":
                    baseline[name] = old
                    continue
                prior = baseline[name]
                assert prior.keys() == old.keys()
                assert all(prior[k] == old[k] for k in ("revision", "designId", "specId", "ports", "obligations", "tests"))
                assert physical(prior) == physical(old) and prior["budget"]["counts"] == old["budget"]["counts"]
                target = work / "migrated" / name
                files = [project / "rsl.toml", *(project / "src").rglob("*.rsl")]
                before = {p: p.read_bytes() for p in files}
                change = client.lock_preview(project, semantic_revision=V4)
                assert change["revisionChanged"] and change["requiresManifestUpdate"] and not target.exists()
                assert change["previousSemanticRevision"] == version and not change["uncheckedDeclarations"]
                if name == "custom":
                    assert {r["name"] for r in change["nameConflicts"]} == {"portOffset", "readWord"}
                    assert all(r["resolution"] == "USER_DECLARATION" for r in change["nameConflicts"])
                move = client.lock_update(project, semantic_revision=V4, out=target)
                assert move["format"] == 2 and move["semanticRevision"] == V4 and move["migration"]["requiresNewSpec"]
                bindings = move["migration"]["previousBindings"]
                assert bindings == change["previousBindings"]
                assert bindings["candidates"][0]["candidateId"] == old["candidateId"]
                assert bindings["specs"][0]["specId"] == old["specId"]
                assert all(p.read_bytes() == data for p, data in before.items())
                assert all((target / p.relative_to(project)).read_bytes() == before[p] for p in files[1:])
                assert ((project / "rsl.lock").read_bytes() == lock.read_bytes() if lock.exists()
                        else not (project / "rsl.lock").exists())
                new = client.design_compile(project=target, test=test)
                assert new["status"] == "STATIC_OK" and new["semanticRevision"] == V4
                assert new["revision"] == move["migration"]["revision"]
                assert all(old[k] != new[k] for k in ("revision", "designId", "candidateId", "specId"))
                pulse_filters = migration_delta(old, new)
                save(work / ("migrated-" + name + ".json"), new)
                migrated[name] = dict(before=version, after=V4, oldSpec=old["specId"], newSpec=new["specId"],
                                      cells=new["cells"], names=change["nameConflicts"], pulseFilters=pulse_filters)
                if name == "custom":
                    for p in (project, target):
                        page = preview(client, p, test)
                        assert page["match"] == 2 and [r["ideal"] for r in page["checkpoints"]] == [True, False]
                    reject("overrideParameters", "INVALID_ARGUMENT", client.call, "logic_preview",
                           project=target, test=test, parameters={"lane": 1})
                    reject("physicalPreview", "INVALID_ARGUMENT", client.call, "logic_preview",
                           project=target, test=test, blueprint=new["blueprint"])
                if name == "berth":
                    assert offsets(old) == offsets(new)
                    migrated[name]["offsets"] = offsets(new)
                    for p in (project, target):
                        bad = client.design_compile("demo.berth.Berth", project=p, parameters={"clearance": 11})
                        assert bad["status"] == "NO_SOLUTION" and "portOffset" in bad["message"]
                    for key, code, selectors in (
                        ("oldCandidate", "SEMANTIC_REVISION", dict(test=test, incremental_from=old["blueprint"])),
                        ("oldSpec", "SEMANTIC_REVISION", dict(spec=old["spec"])),
                        ("oldSpecId", "MISSING_SPEC", dict(spec_id=old["specId"])),
                        ("staleSource", "STALE_REVISION", dict(test=test, revision=old["revision"])),
                        ("wrongProfile", "PROFILE_MISMATCH", dict(test=test, profile_id="other")),
                        ("testAndSpec", "SELECTOR_CONFLICT", dict(test=test, spec_id=new["specId"])),
                        ("specAndRevision", "SELECTOR_CONFLICT", dict(spec_id=new["specId"], revision=new["revision"])),
                        ("twoSpecs", "SELECTOR_CONFLICT", dict(spec_id=new["specId"], spec=new["spec"])),
                        ("unboundParameters", "TEST_PARAMETERS", dict(spec_id=new["specId"], test_parameters={"x": 1})),
                    ):
                        reject(key, code, client.design_compile, project=target, **selectors)
                print(name, version, "->", V4, new["cells"], flush=True)

    current, upgraded = work / "current", work / "migrated"
    with session(kit, "locks") as client:
        for name, source, lock, expected in (
            ("missing", upgraded / "custom", None, "MISSING_LOCK"),
            ("missingDependency", current / "twin", None, "MISSING_LOCK"),
            ("conflict", upgraded / "custom", current / "berth/rsl.lock", "SEMANTIC_REVISION"),
            ("undeclared", current / "custom", upgraded / "custom/rsl.lock", "SEMANTIC_REVISION"),
        ):
            project = work / name
            prepare(source, project, profile, lock)
            reject(name, expected, client.project_inspect, project)
        words = HERE.parent / "prototype-v14/words"
        draft3 = work / "words3"
        prepare(words, draft3, profile, current / "berth/rsl.lock")
        manifest = draft3 / "rsl.toml"
        manifest.write_text(manifest.read_text("utf-8").replace(V4, V3), encoding="utf-8")
        reject("oldBuiltin", "UNKNOWN_OR_PRIVATE", preview, client, draft3, "bench.words.ReadTable")
        draft4 = work / "words4"
        client.lock_update(draft3, semantic_revision=V4, out=draft4)
        table = preview(client, draft4, "bench.words.ReadTable")
        assert [r["ideal"] for r in table["checkpoints"]] == [7, 13, 9, 11, 4, 11]
        assert table["match"] == 6
    flow = transfers(kit, work, jdk)
    save(work / "summary.json", dict(migrations=migrated, rejected=rejected, table=table["match"],
                                     split=[r["status"] for r in explicit["checks"]], flow=flow))
    print("E1 verified", work / "summary.json")


if __name__ == "__main__":
    main()
