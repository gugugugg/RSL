"""Compare the exported Windows evidence with two independent runs in the Linux guest."""
import argparse, base64, io, json, re, tarfile, zipfile
import xml.etree.ElementTree as ET
from pathlib import Path

def load(b):
    return json.loads(b.decode("utf-8-sig"))

def trace(row):
    out = []
    for event in row["events"]:
        e = dict(event)
        if "nativeTime" in e:
            assert {"seq", "gt", "phase"} <= e.keys(), e
            e["nativeTime"] -= row["nativeT0"]
        out.append(e)
    return out

def check(folder, archive, output, reference, allow_metadata):
    text = re.sub(r"\x1b\[[0-9;]*m", "", (folder/"serial.log").read_text("utf8", errors="replace").replace("\r", ""))
    assert "RSL_GUEST_BOOT" in text and "RSL_GUEST_PASS" in text and "RSL_GUEST_FAILURE" not in text
    assert text.split("NETWORK\n",1)[1].split("\nMOUNTS",1)[0].strip() == "lo"
    mounts = text.split("\nMOUNTS\n",1)[1].split("\nEND_MOUNTS",1)[0].strip().splitlines()
    assert {line.split()[2] for line in mounts} <= {"rootfs","proc","sysfs","devtmpfs","devpts"}
    head, data = text.split("RSL_PORTABLE_EVIDENCE_BEGIN\n",1)
    data, tail = data.split("RSL_PORTABLE_EVIDENCE_END\n",1)
    payload = base64.b64decode("".join(data.split()),validate=True)
    output.mkdir(parents=True,exist_ok=True)
    (output/"serial.txt").write_text(head+"RSL_PORTABLE_EVIDENCE_SEPARATE\n"+tail,encoding="utf8")
    (output/"launch.txt").write_bytes((folder/"launch.txt").read_bytes())
    with tarfile.open(fileobj=io.BytesIO(payload),mode="r:gz") as bundle:
        files = {item.name:bundle.extractfile(item).read() for item in bundle if item.isfile()}
    for name,contents in files.items():
        place = (output/name).resolve()
        assert place.is_relative_to(output.resolve())
        place.parent.mkdir(parents=True,exist_ok=True)
        place.write_bytes(contents)
    old = load(files["old.json"])
    run = old["runId"]
    if reference:
        assert run == reference
    with zipfile.ZipFile(archive) as z:
        meta = load(z.read("bundle.json"))
        prior = load(z.read("out/runs/"+run+"/report.json"))
        source = load(z.read("out/runs/"+run+"/observations.json"))
    imported, built, diff = [load(files[key+".json"]) for key in ("import","compile","diff")]
    assert not imported["missingDependencies"] and not imported["missingFiles"]
    assert built["status"]=="STATIC_OK" and diff["physicalChanges"]==[]
    if diff["changes"]:
        assert allow_metadata and all(e["kind"]=="metadata" for e in diff["changes"]), "metadata change" 
    for k in ("specId","designId","candidateId","profileId"):
        assert imported[k]==meta[k]==prior[k]==old[k]==source[k],k
        if k!="candidateId":assert built[k]==meta[k],k
    for k in ("checks","observedEdges","status","assertions","runId","planId","advancedGt"):
        assert old[k]==prior[k],k
    assert old["status"]=="PASS" and old["complete"] and old["assertions"]>0
    result = {"archive":archive.name,"referenceRun":run,"entry":meta["entry"],
              "specId":old["specId"],"candidateId":old["candidateId"],"profileId":old["profileId"],
              "designId":old["designId"],"guest":head.split("RSL_GUEST_BOOT\n")[1].splitlines()[0],
              "adapters":["lo"],"mounts":mounts,"recompiledCells":built["cells"],
              "recompiledCandidateId":built["candidateId"],"physicalChanges":diff["physicalChanges"],"metadataDifferences":len(diff["changes"]),
              "oldVerdict":old["status"],"runs":[]}
    seen={run}
    for by in ("by-spec","by-run"):
        assert "RSL_START "+by in head and "RSL_END "+by in head
        now=load(files[by+".json"])
        rid=now["runId"]
        assert rid not in seen
        seen.add(rid)
        path=f"{by}/{rid}/"
        execution, raw, saved = [load(files[path+k+".json"]) for k in ("execution","observations","report")]
        assert rid == saved["runId"] == execution["runId"] == raw["runId"]
        assert execution["mode"]=="execute" and execution["minecraft"]==source["minecraft"]
        assert raw["profileCheck"]["status"]=="COMPATIBLE"
        for key in ("candidateId","specId","planId","designId","profileId","advancedGt"):
            assert now[key]==old[key]==raw[key]==saved[key],(by,key)
        for key in ("checks","observedEdges","status","assertions","complete","mapping","unexecuted"):
            assert now[key]==old[key]==saved[key],(by,key)
        xml=ET.fromstring(files[path+"gametest.xml"])
        assert not list(xml.iter("failure")) and not list(xml.iter("error"))
        assert any(e.get("name","").startswith("rsl_probe:") for e in xml.iter("testcase"))
        trials=[]
        for ref,trial in zip(source["trials"],raw["trials"],strict=True):
            for key in ("id","warmup","duration","samples","feedback","skipped","complete"):
                assert ref[key]==trial[key],(by,key)
            assert trace(ref)==trace(trial),(by,"event sequence")
            trials.append({"id":trial["id"],"samples":len(trial["samples"]),"events":len(trial["events"]),
                           "nativeT0":trial["nativeT0"],"referenceT0":ref["nativeT0"]})
        result["runs"].append({"selector":by,"runId":rid,"status":now["status"],"assertions":now["assertions"],
            "edges":now["observedEdges"],"advancedGt":raw["advancedGt"],"trials":trials,
            "gameTest":path+"gametest.xml","sameSamples":True,"sameRelativeEvents":True})
    result["status"]="PASS"
    (output/"verification.json").write_text(json.dumps(result,ensure_ascii=False,indent=2)+"\n","utf8")
    print(meta["entry"],result["status"],[r["runId"] for r in result["runs"]])

if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("folder",type=Path)
    parser.add_argument("project",type=Path)
    parser.add_argument("output",type=Path)
    parser.add_argument("--run")
    parser.add_argument("--allow-metadata",action="store_true",help="Development comparisons across compiler builds only")
    args=parser.parse_args()
    check(args.folder,args.project,args.output,args.run,args.allow_metadata)
