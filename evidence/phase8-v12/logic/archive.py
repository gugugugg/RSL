"""Save original game observations with their tested blueprints, then rejudge them offline."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import zipfile

from replay import HERE, LOGIC_ONLY, NATIVE, STATIC, java_executable, measured, read, require, static_result, write


FILES = ("candidate.rsbp", "scenario.json", "observations.json", "report.json")


def static_files(output, index_file, installation):
    if not index_file.exists():
        return
    evidence=read(index_file)
    require(evidence["installation"]==installation, "static results and native runs came from different builds")
    output.write(index_file,"static.json")
    for name,row in evidence["cases"].items():
        require(name in STATIC, "unknown component "+name)
        folder=HERE.parents[2]/row["directory"]
        build=read(folder/(name+".build.json"))
        # Keep original diagnostics and positions without machine-specific command paths.
        keys=("status","code","message","diagnostics") if row["status"]=="ERROR" else ("status",)
        result={k:build[k] for k in keys if k in build}
        output.writestr("static/"+name+".build.json",json.dumps(result,ensure_ascii=False))
        if row["status"]!="ERROR":
            source=name+(".logic.json" if name in LOGIC_ONLY else ".rsbp.files/ir/physical.json")
            output.write(folder/source,"static/"+source)


def create(index_file, archive):
    evidence = read(index_file)
    require(evidence.get("installation"), "provide records.json from combine.py")
    with zipfile.ZipFile(archive, "x", zipfile.ZIP_DEFLATED) as output:
        output.write(index_file, "records.json")
        static_files(output,index_file.with_name("static.json"),evidence["installation"])
        for name, row in evidence["runs"].items():
            require(name in NATIVE and row["verdict"]=="report.json", "unrecognized run "+name)
            directory = HERE.parents[2] / row["evidence"]
            require(directory.name==row["runId"], "mismatched run directory "+name)
            for filename in FILES:
                output.write(directory / filename, name+"/"+filename)
    print(f"{len(evidence['runs'])} runs in {archive}, {archive.stat().st_size} bytes")


def verify(name, directory, row):
    raw, saved, result = [read(directory / f) for f in ("observations.json","report.json","evaluated.json")]
    for field in ("candidateId","specId","runId","profileId"):
        require(result[field]==saved[field]==raw[field]==row[field], f"{name} changed {field}")
    require(result["status"]==saved["status"]==row["status"]==NATIVE[name], f"{name} verdict changed")
    require(row["advancedGt"]==raw["advancedGt"] and row["installed"]==len(raw["cells"]), "scope changed "+name)
    require(result.get("truthCoverage")==saved.get("truthCoverage")==row.get("truthCoverage"), "coverage changed "+name)
    initial = [rule["initialState"] for rule in result.get("obligations", ()) if rule.get("initialState")]
    require((initial[0] if initial else None)==row.get("initialState"), "startup changed "+name)
    actual = measured(name, result, raw, directory/"physical.json")
    expected = row["observations"].copy()
    if name=="Direct":
        proof = read(directory/"replacement.json")["changedUpstream"]
        previous = expected.pop("changedUpstream")
        for field in ("initialCandidate","recordedRun","specId","beforeCellCount","afterCellCount","rejection"):
            require(proof[field]==previous[field], "wiring control changed "+field)
    require(json.loads(json.dumps(actual))==expected, "different measurements "+name)
    return dict(runId=raw["runId"],status=result["status"],matched=True)


def review_static(archive, selection, work):
    if "static.json" not in archive.namelist():
        return
    rows=json.loads(archive.read("static.json"))["cases"]
    selected=selection or list(rows)
    directory=zipfile.Path(archive,"static/")
    results={}
    for name in selected:
        if name in NATIVE:
            continue
        require(name in STATIC and name in rows,"unknown static case "+name)
        build=read(directory/(name+".build.json"))
        source=directory/(name+(".logic.json" if name in LOGIC_ONLY else ".rsbp"))
        observed=static_result(name,build,source)
        require(rows[name]["status"]==build["status"],"changed compilation result "+name)
        for key,value in observed.items():
            require(json.loads(json.dumps(value))==rows[name][key],f"{name} changed {key}")
        results[name]=dict(status=build["status"],matched=True)
    if results:
        write(work/"static-review.json",results)
        print(f"Confirmed {len(results)} static cases from saved diagnostics and IR")


def review(args):
    home, work = args.bundle.resolve(), args.work.resolve()
    work.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(args.archive) as archive:
        evidence = json.loads(archive.read("records.json"))
        if args.only and any(n in STATIC for n in args.only):
            require("static.json" in archive.namelist(),"no static results archived")
        review_static(archive,args.only,work)
        names = [n for n in args.only if n in NATIVE] if args.only else list(evidence["runs"])
        if not names:
            return
        for name in names:
            require(name in NATIVE and name in evidence["runs"], "unknown observation "+name)
            directory = work/name
            directory.mkdir(exist_ok=True)
            for file in FILES:
                with archive.open(name+"/"+file) as original, (directory/file).open("wb") as local:
                    shutil.copyfileobj(original,local)
    cmd = [java_executable(args.java),"-Dfile.encoding=UTF-8","-cp",str(home/"tools/lib/*")]
    env = dict(os.environ, RSL_HOME=str(home), RSL_LIBRARY=str(home/"library"),
               RSL_STATE_HOME=str(work/"state"), RSL_JOBS=str(work/"state/jobs"))
    subprocess.run(cmd+[HERE/"checks/Rejudge.java",*(work/n for n in names)],env=env,cwd=work,check=True)
    if "Direct" in names:
        direct = work/"Direct"
        profile = home/"examples/logic/profiles/lab-fabric.json"
        shutil.copy2(profile,direct/"profile.json")
        subprocess.run(cmd+[HERE/"checks/Replacement.java",profile,HERE/"checks/switch.rsl",
                            direct/"replacement.json",direct],env=env,cwd=work,check=True)
    summary = {n:verify(n,work/n,evidence["runs"][n]) for n in names}
    write(work/"review.json",summary)
    print(f"Confirmed {len(summary)} recorded runs with {home}")


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    commands=parser.add_subparsers(dest="operation",required=True)
    pack=commands.add_parser("create")
    pack.add_argument("records",type=Path)
    pack.add_argument("archive",type=Path)
    repeat=commands.add_parser("verify")
    repeat.add_argument("bundle",type=Path)
    repeat.add_argument("work",type=Path)
    repeat.add_argument("--archive",type=Path,default=HERE/"records.zip")
    repeat.add_argument("--only",nargs="+",choices=list(NATIVE)+list(STATIC))
    repeat.add_argument("--java",type=Path)
    args=parser.parse_args()
    if args.operation=="create":
        create(args.records,args.archive)
    else:
        review(args)


if __name__=="__main__":
    main()
