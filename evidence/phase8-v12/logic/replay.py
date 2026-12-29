"""Compile fresh RSL sources and check the physical IR and the installed game's observations."""
from pathlib import Path
import argparse
import json
import os
import shutil
import subprocess
import sys


HERE = Path(__file__).resolve().parent
sys.path.insert(0,str(HERE/"checks"))
from cases import CASES, GATES
STATIC = {
    "Shell": "PRIVATE", "Unwrap": "PRIVATE", "Window": None, "Escalation": "READONLY",
    "Corner": None, "Touch": "WIRE_SHORT", "DockOnly": None, "MultiDriver": "MULTI_DRIVER",
    "WrappedFeedback": "LOGIC_CYCLE", "UnknownFeedback": "LOGIC_DEPENDENCY_UNKNOWN",
    "BesideState": "LOGIC_CYCLE", "HiddenByChoice": "LOGIC_CYCLE", "ThroughState": None,
    "Manual": None, "Held": "MULTI_DRIVER", "Registered": None, "Substitute": None,
    "Weaken": "IMPL_BEHAVIOR", "Parameters": None, "Narrower": "IMPL_PULSE",
    "ContactChange": "IMPL_CONTACT", "ExtraStart": "IMPL_STARTUP", "Slower": "IMPL_TIMING",
    "ExtraCondition": "IMPL_ENVIRONMENT", "MixedTemplate": None, "MixedWire": None,
    "Unmapped": "TYPE_MISMATCH", "RoutedOrder": None, "DoubleBit": "MULTI_DRIVER",
    "PretendArbiter": "MULTI_DRIVER", "SamePlug": None, "WrongPlug": "IMPL_CONTACT",
    "ReducedRange": "IMPL_PARAMETER", "EqualRange": None,
}
STATIC.update({key: value[0] for key,value in CASES.items()})
LOGIC_ONLY = {"ThroughState", "Manual", "RoutedOrder"}
NATIVE = {
    "Truth": "PASS", "Miswired": "ERROR", "CounterTiming": "PASS", "TightSetup": "FAIL", "TwinSteps": "PASS",
    "Store2": "PASS", "Store3": "PASS", "Compute": "PASS", "Spare": "PASS",
    "Propagate": "PASS", "BootCycle": "PASS", "BinaryHigh": "PASS", "PowerLoss": "FAIL",
    "External": "PASS", "WrongBody": "FAIL", "Squeeze": "ERROR", "Delivery": "PASS", "Cutoff": "PASS",
    "Cable": "PASS", "Train": "PASS", "Glitch": "FAIL", "TwoPaths": "PASS", "Skew": "FAIL",
    "Direct": "PASS", "Blocked": "FAIL", "Limits": "PASS", "Repeated": "FAIL", "Distortion": "FAIL",
    "Cold": "PASS", "Reload": "PASS", "Feedback": "PASS", "DigitalContrast": "PASS",
}
SUITES = {
    "adder": ("Truth", "Miswired"),
    "counter": ("CounterTiming", "TightSetup"),
    "state": ("TwinSteps", "Store2", "Store3"),
    "logic": ("Compute", "Spare", "WrongBody"),
    "protocol": ("Propagate", "BootCycle", "BinaryHigh", "PowerLoss", "Squeeze", "Train"),
    "connectors": ("External", "Cutoff", "Cable"),
    "media": ("Delivery",),
    "adverse": ("Glitch", "TwoPaths", "Skew", "Direct", "Blocked", "Limits", "Repeated", "Distortion", "DigitalContrast"),
    "startup": ("Cold", "Reload", "Feedback"),
    "contracts": tuple(CASES),
}
SUITES["A03"] = SUITES["adder"] + SUITES["counter"] + SUITES["state"] + SUITES["logic"]


def require(condition, detail):
    if not condition:
        raise ValueError(detail)


def read(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def write(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def bundle_info(home):
    manifest=home/"manifest.json"
    contents=read(manifest) if manifest.is_file() else {}
    return dict(name=home.name, **{key:contents[key] for key in ("build","version","minecraft","semanticRevision") if key in contents})


def game_signals(samples):
    timeline = [(s["gt"], s["phase"], s["values"]) for s in samples]
    require(timeline and timeline[0][1] == "pre" and timeline[-1][1] == "post", "incomplete trial")
    start = timeline[0][0]
    for i, (tick, phase, _) in enumerate(timeline):
        require((tick, phase) == (start+i//2, "post" if i%2 else "pre"), f"missing sample at {tick}")
    return timeline


def truth(trials):
    found = []
    for trial in trials:
        samples = game_signals(trial["samples"])
        rows = [(t, levels) for t, phase, levels in samples if t >= 0 and phase == "post"]
        require(len(rows) >= 45, "truth window")
        a, b = (int(rows[0][1][p] > 0) for p in ("a", "b"))
        for tick, levels in rows:
            require((levels["a"] > 0, levels["b"] > 0) == (a, b), f"unstable input {tick}")
            if tick >= 40:
                require((levels["sum"] > 0, levels["carry"] > 0) == (a ^ b, a & b), f"wrong sum {tick}")
        found.append(dict(trial=trial["id"], a=a, b=b, sum=a ^ b, carry=a & b, lastGt=rows[-1][0]))
    require(sorted((v["a"], v["b"]) for v in found) == [(0, 0), (0, 1), (1, 0), (1, 1)], "actual inputs")
    return found


def counter(trial):
    timeline = game_signals(trial["samples"])
    count = lambda levels: sum((levels[f"count[{k}]"] > 0) << k for k in range(4))
    rises = [i for i in range(1, len(timeline)) if timeline[i - 1][2]["clk"] == 0 < timeline[i][2]["clk"]]
    windows, bits = [], []
    transitions, receivers = [], []
    expected = 0
    setup = None
    for i, start in enumerate(rises):
        t, phase, sample = timeline[start]
        old = expected
        expected = 0 if sample["reset"] else (expected + 1) % 16
        stop = rises[i + 1] if i + 1 < len(rises) else len(timeline)
        valid = start + 16
        require(valid < stop and timeline[valid][:2] == (t + 8, phase), f"missing valid window {t}")
        for j in range(valid, stop):
            require(count(timeline[j][2]) == expected, f"counter {timeline[j][:2]}")
        windows.append(dict(riseGt=t, phase=phase, reset=sample["reset"] > 0, old=old,
                            count=expected, validGt=t + 8, lastGt=timeline[stop - 1][0]))
        if (old, expected) == (7, 8):
            for gt, p, item in timeline[start:stop]:
                bits.append(dict(gt=gt, phase=p, levels=[item[f"count[{k}]"] for k in range(4)],
                                 value=count(item), inWindow=(gt, p == "post") >= (t + 8, phase == "post")))
            observed = count(timeline[start + 12][2])
            require(observed != expected, "the setup counterexample was not observed")
            setup = dict(sampleGt=t + 8, setupGt=2, requiredFromGt=t + 6, observed=observed,
                         required=expected, status="FAIL", criterion="stable before the next stage samples")
            word = count(timeline[valid-2][2])
            require(word==old, "old word missing at start of carry")
            for event in trial.get("events", []):
                if event.get("kind")!="power" or event.get("gt")!=t+8:
                    continue
                names = [event.get("port")]+(event.get("contactAliases") or [])
                pin = next((n for n in names if n and n.startswith("count[")),None)
                if pin is None:
                    continue
                lane = int(pin[6:-1])
                require(bool(word & 1<<lane)==(event["before"]>0),"contradictory carry event "+pin)
                word = word | (1<<lane) if event["after"]>0 else word & ~(1<<lane)
                transitions.append(dict(gt=t+8,phase=event["phase"],seq=event["seq"],pin=pin,
                                        before=event["before"],after=event["after"],word=word))
            require(word==8 and {event["pin"] for event in transitions}=={f"count[{i}]" for i in range(4)},
                    "missing carry transition")
            for sample in (valid,valid+4):
                values=[count(row[2]) for row in timeline[sample-4:sample+1]]
                receivers.append(dict(sampleGt=timeline[sample][0],phase=timeline[sample][1],setupGt=2,
                                      words=values,status="PASS" if values==[8]*5 else "FAIL"))
            require([row["status"] for row in receivers]==["FAIL","PASS"],"receiver setup against measured words")
    require(any(r["old"] == 15 and not r["reset"] and r["count"] == 0 for r in windows), "no wrap")
    require(any(r["old"] and r["reset"] and r["count"] == 0 for r in windows), "no synchronous reset")
    require(windows[-1]["lastGt"] - windows[-1]["validGt"] >= 22, "no sustained hold")
    require(set(range(16)).issubset(v["count"] for v in windows) and setup is not None, "count coverage")
    return dict(windows=windows, carry=bits, carryEvents=transitions, receivers=receivers, downstreamSetup=setup)


def receiver_source():
    source = (HERE.parent / "timing/checks/register.rsl").read_text(encoding="utf8")
    # Reuse the two real clock branches, data line and stimuli of the offset control.
    for old, new in (("(14,0,-65)", "(14,0,-98)"), ("(-30,0,-32)", "(-35,0,-37)"),
                     ("setup = 180gt", "setup = 320gt"), ("minPeriod = 260gt", "minPeriod = 338gt"),
                     ("wait 240gt", "wait 300gt"), ("testbench Arrival", "testbench TightSetup")):
        require(source.count(old)==1, "changed offset source at " + old)
        source = source.replace(old, new)
    return source


def receiver_readback(trial, report):
    rules = [r for r in report["obligations"] if r.get("scope")=="ACCEPTANCE"]
    links = [r for r in rules if r.get("operation")=="connection"]
    require(len(links)==3 and all(r["status"]=="PASS" for r in links), "missing clock or data route")
    clocks = {r["clock"]:r for r in rules if r.get("operation")=="timing"}
    take = clocks["take.beat"]
    require(clocks["send.beat"]["status"]=="PASS" and take["status"]=="FAIL", "wrong clock responsibility")
    window = take["windowGt"]
    require(window["setup"]==320 and window["minPeriod"]==338, "changed capture requirement")
    cycle = take["trials"][0]["cycles"][1]
    path = cycle["cascades"][0]
    require(path["domain"]=="COMMON_SOURCE" and path["source"]=="send.y"
            and path["destination"]=="take.x", "different clock domains or data path")
    rows = trial["samples"]
    game_signals(rows)
    def rises(name):
        return [i for i in range(1,len(rows)) if rows[i]["gt"]>=0
                and not rows[i-1]["contacts"][name] and rows[i]["contacts"][name]]
    def at(i):
        return {k:rows[i][k] for k in ("gt","phase")}
    launches, captures = rises("send.beat"), rises("take.beat")
    require(len(launches)==len(captures)==2, "unexpected clock sequence")
    sent, = rises("send.y")
    arrived, = rises("take.x")
    sampled = captures[1]
    start = sampled - 2*window["setup"]
    end = sampled + 2*window["hold"]
    last = sampled + 2*window["minPeriod"]
    require(launches[0]<sent<arrived<sampled and last<len(rows), "incomplete capture history")
    require(start<arrived and at(arrived)==path["stableFrom"] and at(start)==cycle["setupFrom"]
            and all(row["contacts"]["take.x"]>0 for row in rows[arrived:end+1]),
            "no late arrival or data changed during hold")
    require(all(row["contacts"]["take.y"]>0 for row in rows[sampled+2*window["validAfter"]:last+1])
            and all(q["status"]=="PASS" for q in report["checks"] if q.get("mode")=="instant"),
            "final output did not settle")
    failed = next(d for d in report["diagnostics"] if d.get("code")=="SETUP")
    require(failed["port"]=="take.x" and failed["responsibility"]=="candidate"
            and (failed["firstViolationGt"],failed["firstViolationPhase"])==(rows[arrived]["gt"],rows[arrived]["phase"])
            and failed["edge"]["gt"]==rows[sampled]["gt"], "wrong setup diagnosis")
    return dict(commonClock=path["launchSource"],launches=list(map(at,launches)),captures=list(map(at,captures)),
                sent=at(sent),arrival=at(arrived),requiredFrom=at(start),heldThrough=at(end),
                stableGt=(sampled-arrived)/2,setupGt=window["setup"],observedThrough=at(-1),
                finalOutput=rows[-1]["contacts"]["take.y"],diagnostic=failed["code"],port=failed["port"])


def other_trace(label, trials, report, physical, raw=None):
    levels = trials[0]["samples"][-1]["values"]
    if label=="TightSetup":
        return receiver_readback(trials[0],report)
    if label=="Spare":
        observed={}
        for gt,phase,row in game_signals(trials[0]["samples"]):
            if gt<0 or phase!="post":
                continue
            left,right,carry,total=[int(row[name]>0) for name in ("left","right","paired","solo")]
            observed[left,right]=dict(gt=gt,left=left,right=right,carry=carry,total=total)
        for (a,b),result in observed.items():
            require((a&b)==result["carry"] and (a^b)==result["total"],"renamed half adder "+str(result))
        return dict(rows=list(observed.values()))
    if label=="Feedback":
        nets=read(physical)["metadata"]["traceData"]["networks"]
        links=[(e["from"],e["to"]) for e in nets if e["kind"]=="connect"]
        require(set(links)=={("outbound.receive","inbound.send"),("inbound.receive","outbound.send")},"open ring")
        values=[(gt,phase,row["west"],row["east"]) for gt,phase,row in game_signals(trials[0]["samples"]) if gt>=0]
        require(all(min(row[2:])>0 for row in values) and levels["ignite"]==0,"feedback did not latch")
        checks=[q["status"] for q in report["obligations"] if q["operation"]=="transfer" and q["scope"]=="ACCEPTANCE"]
        require(checks==["PASS","PASS"], "feedback contracts not measured")
        return dict(links=links,start=values[0],released=next(row for row in values if row[0]==12),last=values[-1],checks=checks)
    if label=="DigitalContrast":
        require(levels["weak"]==levels["strong"]==levels["low"]==levels["high"]==3
                and levels["attenuated"]==2 and levels["amplified"]==15,
                "changed analog path in binary comparison")
        checks=[q["status"] for q in report["obligations"] if q["operation"]=="transfer" and q["scope"]=="ACCEPTANCE"]
        require(checks==["PASS","PASS"],"digital high failed")
        return dict(final=levels,checks=checks)
    if label=="Glitch":
        implementation = read(physical)["metadata"]["implementations"][0]
        require(implementation["behaviorBasis"]=="booleanEquivalence", "missing steady-state comparison")
        rows=game_signals(trials[0]["samples"])
        changes=[]
        last=None
        pins=("x","y","z","direct","altered","stored","retained")
        for gt,phase,row in rows:
            if gt<0:
                continue
            require([row[p]>0 for p in "xyz"]==[row[p]>0 for p in "uvw"],"different actual inputs")
            current=[int(row[pin]>0) for pin in pins]
            if current!=last:
                changes.append(dict(gt=gt,phase=phase,values=current))
                last=current
        falling=next(i for i,row in enumerate(changes) if i and row["values"][:5]==[0,1,1,1,0] and
                     changes[i-1]["values"][3:]==[1,1,1,1])
        return_high=next(row for row in changes[falling+1:] if row["values"][3:5]==[1,1])
        require(return_high["gt"]>changes[falling]["gt"] and changes[-1]["values"][3:]==[1,1,1,0],
                "missing extra receiver toggle")
        failures=[(item["mode"],item["evaluatedGt"]) for item in report["checks"] if item.get("status")=="FAIL"]
        require([op for op,_ in failures]==["always","instant"],"glitch did not fail both checks")
        return dict(basis=implementation["behaviorBasis"],pins=pins,changes=changes,failures=failures)
    if label=="Repeated":
        coverage=report["truthCoverage"]
        require(coverage["passed"]==2 and coverage["distinctInputs"]==3 and
                coverage["missing"]==["10","11"] and not coverage["complete"],"incorrect counts")
        require([row["input"] for row in coverage["rows"]]==["00","01","10","00"], "wrong physical stimuli")
        require(coverage["rows"][-1]["duplicateOf"]==coverage["rows"][0]["trial"],"duplicate not identified")
        changes = [(gt,phase) for gt,phase,row in game_signals(trials[2]["samples"]) if row["late"]>0]
        require(changes[0][0]==43 and any(c.get("status")=="FAIL" and c.get("evaluatedGt")==43
                for c in report["checks"]), "missing hold failure at gt43")
        return dict(firstRise=changes[0], coverage=coverage)
    if label=="Distortion":
        require(levels["weak"]==levels["strong"]==3 and levels["attenuated"]==2 and levels["amplified"]==15,
                "wrong input or attenuation")
        require(sum(c.get("code")=="TRANSFER_VALUE" for c in report["diagnostics"])>=2,"both conversions must fail")
        return dict(final=levels,reasons=[item["code"] for item in report["diagnostics"]])
    if label=="Direct":
        readback=[(s["start"]>0,s["finish"]>0) for gt,phase,s in game_signals(trials[0]["samples"])
                  if gt>=0 and phase=="post"]
        require((True,True) in readback and readback[-1]==(False,False),"plain link")
        nets=[(n["from"],n["to"]) for n in read(physical)["metadata"]["traceData"]["networks"]
              if n["kind"]=="connect"]
        require(nets==[("emitter.out","detector.inp")],"direct link changed")
        return dict(links=nets,high=True,low=True)
    if label=="Blocked":
        failure=next(d for d in report["diagnostics"] if d.get("code")=="TRANSFER_TIMEOUT")
        locked=any(c["block"]=="minecraft:redstone_block" and c["pos"]=={"x":1,"y":1,"z":1}
                   for c in read(physical)["cells"])
        require(locked, "hopper not powered")
        intervals=trials[0]["contactEvidence"][0]["intervals"]
        require(all(cell["loaded"] for step in intervals for cell in step["cells"]), "unobserved barrel")
        require(all(not step["cells"][1]["stacks"] for step in intervals), "cargo actually arrived")
        departure=next(step for prev,step in zip(intervals,intervals[1:])
                       if prev["cells"][0]["stacks"] and not step["cells"][0]["stacks"])
        require((failure["gt"],failure["phase"])==(departure["gt"]+36,departure["phase"])
                and intervals[-1]["throughGt"]>=failure["gt"], "wrong deadline for undelivered cargo")
        return dict(lockedHopper=[1,1,0],neverArrived=True,diagnostic=failure["code"],failureGt=failure["gt"],
                    observedThrough=intervals[-1]["throughGt"])
    if label=="TwoPaths":
        paths={q["protocol"]["path"]:q["trials"][0]["observations"] for q in report["obligations"]
               if q["operation"]=="transfer" and q["status"]=="PASS"}
        require(set(paths)=={"sampled","combinational"} and len(paths["sampled"])==2,"two obligations required")
        return paths
    if label=="Skew":
        failed=next(d for d in report["diagnostics"] if d.get("code")=="BUS_SKEW")
        rises=[next((gt,phase) for gt,phase,s in game_signals(trials[0]["samples"]) if s[f"receive[{i}]"]>0)
               for i in range(2)]
        require(rises[1][0]-rises[0][0]>2 and "receive[1]" in failed["message"],"slowest lane")
        require(all(c["status"]=="PASS" for c in report["checks"] if c.get("mode")=="instant"),"final data not stable")
        return dict(rises=rises,allowedSkewGt=2,diagnostic=failed["message"])
    if label=="Limits":
        proofs={rule["protocol"]["sources"][0]:rule["trials"][0]["observations"] for rule in report["obligations"]
                if rule["operation"]=="transfer" and rule["status"]=="PASS"}
        require(len(proofs)==6,"missing port-specific checks")
        for pin,n in (("small",5),("large",27)):
            require(any(row.get("minSlots")==n for row in proofs[pin]),"container size")
        for pin,n in (("narrow",2),("wide",4)):
            require(proofs[pin][-1]["clearCells"]==n,"clearance")
        return proofs
    if label=="Cold":
        timing=next(q for q in report["obligations"] if q["operation"]=="timing" and q.get("initialState"))
        initial=timing["initialState"]["trials"][0]["observations"][0]
        require(initial["unassisted"] and initial["observed"]=={"retained":True},"power-on before any input")
        require(all(row["gt"]>=0 for row in trials[0]["driveReadbacks"]),"operator assisted startup")
        timeline=game_signals(trials[0]["samples"])
        edges=[i for i in range(1,len(timeline)) if timeline[i-1][2]["ck"]==0<timeline[i][2]["ck"]]
        states=[timeline[i+48][2]["retained"]>0 for i in edges]
        require(states==[False,True] and timeline[edges[-1]][2]["reset"]>0,"synchronous reset")
        require(any(c["block"]=="minecraft:waxed_copper_bulb" and c["state"]["lit"]=="true"
                    for c in read(physical)["cells"]),"nonzero initial state not installed")
        return dict(initial=initial,afterEdges=states,clockGt=[timeline[i][0] for i in edges])
    if label=="Reload":
        commands=raw["chunkCommands"]
        require([row.get("effectiveLoaded") for row in commands]==[False,True],"no actual unload and reload")
        timeline=game_signals(trials[0]["samples"])
        before,after=[row["effectiveGt"] for row in commands]
        held=next(row for gt,p,row in timeline if gt>=after+2 and p=="pre" and "stored" in row)
        require(next(s for gt,p,s in timeline if gt==0 and p=="pre")["stored"]>0 and held["stored"]==0 and
                levels["stored"]>0,"state not retained or toggled")
        return dict(initial=True,unloadGt=before,reloadGt=after,afterReload=held["stored"],final=levels["stored"])
    if label == "Compute":
        observed = {}
        for gt, phase, row in game_signals(trials[0]["samples"]):
            if gt < 0 or phase != "post":
                continue
            def number(name, width):
                return sum((row[f"{name}[{i}]"] > 0) << i for i in range(width))
            a, b, selected = number("red", 2), number("blue", 2), row["choose"] > 0
            observed[a, b, selected] = dict(gt=gt, red=a, blue=b, choose=selected, result=number("result", 3),
                                             greater=row["greater"] > 0, low=row["low"] > 0)
        require(set(observed) == {(2,1,True),(3,3,False)}, "missing arithmetic input")
        for (a,b,selected), sample in observed.items():
            require(sample["result"] == a+b and sample["greater"] == (a>b) and
                    sample["low"] == bool(((a+b) if selected else b)&1), "wrong arithmetic output")
        return dict(rows=list(observed.values()))
    if label == "Train":
        results = {}
        for rule in report["obligations"]:
            if rule["operation"] != "transfer":
                continue
            medium = rule["protocol"]["medium"]
            observations = rule["trials"][0]["observations"]
            require([r["edge"] for r in observations] == ["rising", "falling", "rising", "falling"], "unpaired edges")
            require(observations[0]["arrival"]["gt"] > observations[1]["launch"]["gt"], "no in-flight edges")
            results[medium] = observations
        require(set(results) == {"PULSE","CLOCK"}, "missing clock or pulse")
        return results
    if label == "Cable":
        values = {}
        for row in trials[0]["samples"]:
            if row["phase"] != "post" or row["gt"] < 0:
                continue
            sample = row["values"]
            def read_word(name):
                return sum((sample[f"{name}[{i}]"] > 0) << i for i in range(3))
            values[read_word("word")] = read_word("received")
        require(values == {1:1, 6:6, 3:3, 0:0}, "wire order "+str(values))
        links = read(physical)["metadata"]["traceData"]["networks"]
        order = {(r["from"],r["to"]) for r in links if r["kind"] == "connect"}
        require(order == {(f"jack.pins[{2-i}]", f"display.wireIn[{i}]") for i in range(3)}, "mapping")
        return dict(order=sorted(order), words=values)
    if label == "Cutoff":
        turns = {}
        for row in trials[0]["samples"]:
            if row["phase"] == "post" and row["gt"] >= 0:
                sample = row["values"]
                turns[sample["sensor"]] = sample["flag"] > 0
        require(turns == {7: False, 8: True, 12: True, 0: False}, "threshold response "+str(turns))
        instance = read(physical)["metadata"]["connectorInstances"][0]
        require(instance["contracts"][0]["threshold"] == 8, "threshold parameter lost")
        require(any(r.get("operation") == "transfer" and r["path"] == instance["instance"] and r["status"] == "PASS"
                    for r in report["obligations"]), "threshold not measured")
        return dict(connector=instance["entry"], threshold=8, actual=turns)
    if label == "Delivery":
        media = {}
        for claim in report["obligations"]:
            if claim["operation"] != "connection" or "receiverProof" not in claim:
                continue
            proof = claim["receiverProof"]
            require(proof["status"] == "PASS", str(proof))
            medium = claim["protocol"]["medium"]
            media[medium] = proof["trials"][0]["observations"]
        require(set(media) == {"ITEM", "FLUID", "MECHANICAL", "ENTITY", "SPACE"}, "incomplete contact evidence")
        require(media["ITEM"][-1]["received"] == 3 and media["ITEM"][-1]["balanced"], "missing delivery")
        require(media["MECHANICAL"][-1]["payload"] == "minecraft:copper_block", "wrong piston payload")
        require(any(x.get("type") == "minecraft:minecart" and x.get("uuid") for x in media["ENTITY"]), "lost vehicle")
        require(media["FLUID"][-1]["outletAmount"] > 0 and media["SPACE"][-1]["clearCells"] == 3, "corridor")
        return media
    if label == "WrongBody":
        require(levels["cmd"] > 0 and levels["answer"] > 0, "incorrect input to the replacement")
        require(any(d.get("code") == "LOGIC_OUTPUT" for d in report["diagnostics"]), "lost logic specification")
    if label == "Squeeze":
        require(any(d.get("code") == "PULSE_HIGH" for d in report["diagnostics"]), "missing pulse diagnosis")
    if label == "External":
        meta = read(physical)["metadata"]
        instances = meta["connectorInstances"]
        require(len(instances) == 1, "a registered connector must be instantiated once")
        connector = instances[0]
        require((connector["connectorId"], connector["version"], connector["entry"]) ==
                ("Amplify", "1.3.2", "lab.transport.Buffer"), "connector binding")
        nets = {(n["from"], n["to"]) for n in meta["traceData"]["networks"] if n["kind"] == "connect"}
        require(nets == {("emitter.out", connector["input"]), (connector["output"], "detector.inp")},
                "missing connector wiring")
        require(any(c["block"] == "minecraft:repeater" and c["owner"] == connector["instance"]
                    and c["state"]["delay"] == "2" for c in read(physical)["cells"]), "connector material")
        transfers = [x for x in report["obligations"] if x["operation"] == "transfer"]
        owners = {x["path"] for x in transfers if x["status"] == "PASS"}
        require({"emitter", "detector", connector["instance"]}.issubset(owners), "transfer evidence missing")
        return dict(connector=connector["entry"], version=connector["version"], links=sorted(nets),
                    measured=sorted(owners), final=levels)
    if label == "Miswired":
        require(levels["west"] > 0 == levels["east"] and levels["odd"] > 0 == levels["double"], "wrong swap")
        require(any(r.get("status") == "PASS" and set(r.get("ports", [])) == {"odd", "double"}
                    for r in report["checks"]), "output-only check must still pass")
        require(any(r.get("status") == "ERROR" and {"west", "east"}.intersection(r.get("ports", []))
                    for r in report["checks"]), "input check must reject 10 in place of 01")
        require(any(d.get("code") == "TEST_INPUT" for d in report["diagnostics"]), "missing stimulus diagnosis")
    if label == "PowerLoss":
        require(levels["src"] == 12 and 0 < levels["dst"] != 12, "no analog loss")
        require(any(d.get("code") == "TRANSFER_VALUE" for d in report["diagnostics"]), "missing analog verdict")
    if label == "BinaryHigh":
        require(levels["src"] and levels["dst"] and levels["src"] != levels["dst"], "digital stimulus")
    if label.startswith("Store") or label == "TwinSteps":
        expected = [1, 3, 2] + ([6] if label == "Store3" else [])
        if label == "TwinSteps":
            expected = [1, 1, 2]
        rows = game_signals(trials[0]["samples"])
        rises = [j for j in range(1, len(rows)) if rows[j - 1][2]["tick"] == 0 < rows[j][2]["tick"]]
        first = rows[0][2]
        def decode(sample):
            if label == "TwinSteps":
                return (sample["eastBit"] > 0) + 2 * (sample["westBit"] > 0)
            return sum((sample[f"bank[{k}]"] > 0) << k for k in range(int(label[-1])))
        delay = 26 if label == "TwinSteps" else 32
        states = [decode(rows[j + delay * 2][2]) for j in rises]
        require(states == expected, f"observed bank {states}")
        first_read = decode(rows[rises[0] - 1][2])
        require(rises[0] > 0 and first_read == (2 if label == "TwinSteps" else 0), "wrong first read")
        require(any(x.get("operation") == "timing" and x.get("status") == "PASS"
                    for x in report["obligations"]), "clock proof missing")
        return dict(firstRead=first_read, initialContacts=first, rises=[rows[j][0] for j in rises],
                    outputs=states, validAfterGt=delay)
    detail = dict(final=levels, reasons=[d.get("code") for d in report.get("diagnostics", [])])
    if label == "Miswired":
        detail["checks"] = [dict(status=c.get("status"), ports=c.get("ports")) for c in report["checks"]]
    if label in {"WrongBody", "BootCycle", "Squeeze", "Propagate", "BinaryHigh", "PowerLoss"}:
        detail["proofs"] = [dict(operation=c["operation"], status=c["status"],
            trials=[dict(trial=t["trial"], observations=t["observations"], diagnosis=t.get("finding",{}).get("code"))
                    for t in c.get("trials",[])]) for c in report.get("obligations",[])
            if c.get("operation") in ("behavior","transfer","startup") and c["scope"] == "ACCEPTANCE"]
        require(detail["proofs"], "unmeasured protocol")
        if label == "BootCycle":
            measurements = detail["proofs"][0]["trials"][0]["observations"]
            require(measurements[0]["widthGt"] == 4 and measurements[-1]["ready"] == "ready", "startup sequence")
    return detail


def static_details(label, physical):
    meta = physical["metadata"]
    if label in LOGIC_ONLY:
        edges = meta["logicDependencies"]
        require(any(e["kind"] == "CONTACT" for e in edges), "unconnected loop")
        if label == "ThroughState":
            require(any(e["to"] == "bank.bypass" for e in edges), "missing bypass")
            require(not any(e["from"] == "bank.x" and e["to"] == "bank.y" for e in edges), "state cut")
        if label == "RoutedOrder":
            actual = [(e["from"], e["to"]) for e in edges if e["kind"] == "CONTACT"]
            expected = [(f"send.bar[{2-i}]", f"receive.word[{i}]") for i in range(3)]
            require(actual == expected, "lost lane order "+str(actual))
        return edges
    cells = physical["cells"]
    if label in CASES:
        return contract_details(label,physical)
    if label == "Window":
        require(physical["ports"][0]["readonly"], "readonly lost")
    elif label == "SamePlug":
        actual = {p["name"]: p["pos"]["x"] for p in physical["ports"]}
        require(actual == {"inlet": 10, "outlet": 12}, "wrong reference to named anchor")
        return actual
    elif label == "Corner":
        nets = meta["traceData"]["networks"]
        wire = next(n for n in nets if n["kind"] == "wire")
        tap = next(n for n in nets if n["kind"] == "bind")
        points = wire["points"]
        require(len(points) == 7 and len(cells) == 27, "corner duplication or materialized probe")
        require(points[3] == tap["points"][0] == {"x": 13, "y": 1, "z": 0}, "wrong tap")
        return dict(points=points, tap=tap["points"])
    elif label == "DockOnly":
        require(len(cells) == 2 and not any(n.get("kind") == "connect" for n in meta["traceData"]["networks"]),
                "geometric docking added a net")
    elif label == "MixedWire":
        nets = meta["traceData"]["networks"]
        wire = next(n for n in nets if n["kind"] == "wire")
        require(len(wire["points"]) == 7 and any(n["kind"] == "bind" for n in nets), "lost manual segment")
        require(any(c["block"] == "minecraft:redstone_wire" and c["pos"] == {"x": -17, "y": 1, "z": 3}
                    for c in cells), "manual route moved")
        return dict(implementation=meta["logic"]["implementation"], manual=wire["points"])
    elif label == "MixedTemplate":
        logic = meta["logic"]
        require(logic["implementation"] == "isolatedNand" and "dualSubtractCarry" in logic["rejected"], "no fallback")
        require(any(c["block"] == "minecraft:stone" and c["pos"] == {"x": 4, "y": 1, "z": 15} for c in cells),
                "hand-built obstruction moved")
        return dict(implementation=logic["implementation"], rejected=logic["rejected"])
    elif label in {"Registered", "Parameters", "Substitute"}:
        choice = meta["implementations"][-1]
        if label == "Registered":
            require(cells[0]["block"] == "minecraft:copper_block", "registration ignored")
        if label == "Parameters":
            require(any(c["block"] == "minecraft:repeater" and int(c["state"]["delay"]) == 2 for c in cells),
                    "implementation default overrode the specification")
        if label == "Substitute":
            require(choice["behaviorBasis"] == "booleanEquivalence", "missing equivalence")
        return dict(using=choice["using"], basis=choice["behaviorBasis"])
    return dict(cells=len(cells))


def arithmetic(model):
    """Read the frozen gates, then compare all input words with independent integer operations."""
    rows = []
    for x in range(4):
        for y in range(4):
            for select in (False,True):
                pins = {"choose": select}
                for i in range(2):
                    pins[f"u[{i}]"] = bool(x & 1 << i)
                    pins[f"v[{i}]"] = bool(y & 1 << i)
                bits = []
                for gate in model["gates"]:
                    if gate["kind"] == "input":
                        bit = pins[gate["name"]]
                    elif gate["kind"] == "constant":
                        bit = gate["name"] == "1"
                    else:
                        require(gate["kind"] == "nand","unexpected arithmetic gate")
                        bit = not (bits[gate["a"]] and bits[gate["b"]])
                    bits.append(bit)
                read_bit = lambda pin: int(bits[model["outputBits"][pin]])
                number = lambda pin,n: sum(read_bit(f"{pin}[{i}]") << i for i in range(n))
                result = [number("product",4),number("sum",3),number("low",2),read_bit("carry"),
                          number("up",2),number("down",2),number("reversed",2),number("mux",2),read_bit("ascending")]
                require(result == [x*y,x+y,(x+y)%4,(x+y)//4,(x<<1)&3,y>>1,(x>>1)|((x&1)<<1),
                                   x if select else y,int(x<y)], f"wrong physical netlist for {x}, {y}, {select}")
                rows.append([x,y,int(select),*result])
    return dict(columns=["u","v","choose","product","sum","low","carry","up","down","reversed","mux","ascending"],
                rows=rows)


def contract_details(label,physical):
    meta, cells = physical["metadata"], physical["cells"]
    ports = {pin["name"]: pin for pin in physical["ports"]}
    links = [(net["from"],net["to"]) for net in meta["traceData"]["networks"] if net["kind"]=="connect"]
    result = dict(cells=len(cells), ports=list(ports), links=links)
    if label in {"ManualSensitive","DoubleRotation","InstallationSite"}:
        chosen=next(i for i in meta["implementations"] if i["using"].endswith(".Real"))
        require(chosen["explicit"],"unexpected automatic selection")
        proofs={q["dependency"]["field"]:q["installationProof"] for q in meta["obligations"]
                if q["operation"]=="installation" and q["status"]=="PASS"}
        require(set(proofs)=={"orientation","minecraft","loader"},"missing installation checks")
        require(proofs["orientation"]==dict(minecraft="26.4.1",loader="0.20.1",right="+X",up="+Y",forward="+Z"),
                "wrong final orientation or target")
        result.update(requirements=proofs)
        if label=="InstallationSite":
            site=[r["text"] for r in meta["obligations"] if r["operation"]=="environment"]
            require(site==["dimension == mc.overworld"]*2,"site assumption lost")
            result.update(environment=site)
    if label=="NearWire":
        nets=meta["traceData"]["networks"]
        manual=next(e for e in nets if e["kind"]=="wire")["points"]
        route=[p["pos"] for p in next(e for e in nets if e["kind"]=="connect")["generated"]
               if p["block"]=="minecraft:redstone_wire"]
        require(len(manual)==5 and route and links==[("emitter.level","detector.pin")],"missing assembly route")
        require(all(abs(a["x"]-b["x"])+abs(a["z"]-b["z"])>1 or abs(a["y"]-b["y"])>1
                    for a in manual for b in route),"cross-connected parallel signals")
        result.update(manual=manual,automatic=route)
    if label in {"Definition","Handle","FactoryBoard"}:
        require(len(cells) == (1 if label=="Definition" else 6), "unexpected construction count")
        if label == "Definition":
            require(cells[0]["block"]=="minecraft:copper_block","definition instantiated")
        if label == "FactoryBoard":
            require(list(ports)==["status"],"missing provider output")
    if label == "OwnDefaults":
        delays = {cell["owner"]:int(cell["state"]["delay"]) for cell in cells if cell["block"]=="minecraft:repeater"}
        require(delays == {"direct":3,"via":2}, "specification and direct defaults mixed "+str(delays))
        require(set(ports)=={"test","visible"},"wrong public surface")
        result.update(delays=delays)
    if label == "Mirrored":
        points = [ports[f"sourceBits[{i}]"] for i in range(4)]
        require([(p["lane"],p["pos"]["z"],p["face"]) for p in points]==
                [(i,9-3*i,"+X") for i in range(4)],"lanes changed under mirror")
        require(links==[(f"sender.lines[{n}]",f"display.ribbon[{n}]") for n in (1,2)], "wrong middle lanes")
        result.update(positions=[pin["pos"] for pin in points])
    if label in {"Array3","Array5"}:
        count = int(label[-1])
        middle = count//2
        source = f"unit.cells[{middle}]"
        require(links==[(source+".level","unit.receiver.pin")], "wrong array connection")
        require(set(ports)=={"inputLine","result"} and ports["inputLine"]["owner"]==source, "wrong re-export")
        require(ports["inputLine"]["pos"]["z"]==2+3*middle and len(cells)==20+2*count,"unexpected array footprint")
        require(not any("test" in cell["owner"] or "lever" in cell["block"] for cell in cells),"test device installed")
        result.update(input=ports["inputLine"],output=ports["result"])
    if label in {"Payload","ChainedBits"}:
        require(ports["request"]["type"]==ports["ack" if label=="Payload" else "result"]["type"]=="Signal<Bit>",
                "payload was reinterpreted")
        if label=="ChainedBits":
            require(links==[("src.ack","dst.request")],"stateful alias link")
        result.update(payload=ports["request"]["type"])
    if label in {"FiveBits","PlusTwo"}:
        width = 5 if label=="FiveBits" else 4
        logic = meta["logic"]
        require(logic["implementation"]=="clockedCopperNand" and len(logic["registers"])==width,"wrong matching")
        require(logic["estimatedRequiredGt"]["validAfter"]>8,"counter template timing leaked")
        require(sum("copper_bulb" in cell["block"] for cell in cells)==width, "storage implementation")
        result.update(implementation=logic["implementation"],required=logic["estimatedRequiredGt"])
    if label == "Arithmetic":
        require(meta["logic"]["implementation"]=="isolatedNand" and any(c["block"]=="minecraft:repeater" for c in cells),
                "not materialized")
        result.update(netlist=arithmetic(meta["logicContracts"][0]))
    if label == "PortPairs":
        rules = [r["protocol"] for r in meta["obligations"] if r["operation"]=="transfer"]
        limits = {rule["sources"][0]:(rule["destinations"][0],rule.get("capacity"),rule.get("clearance"),
                    rule.get("pulseGt") if rule["medium"]=="PULSE" else None) for rule in rules}
        require(limits == dict(small=("quickest",5,None,None),large=("slowest",27,None,None),
                              narrow=("left",None,2,None),wide=("right",None,4,None),
                              shortGate=("first",None,None,3),longGate=("second",None,None,5)), "port conditions crossed")
        result.update(limits=limits)
    return result


def static_result(label, result, file):
    status = result["status"]
    if STATIC[label]:
        codes = result.get("diagnostics", [])
        wording = json.dumps(result, ensure_ascii=False)
        require(status == "ERROR" and STATIC[label] in wording, f"{label}: {wording[:460]}")
        require(codes and codes[0].get("source"), "missing source")
        location = codes[0]["source"]
        if label in {"LoopBare","LoopAuto","LoopFixed"}:
            require(location["line"]==6 and location["column"]==18,"cycle diagnosed at wrong place")
        return dict(expected=STATIC[label], stage=codes[0].get("stage"), source=location,
                    detail=codes[0].get("message"))
    require(status in ("STATIC_OK","IR_OK"), f"{result.get('diagnostics')}")
    model = read(file if label in LOGIC_ONLY else file.parent/(file.name+".files")/"ir"/"physical.json")
    return dict(detail=static_details(label,model))


def measured(label, report, raw, physical):
    trials = raw["trials"]
    if label=="Truth":
        coverage=report["truthCoverage"]
        require(coverage["passed"]==4 and coverage["complete"] and not coverage["missing"],"incomplete truth table")
        return truth(trials)
    if label=="CounterTiming":
        return counter(trials[0])
    detail = other_trace(label, trials, report, physical, raw)
    if label=="Spare":
        require(len(detail["rows"])==4,"must exercise all four renamed input pairs")
    return detail


def java_executable(requested):
    if requested:
        require(requested.is_file(), f"JDK 25 executable absent at {requested}")
        return str(requested.resolve())
    candidates = []
    if os.environ.get("JAVA_HOME"):
        candidates.append(Path(os.environ["JAVA_HOME"])/"bin"/("java.exe" if os.name == "nt" else "java"))
    if os.name == "nt":
        candidates.extend(sorted(Path(os.environ["ProgramFiles"]).glob(
            "Eclipse Adoptium/jdk-25*/bin/java.exe"), reverse=True))
    for java in candidates:
        release = java.parent.parent/"release"
        if java.is_file() and release.is_file() and 'JAVA_VERSION="25' in release.read_text(encoding="utf8"):
            return str(java.resolve())
    return "java"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bundle", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("--mode", choices=("all", "static", "native"), default="all")
    selection = parser.add_mutually_exclusive_group()
    selection.add_argument("--only", nargs="+", choices=list(STATIC) + list(NATIVE))
    selection.add_argument("--suite", nargs="+", choices=list(SUITES))
    parser.add_argument("--lane", type=Path, help="Optional local server queue wrapper")
    parser.add_argument("--java", type=Path, help="JDK 25 java executable")
    args = parser.parse_args()
    home = args.bundle.resolve()
    work = args.work.resolve()
    work.mkdir(parents=True, exist_ok=True)
    write(work/"bundle.json",dict(location=home.as_posix(), **bundle_info(home)))
    env = dict(os.environ, RSL_HOME=str(home), RSL_LIBRARY=str(home/"library"),
               RSL_STATE_HOME=str(work/"state"), RSL_JOBS=str(work/"state/jobs"))
    runtime = java_executable(args.java)
    if runtime != "java":
        env["JAVA_HOME"] = str(Path(runtime).parent.parent)
    cli = [runtime, "-Dfile.encoding=UTF-8", "-cp", str(home/"tools"/"lib"/"*"), "dev.rsl.tools.Main"]
    example = home/"examples"/"logic"
    projects = {}
    for key in ("demo", "lab", "fixtures", "connector", "channels", "challenge"):
        dest = work/key
        projects[key] = dest
        (dest/"profiles").mkdir(parents=True, exist_ok=True)
        (dest/"src").mkdir(exist_ok=True)
        shutil.copy2(example/"profiles/lab-fabric.json", dest/"profiles/lab-fabric.json")
        if key == "demo":
            for item in ("rsl.toml", "rsl.lock", "src/logic.rsl"):
                shutil.copy2(example/item, dest/item)
        elif key in ("connector", "channels"):
            shutil.copy2(HERE/("checks/"+key+".toml"), dest/"rsl.toml")
            shutil.copy2(HERE/("checks/"+key+".rsl"), dest/("src/"+key+".rsl"))
        else:
            config = (HERE/"rsl.toml").read_text(encoding="utf8")
            if key == "fixtures":
                config = config.replace("lab.switchyard.TwinRail", "depot.proofs.Corner").replace("lab.switchyard", "depot.proofs")
            if key == "challenge":
                config = config.replace("lab.switchyard.TwinRail", "lab.challenge.Seats").replace("lab.switchyard", "lab.challenge")
            (dest/"rsl.toml").write_text(config, encoding="utf8")
            source = HERE/("src/lab.rsl" if key == "lab" else "checks/"+key+".rsl")
            shutil.copy2(source, dest/"src"/source.name)

    summary = {}
    def invoke(label, project, arguments):
        command = cli + [str(x) for x in arguments] + ["--project", str(project), "--json"]
        if args.lane and arguments[0] == "test":
            command = [sys.executable, "-B", str(args.lane.resolve())] + command
        result = subprocess.run(command, cwd=work, env=env, capture_output=True)
        (work/(label+".log")).write_bytes(result.stdout + result.stderr)
        lines = result.stdout.decode("utf-8", errors="replace").splitlines()
        records = [s for s in lines if s.strip().startswith("{")]
        require(records, f"no CLI response in {label}.log")
        answer = json.loads(records[-1])
        write(work/(label+".json"), answer)
        return answer

    def review(label):
        static = label in STATIC
        project = projects["fixtures" if static else "demo" if label in {"Truth", "CounterTiming"}
                           else "connector" if label in {"External", "Cutoff", "Direct"} else "channels" if label == "Delivery"
                           else "challenge" if label in SUITES["adverse"] + SUITES["startup"] else "lab"]
        file = work/(label + (".logic.json" if label in LOGIC_ONLY else ".rsbp"))
        if label=="TightSetup":
            project=work/"capture"
            (project/"profiles").mkdir(parents=True, exist_ok=True)
            (project/"src").mkdir(exist_ok=True)
            shutil.copy2(example/"profiles/lab-fabric.json",project/"profiles/lab-fabric.json")
            config = (HERE/"rsl.toml").read_text(encoding="utf8")
            (project/"rsl.toml").write_text(config.replace("lab.switchyard","field.delay").replace("TwinRail","Cascade"),
                                            encoding="utf8")
            (project/"src/rack.rsl").write_text(receiver_source(),encoding="utf8")
        if label in CASES or label=="Limits":
            project = work/"cases"/label
            (project/"profiles").mkdir(parents=True, exist_ok=True)
            (project/"src").mkdir(exist_ok=True)
            shutil.copy2(example/"profiles/lab-fabric.json",project/"profiles/lab-fabric.json")
            config = (HERE/"rsl.toml").read_text(encoding="utf8")
            name = "PortPairs" if label=="Limits" else label
            (project/"rsl.toml").write_text(config.replace("lab.switchyard","bench.meter").replace("TwinRail", name),
                                            encoding="utf8")
            (project/"src"/"case.rsl").write_text(CASES[name][1]+(GATES if label=="Limits" else ""),encoding="utf8")
        if static:
            operation = ["ir", label, "--stage", "logic"] if label in LOGIC_ONLY else ["compile", label]
            result = invoke(label+".build", project, operation + ["--out", file])
            summary[label].update(status=result["status"])
            summary[label].update(static_result(label, result, file))
            return
        test, params = label, []
        if label.startswith("Store"):
            test = "Store"
            parameter = work/(label+".params.json")
            write(parameter, {"depth": int(label[-1])})
            params = ["--testParameters", "@"+str(parameter)]
        result = invoke(label+".build", project, ["compile", "--test", test, *params, "--out", file])
        require(result["status"] == "STATIC_OK", str(result.get("diagnostics") or result.get("message") or result.get("status")))
        outcome = invoke(label+".native", project, ["test", test, *params, "--blueprint", file])
        require(outcome.get("report"), str(outcome.get("diagnostics") or outcome.get("message") or outcome.get("status")))
        report_path = Path(outcome["report"])
        report = read(report_path)
        raw = read(report_path.with_name("observations.json"))
        require(raw["candidateId"] == report["candidateId"] == result["candidateId"], "candidate mismatch")
        require(raw["specId"] == report["specId"] == result["specId"], "spec mismatch")
        require(raw["runId"] == report["runId"], "different trials in the observations and report")
        summary[label].update(status=report["status"], expected=NATIVE[label], candidateId=report["candidateId"],
                              specId=report["specId"], runId=report["runId"], cells=result["cells"],
                              advancedGt=raw["advancedGt"], report=report_path.relative_to(work).as_posix())
        require(report["status"] == NATIVE[label], str(report.get("diagnostics", []))[:480])
        physical = Path(str(file)+".files")/"ir"/"physical.json"
        detail = measured(label, report, raw, physical)
        if label=="Direct":
            replacement = [runtime, "-Dfile.encoding=UTF-8", "-cp", str(home/"tools"/"lib"/"*"),
                           str(HERE/"checks"/"Replacement.java"), str(example/"profiles/lab-fabric.json"),
                           str(HERE/"checks"/"switch.rsl"), str(work/"replacement.json"), str(report_path.parent)]
            proof = subprocess.run(replacement, cwd=work, env=env, capture_output=True)
            (work/"replacement.log").write_bytes(proof.stdout + proof.stderr)
            require(proof.returncode==0,"implementation change failed, see replacement.log")
            detail["changedUpstream"]=read(work/"replacement.json")["changedUpstream"]
        summary[label]["detail"] = detail

    entries = list(STATIC if args.mode != "native" else {}) + list(NATIVE if args.mode != "static" else {})
    if args.only:
        entries = [k for k in entries if k in args.only]
    if args.suite:
        include = {label for suite in args.suite for label in SUITES[suite]}
        entries = [k for k in entries if k in include]
    require(entries, "empty selection")
    for name in entries:
        summary[name] = {}
        try:
            review(name)
            summary[name]["matched"] = True
        except (ValueError, KeyError, OSError, IndexError, StopIteration) as exc:
            summary[name].update(matched=False, reason=str(exc))
        print(name, summary[name].get("status", "ERROR"), "OK" if summary[name]["matched"] else summary[name]["reason"], flush=True)
        write(work/"summary.json",summary)
    return 0 if all(row["matched"] for row in summary.values()) else 1


if __name__ == "__main__":
    raise SystemExit(main())
