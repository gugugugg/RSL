"""Collect checked release observations without copying game profiles, session files or unrelated saves."""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import sys
import zipfile
from suite import CASES

HERE=Path(__file__).resolve().parent
ROOT=HERE.parents[2]
FILES={
    "connections":"assist competition connections events shared tuning",
    "interrupt":"recovery",
    "reconnect":"recovery",
    "restore":"recovery",
    "yard":"worksite plans site-audit",
    "spill":"worksite",
    "spill-live":"worksite",
    "freight":"worksite",
    "portal":"arrival revised wrong-pair",
    "circuits":"adder-installed adder-preview circuits counter-installed counter-preview handoff loaded-mods",
}
SENSITIVE={"sessionid","access_token","refreshtoken","accesstoken","refresh_token","credentials","grantfile"}

def load(f):
    return json.loads(f.read_text(encoding="utf-8-sig"))

def scrub(value):
    if isinstance(value,dict):
        if any(k.lower() in SENSITIVE for k in value):
            raise ValueError("Unexpected session or credential in test output")
        return {k:scrub(v) for k,v in value.items()}
    if isinstance(value,list):
        return list(map(scrub,value))
    if isinstance(value,str):
        value=value.replace(str(ROOT),".").replace(ROOT.as_posix(),".")
        if re.search(r'(?i)[a-z]:[\\/]users[\\/]',value):
            raise ValueError("Unexpected user path in game data")
    return value

def save(dest,value):
    dest.parent.mkdir(parents=True,exist_ok=True)
    dest.write_text(json.dumps(scrub(value),ensure_ascii=False,indent=2)+"\n",encoding="utf8")

def checked_zip(path):
    with zipfile.ZipFile(path) as z:
        assert not z.testzip()
        assert path.stem+"/level.dat" in z.namelist()
        for entry in z.namelist():
            assert entry.startswith(path.stem+"/") and ".." not in Path(entry).parts
            assert not set(entry.split("/")) & {"bridge","sessions","playerdata","players","config","logs"}
            if path.stem=="Vanilla-circuits":
                assert "/rsl/" not in entry and "/datapacks/" not in entry
            if entry.endswith(".json"):
                scrub(json.loads(z.read(entry)))

def ledger(folder):
    """Keep the actual persisted rows, including intents that did not yet settle on that launch."""
    root=folder/"world/rsl/build"
    deployments={}
    for path in sorted(root.glob("*/plan.json")):
        plan=load(path)
        key=path.parent.name
        assert key==plan["placementId"]==plan["deploymentId"]
        rows=[]
        for file in sorted((path.parent/"ledger").glob("*.json")):
            record=load(file)
            assert record["deploymentId"]==key and record["candidateId"]==plan["design"]["candidateId"]
            assert record["sequence"]==int(file.stem)
            rows.append(record)
        deployments[key]={"plan":plan,"rows":rows}
    assert deployments,folder
    return deployments

def loaded_release(directory,kit):
    command=load(directory/"commands.json")[-1]
    files=next(arg for arg in command if arg.startswith("-Dfabric.addMods=")).split("=",1)[1]
    paths=[Path(f) for f in files.split(os.pathsep)]
    mod=next((kit/"mods").glob("rsl-fabric-*.jar"))
    assert paths[0].samefile(mod)
    return [p.name for p in paths]

HANDOFF_CASES=("yard","freight","connections","interrupt","reconnect","restore","circuits","vanilla")

def main():
    p=argparse.ArgumentParser()
    p.add_argument("--suite",type=Path,required=True)
    mode=p.add_mutually_exclusive_group(required=True)
    mode.add_argument("--client",type=Path,help="Full suite plus client run containing results/probe and game/mods")
    mode.add_argument("--handoff-only",action="store_true",help="Only the eight A07 and A08 server cases, without a graphical client")
    p.add_argument("--reference",type=Path,help="Compare an isolated kit against the release ZIP")
    p.add_argument("--out",type=Path,required=True,help="New evidence directory")
    args=p.parse_args()
    suite=args.suite.resolve()
    report=load(suite/"suite.json")
    kit=Path(report["kit"])
    manifest=load(kit/"manifest.json")
    rows=report["results"]
    expected=HANDOFF_CASES if args.handoff_only else CASES
    assert set(expected)==set(rows) and all(r["state"]=="PASS" for r in rows.values())
    assert all("--overlay" not in r["command"] for r in rows.values())
    mod=next((kit/"mods").glob("rsl-fabric-*.jar")).name
    package={"mod":mod,"bytes":(kit/"mods"/mod).stat().st_size}
    if args.reference:
        files=sorted(p.relative_to(kit).as_posix() for p in kit.rglob("*") if p.is_file())
        prefix="RSL-"+manifest["version"]+"-"+manifest["build"]+"/"
        with zipfile.ZipFile(args.reference) as archive:
            assert [prefix+name for name in files]==sorted(f.filename for f in archive.infolist() if not f.is_dir())
            for name in files:
                assert (kit/name).read_bytes()==archive.read(prefix+name),name
        package.update(reference=args.reference.name,filesCompared=len(files))
    servers={case:loaded_release(suite/case,kit) for case in FILES if case in rows}
    if args.client:
        assert (kit/"mods"/mod).read_bytes()==(args.client/"game/mods"/mod).read_bytes()
        for phase in ("warm","original","copy","changed"):
            servers["modded/"+phase]=loaded_release(suite/"modded"/phase,kit)
    out=args.out.resolve()
    out.mkdir(parents=True)
    for case,names in FILES.items():
        if case not in rows:
            continue
        for name in names.split()+["execution"]:
            filename=name+".json"
            save(out/case/filename,load(suite/case/"result"/filename))
        if case!="circuits":
            save(out/case/"ledger.json",ledger(suite/case))
    if args.client:
        for case in ("portal-view","freight-view"):
            trial=load(suite/case/"retest.json")
            assert trial["status"]=="PASS"
            save(out/case/"retest.json",trial)
        records=load(suite/"modded/modded.json")
        for phase,record in records.items():
            folder=suite/"modded"/phase/"result"
            assert record==load(folder/"retained.json")
            assert record["profileId"]==load(folder/"profile.json")["profileId"]
            save(out/"modded"/phase/"registry.json",load(folder/"registry.json"))
        save(out/"modded/modded.json",records)
        shutil.copyfile(suite/"modded/Bench.rsbp",out/"modded/Bench.rsbp")
        choices=load(suite/"choices/choices.json")
        yard=load(suite/"yard/result/worksite.json")
        assert [r["candidateId"] for r in choices["routes"]]==[r["plan"]["candidateId"] for r in yard["choices"]["variants"]]
        save(out/"choices/choices.json",choices)
        for cable in ("CableA","CableB"):
            shutil.copyfile(suite/"choices"/(cable+".rsbp"),out/"choices"/(cable+".rsbp"))
    for file in ("on","PulseRack","reopen"):
        bp=suite/"yard"/"config/rsl"/(file+".rsbp")
        if bp.is_file():
            shutil.copyfile(bp,out/"yard"/bp.name)
    for folder, name in (("freight","Pair"),("freight","crew"),("freight","mixed"),("portal","Relay")):
        if folder not in rows:
            continue
        bp=suite/folder/"config/rsl"/(name+".rsbp")
        shutil.copyfile(bp,out/folder/bp.name)
    for name in ("summary","handoff","before","after","initial-installed-states","interactions"):
        file=name+".json"
        save(out/"vanilla"/file,load(suite/"vanilla"/file))
    for name in ("RSL-construction.zip","Vanilla-circuits.zip","waveform.tsv"):
        src=suite/"vanilla"/name
        if name.endswith(".zip"):
            checked_zip(src)
        shutil.copyfile(src,out/"vanilla"/name)
    client_record={"status":"NOT_RUN"}
    if args.client:
        client=args.client/"results/probe"
        review=load(client/"placement-review.json")
        assert review["status"]=="PASS"
        assert review["deploymentId"]==load(client/"deployment.json")["deploymentId"]
        assert [r["candidateId"] for r in choices["routes"]]==[r["candidateId"] for r in review["routes"]]
        assert review["outline"]["candidateId"]==records["original"]["installed"]["candidateId"]
        assert review["blocked"]["status"]=="MISSING_DEPENDENCIES" and review["preserved"]["block"]=="minecraft:emerald_block"
        assert (args.client/"game/config/rsl/omitted.rsbp").read_bytes()==(suite/"modded/Bench.rsbp").read_bytes()
        other=load(client/"cross-dimension.json")
        assert [r["dimension"] for r in other["observations"]]==["minecraft:the_nether","minecraft:overworld"]
        assert len({r["deploymentId"] for r in other["observations"]})==1
        save(out/"projection/cross-dimension.json",other)
        save(out/"projection/placement-review.json",review)
        save(out/"projection/deployment.json",load(client/"deployment.json"))
        for shot in sorted(client.glob("*.png")):
            shutil.copyfile(shot,out/"projection"/shot.name)
        client_record={"status":review["status"],"matchesRelease":True,"deployment":review["deploymentId"]}
    save(out/"index.json",{
        "release":"RSL-"+manifest["version"]+"-"+manifest["build"],"semanticRevision":manifest["semanticRevision"],
        "minecraft":load(suite/"vanilla/summary.json")["minecraft"],"serverMods":servers,
        "suite":{k:{"status":r["state"],"seconds":r["seconds"]} for k,r in rows.items()},
        "package":package,"client":client_record,
        "actors":{"client":"Fabric Client GameTest" if args.client else None,"connections":"Netty EmbeddedChannel PLAY",
                  "server":"GameTest ServerPlayer","vanilla":"GameTest Survival UseItemOn","humanPlayers":0}})
    print("collected",out)

if __name__=="__main__":
    sys.stdout.reconfigure(encoding="utf8",errors="replace")
    main()

