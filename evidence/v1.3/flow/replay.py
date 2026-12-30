"""Offline ledger checks. Run from the repository root with a release kit and Java 25."""
import argparse
import collections
import copy
import json
import os
from pathlib import Path
import subprocess

HERE = Path(__file__).resolve().parent
V3 = "rsl-1.0-draft.3"


def read(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def probe(java, classpath, requests):
    lines = "".join(json.dumps(x, separators=(",", ":")) + "\n" for x in requests)
    output = subprocess.run([java, "-cp", classpath, "FlowProbe"], input=lines.encode(),
                            stdout=subprocess.PIPE, check=True)
    rows = output.stdout.splitlines()
    assert len(rows) == len(requests)
    return rows


def cases():
    split = read(HERE / "split.json")
    serial = copy.deepcopy(split)
    first = serial["events"][2]
    back = {**first, "from": "west#4", "to": "east#3"}
    serial["events"] = [serial["events"][1], first, back, {**back, "from": "east#3", "to": "hopper#2"},
                        first, {**back, "to": "away"}]
    incompatible = copy.deepcopy(split)
    incompatible["events"][0]["components"] = '{"custom_name":"blue"}'
    incompatible["events"][1]["components"] = '{"custom_name":"gold"}'
    bad = copy.deepcopy(serial)
    bad["events"][1]["count"] = 2
    before = copy.deepcopy(serial)
    before["events"][:0] = [
        dict(kind="create", item="minecraft:paper", count=1, to="cart#0", originUnknown=True),
        {"kind": "move", "item": "minecraft:paper", "count": 1, "from": "cart#0", "to": "hopper#2"}]
    for query in before["queries"]:
        query["cursorSeq"] = 2
    unrelated = copy.deepcopy(serial)
    unrelated["events"].append(dict(kind="create", count=1, item="salt", to="jar#3", originUnknown=True))
    child = dict(kind="child", seq=2, gt=1, parent="adult", alias="young", batch="adult", uuid="young")
    birth = dict(kind="naturalSpawn", seq=1, gt=1, alias="adult", batch="adult", uuid="adult")
    settlement = dict(kind="settled", seq=4, gt=2, alias="young", batch="young", uuid="young", drops={})
    history = dict(semanticRevision=V3, gt=3, events=[], facts=[birth, child, settlement],
                   gaps=[dict(reason="UNOBSERVED_CREATION", seq=0)], samples=[dict(gt=3, seq=4, phase="post")])
    natural = dict(op="logistics", name="naturalSpawns")
    empty = dict(op="logistics", name="deathDrops", item="paper", source={"name": "young"})
    return [split, serial, incompatible, bad, before, unrelated] + [
        dict(clauses=[dict(check=2, mode="report", expression=expr, fromGt=3, deadlineGt=3)], history=history)
        for expr in (natural, empty)]


def collection(delivered, candidates=False):
    events = [dict(kind="drop", batch="group", seq=1, gt=3799, to="loose", count=1, item="dust"),
              {"kind": "move", "from": "loose", "to": "crate", "seq": 2, "gt": delivered,
               "item": "dust", "count": 1}]
    if candidates:
        events = [events[0], dict(kind="drop", candidateBatches=["group", "outside"], seq=2, gt=3801,
                                  to="loose", count=1, item="dust"), {**events[1], "seq": 3, "count": 2}]
    samples = [dict(gt=4000, seq=len(events)-1, phase="pre"),
               dict(gt=4099, seq=len(events)-int(delivered > 4099), phase="post"),
               dict(gt=4101, seq=len(events), phase="post")]
    query = dict(id="cargo", batches=["group"], targets=["crate"], item="dust")
    return dict(history=dict(semanticRevision=V3, events=events, samples=samples, gt=4101),
                window=dict(fromGt=0, toGt=4000, cursorSeq=0, throughSeq=len(events)-1, phase="pre"),
                collection=query, deadline=300)


def lineage(run):
    def move(seq, source, target, item, product=None):
        row = {"kind": "move", "seq": seq, "gt": seq, "from": source, "to": target, "item": item, "count": 1}
        if product:
            row.update(kind="convert", outputItem=product, outCount=1, mapping="inherit")
        return row

    wet, dry = "minecraft:water_bucket", "minecraft:bucket"
    cycle = dict(semanticRevision=V3, events=[
        dict(kind="inject", seq=1, gt=1, to="drain#0", item=wet, count=1, batch="parcel"),
        move(2, "drain#0", "drain#0", wet, dry), move(3, "drain#0", "fill#1", dry),
        move(4, "fill#1", "fill#1", dry, wet), move(5, "fill#1", "store#3", wet)],
        queries=[dict(id="wet", batch="parcel", item=wet, targets=["store"]),
                 dict(id="dry", batch="parcel", item=dry, targets=["fill"]),
                 dict(id="union", batch="parcel", targets=["fill", "store"])])
    raw, cooked = "minecraft:beef", "minecraft:cooked_beef"
    history = dict(semanticRevision=V3, gt=6, facts=[
        dict(kind="naturalSpawn", seq=1, gt=1, alias="cow", batch="cow", uuid="adult"),
        dict(kind="settled", seq=3, gt=2, alias="cow", uuid="adult", batch="cow", drops={raw: 1})],
        events=[dict(kind="drop", seq=2, gt=2, batch="cow", source="adult", to="loose", item=raw, count=1),
                move(4, "loose", "oven#0", raw), move(5, "oven#0", "oven#2", raw, cooked),
                move(6, "oven#2", "store#1", cooked)],
        samples=[dict(gt=4, seq=4, phase="post"), dict(gt=6, seq=6, phase="post")])
    delivery = dict(op="logistics", name="newDeliveries", item=cooked, region=dict(targets=["store"]),
                    source=dict(op="logistics", name="naturalSpawns"))
    metric = dict(history=history, clauses=[dict(mode="report", expression=delivery, fromGt=6, deadlineGt=6)])
    collection_inputs = [dict(history=history, window=dict(toGt=6, phase="post"), deadline=-1,
                              collection=dict(item=item, batch="cow", targets=["store"])) for item in (raw, cooked)]
    freeze = dict(history=history, window=dict(toGt=6, phase="post"), deadline=2,
                  collection=dict(item=raw, batch="cow", targets=["oven"]))
    mid, done, meal, original, product, at_cut = [json.loads(x) for x in run([
        dict(cycle, events=cycle["events"][:3]), cycle, metric, *collection_inputs, freeze])]
    current = mid["queries"][0]
    assert current["inTransit"]["minimum"] == 1 and current["lossBeforeDelivery"]["maximum"] == 0
    assert current["convertedInTransit"]["minimum"] == 1
    for query in done["queries"]:
        assert query["minimum"] == query["maximum"] == 1
        assert query["selectedUnits"] == {"minimum": 1, "maximum": 1}
        assert query["lossBeforeDelivery"]["maximum"] == query["inTransit"]["maximum"] == 0
    assert done["queries"][1]["inTarget"]["maximum"] == 0
    assert meal["status"] == "PASS" and meal["value"] == 1
    assert original["dropped"]["minimum"] == 1 and original["onTime"]["maximum"] == 0
    assert product["coverage"] == "NO_DROPS" and "collectionRate" not in product
    assert at_cut["inTarget"]["minimum"] == 1 and at_cut["production"]["inTarget"]["maximum"] == 0
    water = done["queries"][0]
    return dict(selected=water["selectedUnits"], firstDelivery=water["firstDelivery"],
                lossBeforeDelivery=water["lossBeforeDelivery"], intermediate=current["convertedInTransit"],
                convertedDelivery=meal["value"],
                rawOnTime=original["onTime"], productCoverage=product["coverage"],
                deadlineStock=at_cut["inTarget"], endingStock=at_cut["production"]["inTarget"])


def inbound(run):
    request = dict(semanticRevision=V3, gt=4, events=[
        dict(kind="initial", seq=1, gt=0, to="upper#7", toInstance="upper:1", item="dust", count=1),
        {"kind": "move", "role": "hopperPull", "seq": 2, "gt": 1, "operation": 9, "step": 0,
         "from": "upper#7", "fromInstance": "upper:1", "to": "line#2", "toInstance": "line:7",
         "item": "dust", "count": 1, "accepted": 1}],
        operations=[
            {"kind": "hopperPull", "operation": 9, "step": 1, "gt": 1, "from": "upper#7", "to": "line",
             "sourceSlot": "upper#7", "recipientSlot": "line#2", "item": "dust", "attempted": True,
             "requested": 1, "accepted": 1, "queuedBefore": 0, "queued": 1, "result": "ACCEPTED"},
            {"kind": "hopper", "operation": 10, "gt": 1, "from": "line", "fromInstance": "line:7", "to": "bin",
             "requested": 0, "accepted": 0, "queuedBefore": 0, "queued": 1, "result": "RECEIVED"},
            {"kind": "hopper", "operation": 11, "gt": 2, "throughGt": 4, "samples": 3, "from": "line",
             "fromInstance": "line:7", "to": "bin", "requested": 0, "accepted": 0, "queued": 1, "reason": "LOCKED"}])
    cart = copy.deepcopy(request)
    cart["gt"] = 6
    cart["events"].append({"kind": "move", "role": "hopper", "seq": 3, "gt": 5, "operation": 12, "step": 1,
                           "from": "line#2", "fromInstance": "line:7", "to": "entity:cart#0",
                           "toInstance": "entity:cart", "item": "dust", "count": 1, "accepted": 1})
    cart["operations"] += [
        {"kind": "hopper", "operation": 12, "step": 2, "gt": 5, "from": "line", "fromInstance": "line:7",
         "to": "entity:cart", "sourceSlot": "line#2", "recipientSlot": "entity:cart#0", "item": "dust",
         "requested": 1, "accepted": 1, "queuedBefore": 1, "queued": 0, "result": "ACCEPTED"},
        {"kind": "hopper", "operation": 13, "gt": 6, "from": "line", "fromInstance": "line:7",
         "to": "bin", "requested": 0, "accepted": 0, "queued": 0, "reason": "COOLDOWN"}]
    transport, switched = [json.loads(row)["transport"] for row in run([request, cart])]
    paths = {p["kind"]: p for p in transport["paths"]}
    pull, push = paths["hopperPull"], paths["hopper"]
    assert (pull["from"], pull["to"], pull["accepted"]) == ("upper", "line", 1)
    assert pull["transfers"] == [{"from": "upper#7", "to": "line#2", "fromInstance": "upper:1",
                                  "toInstance": "line:7", "accepted": 1}]
    assert push["accepted"] == push["requests"] == 0 and push["observedTicksByReason"] == {"LOCKED": 3}
    assert len(transport["queues"]) == 1 and push["queueIndex"] == pull["queueIndex"] == 0
    assert transport["queues"][0]["unfinished"] == 1
    assert len(switched["queues"]) == 1 and switched["queues"][0]["unfinished"] == 0
    assert all(p["queueIndex"] == 0 for p in switched["paths"])
    outgoing = {p["to"]: p["accepted"] for p in switched["paths"] if p["kind"] == "hopper"}
    assert outgoing == {"bin": 0, "entity:cart": 1}
    return dict(pulled=pull["accepted"], pushed=push["accepted"], queued=transport["queues"][0]["unfinished"],
                locked=push["observedTicksByReason"]["LOCKED"], queues=len(switched["queues"]),
                afterUnlock=outgoing)


def synthetic(run):
    deadlines = [collection(t) for t in [4050, 4099, 4100]]
    gap = collection(4050)
    gap["history"]["samples"].pop(1)
    sent = copy.deepcopy(read(HERE / "split.json"))
    sent["events"] = [sent["events"][1], {**sent["events"][2], "to": "fixture:inventory#0", "external": True}]
    sent["queries"] = [sent["queries"][0], dict(id="recipient", batch="parcel", targets=["fixture:inventory"])]
    sent.pop("checks")
    isolated = collection(4050)
    isolated["history"]["events"].append({"kind": "move", "item": "other", "count": 1, "gt": 4060,
                                           "seq": 3, "from": "empty", "to": "unrelated"})
    for sample in isolated["history"]["samples"][1:]:
        sample["seq"] = 3
    staggered = collection(4050, True)
    first, second, _ = staggered["history"]["events"]
    first["gt"] = 3700
    second.update(gt=3799, batch="group")
    second.pop("candidateBatches")
    staggered["history"]["samples"].insert(1, dict(gt=4000, seq=2, phase="post"))
    zero = collection(4050)
    zero["history"]["events"] = []
    possible = collection(4050)
    possible["history"]["events"][0].pop("batch")
    possible["history"]["events"][0]["candidateBatches"] = ["group", "outside"]
    sample = dict(kind="inventory", at="line#0", item="dust", count=3)
    route = {"kind": "hopper", "from": "line", "to": "bin", "queued": 3, "accepted": 0}
    stalled = dict(semanticRevision=V3, gt=9, events=[
        dict(kind="initial", to="line#0", item="dust", count=3, gt=0),
        dict(sample, gt=1), dict(sample, gt=9)], operations=[
        dict(route, gt=2, reason="RECEIVER_REJECTED", requested=1, attempted=True),
        dict(route, gt=3, reason="NOT_TICKING", throughGt=5, samples=3),
        dict(route, gt=6, reason="UNLOADED", throughGt=11, samples=6)])
    partial = read(HERE / "split.json")
    partial["events"] = partial["events"][1:3]
    partial["queries"] = [partial["queries"][1]]
    partial["gaps"] = [dict(reason="INJECTION_READBACK", seq=1, gt=0,
                            detail=dict(requested=3, accepted=1, batch="parcel"))]
    partial["checks"] = [dict(query="west", op="==", value=2), dict(query="west", op="<=", value=1)]
    rows = [json.loads(x) for x in run(cases() + deadlines + [gap, collection(4050, True), sent, isolated,
                                                               staggered, zero, possible, stalled, partial])]
    split, serial, incompatible, bad, before, unrelated, natural, empty = rows[:8]
    states = [c["status"] for c in split["checks"]]
    assert states == ["PASS", "FAIL", "INCONCLUSIVE"]
    assert [(x["minimum"], x["maximum"]) for x in split["queries"]] == [(1, 1), (0, 1), (0, 1)]
    assert all(q["minimum"] == q["maximum"] == 1 and q["inTransit"]["maximum"] == 0 for q in serial["queries"])
    assert incompatible["status"] == bad["status"] == "ERROR"
    assert before["status"] == "INCONCLUSIVE" and unrelated["status"] == "PASS"
    assert natural["value"] == 1 and empty["value"] == 0
    timely = [x["onTime"]["minimum"] for x in rows[8:11]]
    assert timely == [1, 1, 0] and all(x["firstDelivery"]["maximum"] == 0 for x in rows[8:11])
    assert rows[11]["coverage"] == "INCOMPLETE"
    joint = rows[12]
    assert joint["dropped"] == joint["onTime"] == {"minimum": 1, "maximum": 2}
    assert joint["collectionRate"]["minimum"] == joint["collectionRate"]["maximum"] == 1
    outside, received = rows[13]["queries"]
    assert outside["inTransit"]["maximum"] == received["lossBeforeDelivery"]["maximum"] == 0
    assert outside["externalBeforeDelivery"]["minimum"] == outside["lossBeforeDelivery"]["minimum"] == 1
    assert received["minimum"] == 1 and rows[14]["status"] == "PASS"
    assert rows[15]["onTime"]["maximum"] == rows[15]["inTransit"]["minimum"] == 1
    assert rows[15]["collectionRate"]["minimum"] == rows[15]["collectionRate"]["maximum"] == 0.5
    coverage = [x["coverage"] for x in rows[16:18]]
    assert coverage == ["NO_DROPS", "POSSIBLE_ZERO"] and all("collectionRate" not in x for x in rows[16:18])
    path = rows[18]["transport"]["paths"][0]
    assert rows[18]["transport"]["unchanged"][0]["reason"] == "UNKNOWN"
    assert path["rejected"] == 0 and path["observedTicksByReason"] == {"UNKNOWN": 1, "NOT_TICKING": 3, "UNLOADED": 4}
    disputed = [c["status"] for c in rows[19]["checks"]]
    assert disputed == ["INCONCLUSIVE", "INCONCLUSIVE"]
    return dict(split=states, serial=serial["status"], incompatible=incompatible["status"],
                contradiction=bad["status"], beforeWindow=before["status"], closed=unrelated["status"],
                natural=natural["value"], emptySettlement=empty["value"], onTime=timely,
                missingDeadline=rows[11]["coverage"], sameHistory=joint["collectionRate"],
                handover=outside["externalBeforeDelivery"]["minimum"], independent=rows[14]["status"],
                staggered=rows[15]["collectionRate"], undefined=coverage, waits=path["observedTicksByReason"],
                incompleteInjection=disputed)


def verify_transfers(history, transport):
    roles = ("hopper", "hopperPull", "hopperPickup")
    expected, linked = collections.Counter(), collections.Counter()
    for e in history["events"]:
        if e.get("role") in roles:
            expected[e["role"], e["from"], e["fromInstance"], e["to"], e["toInstance"]] += e["count"]
    totals = dict.fromkeys(roles, 0)
    for path in transport["paths"]:
        role = path["kind"]
        totals[role] += path["accepted"]
        assert path["accepted"] == sum(t["accepted"] for t in path.get("transfers", []))
        for t in path.get("transfers", []):
            linked[role, t["from"], t["fromInstance"], t["to"], t["toInstance"]] += t["accepted"]
            queue = transport["queues"][path["queueIndex"]]
            side = "from" if role == "hopper" else "to"
            assert queue["holder"] == t[side].split("#")[0] and queue["instance"] == t[side + "Instance"]
    assert expected == linked
    return totals


def routing(run, root):
    names = ("routes", "pulse")
    source = [read(root / name / "history.json") for name in names]
    pulse = source[1]["events"]
    emptied = next(e for e in pulse if e.get("role") == "emptyBucket")
    pull = next(e for e in pulse if e.get("role") == "hopperPull" and e["from"] == emptied["to"])
    push = next(e for e in pulse if e.get("role") == "hopper" and e["from"] == pull["to"])
    requests = []
    for h in source:
        change = next(e for e in h["events"] if e.get("role") == "emptyBucket")
        injected = next(e for e in h["events"] if e["kind"] == "inject" and e["to"] == change["from"])
        selection = dict(targets=[push["to"]], batch=injected["batch"])
        requests.append(dict(h, queries=[dict(selection, id="output", item=change["outputItem"]),
                                         dict(selection, id="lineage")]))
    summary = {}
    for name, h, expected, data in zip(names, source, (0, 1), run(requests)):
        result = json.loads(data)
        assert result["status"] == "PASS"
        assert result["ending"] == sum(e["count"] for e in h["endingInventory"])
        totals = verify_transfers(h, result["transport"])
        output, batch = result["queries"]
        for q in (output, batch):
            assert q["minimum"] == q["maximum"] == expected
            assert q["selectedUnits"] == {"minimum": 1, "maximum": 1}
            assert q["lossBeforeDelivery"]["maximum"] == 0
            assert q["inTransit"]["minimum"] == q["inTransit"]["maximum"] == 1-expected
        report = read(root / name / "summary.json")
        summary[name] = dict(runId=report["runId"], original=report["status"], linked=totals,
                             ending=result["ending"], emptyBucketFirst=output["minimum"],
                             inTransit=output["inTransit"]["minimum"])
    summary["pulse"]["bucketSeq"] = [e["seq"] for e in (emptied, pull, push)]
    return summary


def facility(run, path):
    source = read(path)
    h = source["trials"][0]["history"] if "trials" in source else source
    requests, checks = [], []
    for role in ("hopper", "hopperPickup", "merge"):
        leg = next(e for e in h["events"] if e.get("role") == role)
        issued = next(e for e in h["events"] if e["kind"] == "inject" and e["to"] == leg["from"])
        requests.append(dict(id=role, targets=[leg["to"]], item=issued["item"], batch=issued["batch"]))
        accepted = sum(e["count"] for e in h["events"] if e.get("role") == role and e.get("from") == leg["from"]
                       and e.get("to") == leg["to"] and e["item"] == leg["item"])
        checks.append(dict(query=role, op="==", value=accepted))
    sample = dict(h, queries=requests, checks=checks)
    no_request = dict(sample, operations=[o for o in h["operations"] if o["kind"] != "take"])
    conflict = copy.deepcopy(sample)
    next(e for e in conflict["events"] if e.get("role") == "take")["fromAfter"] += 1
    good, absent, error = [json.loads(x) for x in run([sample, no_request, conflict])]
    assert good["status"] == "PASS"
    ending = collections.Counter()
    for stock in h["endingInventory"]:
        ending[stock["item"]] += stock["count"]
    assert {k: v for k, v in ending.items() if v} == {v["item"]: v["ending"] for v in good["balances"] if v["ending"]}
    take = good["transport"]["withdrawals"]
    without = absent["transport"]["withdrawals"]
    assert take["requests"] == take["accepted"] == 6 and without["accepted"] == 0 and without["withoutRequest"] == 6
    affected = [q["status"] for q in error["queries"]]
    assert affected == ["ERROR", "PASS", "PASS"]
    conversions = [e for e in h["events"] if e["kind"] == "convert"]
    terms = collections.Counter(e["role"] for e in conversions)
    ingredient, byproduct = [next(e for e in conversions if e["role"] == k) for k in ("ingredient", "byproduct")]
    assert ingredient["operation"] == byproduct["operation"] and ingredient["step"] < byproduct["step"]
    assert terms["fillBucket"] == 2 and terms["emptyBucket"] == 1
    assert good["queries"][1]["inTransit"]["minimum"] == good["queries"][1]["inTransit"]["maximum"] == 2
    linked = verify_transfers(h, good["transport"])
    summary = path.with_name("summary.json")
    run_id = read(summary)["runId"] if summary.is_file() else source.get("runId")
    return dict(events=len(h["events"]), operations=len(h["operations"]), gaps=len(h["gaps"]), ending=good["ending"],
                runId=run_id, conversions=terms, linked=linked,
                accepted=take["accepted"], withoutRequest=without, disputed=affected,
                first={q["id"]: q["minimum"] for q in good["queries"]},
                paths=[dict(kind=p["kind"], accepted=p["accepted"], queueIndex=p.get("queueIndex"),
                            observed=p["observedTicksByReason"], rejected=p["rejected"], peak=p.get("peakQueued"),
                            unfinished=p.get("unfinished")) for p in good["transport"]["paths"]])


def suspension(run, path):
    history = read(path)
    lost = next(g for g in history["gaps"] if g["reason"] == "HOLDER_UNLOADED")
    before, last = lost["gt"] - 1, lost["throughGt"]
    cuts = [(before, "post"), (lost["gt"], "post"), (last, "pre"), (last, "post"), (history["gt"], "post")]
    prefixes = []
    for gt, phase in cuts:
        part = dict(history, gt=gt, completedGt=gt, queries=[])
        part.pop("endingInventory", None)
        part["samples"] = [s for s in history["samples"] if s["gt"] < gt or
                           s["gt"] == gt and (phase == "post" or s["phase"] == "pre")]
        seq = part["samples"][-1]["seq"]
        for key in ("events", "gaps", "operations", "facts"):
            part[key] = [e for e in history[key] if e["gt"] <= gt and e["seq"] <= seq]
        prefixes.append(part)
    answers = list(map(json.loads, run(prefixes)))
    stock = [x.get("ending") for x in answers]
    assert stock == [9, None, None, 9, 9]
    assert all(x["inventoryStatus"] == "INCONCLUSIVE" and "net" not in x for x in answers[1:3])
    return dict(runId=read(path.with_name("summary.json"))["runId"],
                ending={f"{phase}({gt})": n for (gt, phase), n in zip(cuts, stock)})


def archived(roots, old_run, new_run, inspect):
    seen = set()
    rows = []
    compare = {}
    for root in roots:
        for report_path in sorted(root.rglob("report.json")):
            source = report_path.with_name("observations.json")
            if not source.is_file():
                continue
            r = read(report_path)
            key = r.get("runId")
            groups = [x for x in r.get("checks", []) + r.get("metrics", []) if isinstance(x, dict) and x.get("clauses")]
            if not groups or not key or key in seen or r.get("semanticRevision") == V3:
                continue
            histories = {t["id"]: t.get("history") for t in read(source).get("trials", [])}
            for group in groups:
                history = histories.get(group.get("trial"))
                if not history or history.get("semanticRevision") == V3:
                    continue
                seen.add(key)
                selected = {k: history[k] for k in ("trial", "gt", "completedGt", "observed", "events", "samples",
                                                     "facts", "gaps", "subscriptions", "holders", "semanticRevision")
                            if k in history}
                if key == inspect:
                    compare[len(rows)] = group.get("group")
                rows.append(dict(clauses=group["clauses"], history=selected))
    assert rows, "No archived logistics clauses found"
    old = old_run(rows)
    new = new_run(rows)
    assert old == new
    result = dict(runs=len(seen), groups=len(old), statuses=dict(collections.Counter(json.loads(x)["status"] for x in old)),
                  byteIdentical=True)
    if inspect:
        assert compare, "The requested run is absent from the supplied archives"
        variants = [dict(rows[i], history=dict(rows[i]["history"], semanticRevision=V3)) for i in compare]
        graded = []
        for i, data in zip(compare, new_run(variants)):
            decoded = json.loads(data)
            summary = dict(group=compare[i], original=json.loads(old[i])["status"], copy=decoded["status"],
                           reads=[r["kind"] for r in decoded.get("readSet", [])])
            if "value" in decoded:
                summary["value"] = decoded["value"]
            graded.append(summary)
        gaps = [dict(gt=g["gt"], reason=g["reason"], detail=g.get("detail")) for g in variants[0]["history"]["gaps"]]
        result["inMemoryComparison"] = dict(runId=inspect, gaps=gaps, groups=graded)
    return result


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--kit", type=Path, required=True)
    parser.add_argument("--classes", type=Path)
    parser.add_argument("--work", type=Path, default=Path(".lab/v13/flow/probe"))
    parser.add_argument("--jdk", type=Path)
    parser.add_argument("--native", type=Path)
    parser.add_argument("--routing", type=Path, help="Native evidence directory containing routes and pulse")
    parser.add_argument("--unload", type=Path)
    parser.add_argument("--legacy", type=Path)
    parser.add_argument("--archive", type=Path, action="append", default=[])
    parser.add_argument("--inspect", help="In-memory comparison on a named legacy run")
    args = parser.parse_args()
    args.work.mkdir(parents=True, exist_ok=True)
    java = str(args.jdk / "bin/java") if args.jdk else "java"
    javac = str(args.jdk / "bin/javac") if args.jdk else "javac"
    cp = [args.work, args.kit / "tools/lib/*"]
    if args.classes:
        cp.insert(1, args.classes)
    cp = os.pathsep.join(map(str, cp))
    subprocess.run([javac, "-encoding", "UTF-8", "-cp", cp, "-d", args.work, HERE / "FlowProbe.java"], check=True)
    new = lambda data: probe(java, cp, data)
    result = {"synthetic": synthetic(new), "lineage": lineage(new), "inbound": inbound(new)}
    if args.native:
        result["native"] = facility(new, args.native)
    if args.routing:
        result["routing"] = routing(new, args.routing)
    if args.unload:
        result["suspension"] = suspension(new, args.unload)
    if args.legacy:
        old_cp = os.pathsep.join([str(args.work), str(args.legacy / "tools/lib/*")])
        result["legacy"] = archived(args.archive, lambda data: probe(java, old_cp, data), new, args.inspect)
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
