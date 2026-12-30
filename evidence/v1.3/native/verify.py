"""Replay item balances and optionally compare extracts with the source server logs."""
from collections import Counter, defaultdict
from pathlib import Path
import argparse
import json

BASE = Path(__file__).resolve().parent
CASES = ("facility", "routes", "pulse", "transfer", "actors")


def read(path):
    return json.loads(path.read_text("utf-8"))


def components(value):
    return json.dumps(json.loads(value), sort_keys=True, separators=(",", ":"))


def endpoint(row, side):
    product = side == "to" and row["kind"] == "convert"
    return (row[side], row[side + "Instance"],
            row["outputItem" if product else "item"],
            components(row["outputComponents" if product else "components"]))


def restore(history):
    """Restore the native action order from groups with identical payloads."""
    if "operationGroups" not in history:
        return history
    restored = dict(history)
    actions = []
    for group in restored.pop("operationGroups"):
        actions.extend(dict(group["payload"], gt=gt, seq=seq, operation=operation)
                       for gt, seq, operation in group["occurrences"])
    restored["operations"] = sorted(actions, key=lambda row: row["seq"])
    return restored


def transport_check(history, reports):
    report, = [r for r in reports if r["trial"] == history["trial"]]
    assert report["observed"]
    takes = [a for a in history["operations"] if a["kind"] == "take"]
    assert report["withdrawals"] == dict(requests=len(takes), accepted=sum(a["accepted"] for a in takes),
                                         unverified=0, withoutRequest=0)

    def leg(entry):
        return tuple(entry[k] for k in ("from", "fromInstance", "to", "toInstance"))

    actual, recorded = Counter(), Counter()
    for event in history["events"]:
        if event.get("role") in ("hopper", "hopperPull", "hopperPickup"):
            actual[leg(event)] += event["count"]
    for path in report["paths"]:
        totals = Counter()
        for wait in path["waits"]:
            totals[wait["reason"]] += wait["ticks"]
        assert totals == path["observedTicksByReason"]
        transfers = path.get("transfers", [])
        assert path["accepted"] == sum(row["accepted"] for row in transfers)
        for entry in transfers:
            recorded[leg(entry)] += entry["accepted"]
    assert actual == recorded, (actual - recorded, recorded - actual)
    for queue in report["queues"]:
        if "unfinished" in queue:
            assert queue["lastObservedGt"] == history["completedGt"]
            assert queue["unfinished"] == sum(r["count"] for r in history["endingInventory"]
                                               if r["instance"] == queue["instance"])
    return len(report["paths"]), sum(actual.values())


def check(history, summary, original=None):
    flows = history["events"]
    operations = history["operations"]
    facts = history["facts"]
    assert history["semanticRevision"] == summary["semanticRevision"] == "rsl-1.0-draft.3"
    assert history["trial"] == summary["trial"]
    if original is not None:
        for field in ("runId", "candidateId", "profileId", "planId", "specId"):
            assert original[field] == summary[field], field
        trial = original["trials"][summary["trialIndex"]]
        assert trial["slotRequests"] == summary["slotRequests"]
        for key, value in history.items():
            assert trial["history"][key] == value, key
        for sample in summary["readbacks"]:
            assert sample in original["spatialSamples"]
    steps = defaultdict(list)
    sequence = set()
    for collection in (flows, operations, facts):
        assert all(a["seq"] < b["seq"] for a, b in zip(collection, collection[1:]))
        for entry in collection:
            assert entry["seq"] not in sequence
            sequence.add(entry["seq"])
            if "operation" in entry:
                steps[entry["operation"]].append((entry["seq"], entry["step"]))
            if original is not None:
                event = trial["events"][entry["seq"] - 1]
                assert event["seq"] == entry["seq"] and event["gt"] == entry["gt"]
                assert event["data"] == entry, entry["seq"]
                assert event.get("samplePhase", event["phase"]) == entry["phase"]
    for order in steps.values():
        assert [step for _, step in sorted(order)] == list(range(1, len(order) + 1))

    ledger = Counter()
    containers = {entry["instance"]: entry for entry in history["containerInstances"]}
    slot_references = 0
    details = ""
    if "transport" in summary:
        assert len(containers) == len(history["containerInstances"])
        assert all(c["slots"] > 0 for c in containers.values())
        paths, moved = transport_check(history, summary["transport"])
        coverage, = summary["sampleCoverage"]
        assert coverage["complete"] and coverage["eventStreamComplete"]
        assert coverage["timelineBoundaries"] == coverage["expectedBoundaries"] == len(history["samples"])
    linked = defaultdict(list)
    drops = defaultdict(Counter)
    for row in flows:
        linked[row["operation"]].append(row)
        for side in ("from", "to"):
            if side not in row or row[side].startswith(("entity:", "player:", "fixture:")):
                continue
            container = containers[row[side + "Instance"]]
            assert container["holder"] == row[side].rsplit("#", 1)[0]
            if "slots" in container:
                assert 0 <= int(row[side].rsplit("#", 1)[1]) < container["slots"]
                slot_references += 1
            assert container["dimension"] == row[side + "Dimension"]
            assert container["world"] == row[side + "World"]
            assert container["firstObservedGt"] <= row["gt"] <= container["lastObservedGt"]
        if row["kind"] == "drop":
            drops[row["source"]][row["item"]] += row["count"]
        if "from" in row:
            key = endpoint(row, "from")
            assert ledger[key] == row["fromBefore"], (row, ledger[key])
            ledger[key] -= row["count"]
            assert ledger[key] == row["fromAfter"] >= 0, row
        if "to" in row:
            key = endpoint(row, "to")
            if row.get("external") and key not in ledger:
                ledger[key] = row["toBefore"]
            assert ledger[key] == row["toBefore"], (row, ledger[key])
            ledger[key] += row.get("outCount", row["count"])
            assert ledger[key] == row["toAfter"], row
    ending = Counter({(r["holder"], r["instance"], r["item"], components(r["components"])): r["count"]
                      for r in history["endingInventory"]})
    inside = Counter({k: n for k, n in ledger.items() if not k[0].startswith(("fixture:", "player:")) and n})
    assert inside == ending, (inside - ending, ending - inside)

    requests = {}
    for record in summary.get("players", []):
        if record["action"] == "inventory":
            actual = {item["slot"]: item for item in record["inventory"]}
            for item in record["request"]["inventory"]:
                assert item.keys() <= {"id", "slot", "count", "components"}
                received = actual[item["slot"]]
                assert (item["id"], item["count"]) == (received["id"], received["count"])
                assert item.get("components", {}) == received.get("components", {})
    for request in summary["slotRequests"]:
        if request["gt"] < 0:
            continue
        assert request["operation"] not in requests
        requests[request["operation"]] = request
        if original is not None:
            event = trial["events"][request["requestSeq"] - 1]
            assert event["kind"] == "take" and event["data"] == request["request"]
            assert event["actionSeq"] == request["actionSeq"] and event["gt"] == request["gt"]
            assert event.get("player") == (request["name"] if request["recipient"] == "player" else None)
    for action in operations:
        if action["kind"] == "take":
            request = requests.pop(action["operation"])
            assert action["requestSeq"] == request["requestSeq"]
            assert action["result"] == request["outcome"]
            assert action["accepted"] == int(request["outcome"] == "TRANSFERRED")
        if action["kind"] in ("hopper", "hopperPull", "hopperPickup", "take", "merge", "dispense", "pickup"):
            assert action["accepted"] == sum(x["count"] for x in linked[action["operation"]]), action
        if action["kind"] == "furnace":
            roles = [r["role"] for r in linked[action["operation"]]]
            assert roles == [action["role"]] + (["byproduct"] if "byproductAfter" in action else [])
        if action["kind"] == "merge" and action["accepted"]:
            leg, = linked[action["operation"]]
            assert action["sameComponents"] and leg["to"] == action["survivor"]
            assert action["sourceBefore"]["count"] - action["accepted"] == action["remaining"]
            assert action["sourceAfter"]["count"] == action["remaining"]
            assert action["targetBefore"]["count"] + action["accepted"] == action["targetAfter"]["count"]
        if action["kind"] == "dispense" and action["accepted"]:
            flow, = linked[action["operation"]]
            assert flow["role"] == action["result"]
            assert flow["to"] == action["output"]["holder"]
            assert flow["from"].endswith("#" + str(action["selected"]))
            assert action["attempts"][-1]["result"] == "SUCCESS"
        if action.get("throughGt") is not None:
            assert action["attempted"] is False
            assert action["samples"] == action["throughGt"] - action["gt"] + 1
        if action.get("reason") == "NO_INPUT":
            assert action["queued"] == 0
    assert not requests
    children = {r["uuid"] for r in facts if r["kind"] == "child"}
    births = {r["uuid"] for r in facts if r["kind"] == "naturalSpawn"}
    assert not children & births
    for settlement in (r for r in facts if r["kind"] == "settled"):
        assert settlement["drops"] == drops.pop(settlement["uuid"], Counter())
        assert settlement["empty"] == (not settlement["drops"])
        assert all(r["source"] == settlement["uuid"] and r["seq"] < settlement["seq"]
                   for r in linked[settlement["operation"]])
    assert not drops
    if "transport" in summary:
        slots = sum(c["slots"] for c in containers.values())
        details = (f", {len(containers)} instances, {slots} slots, {slot_references} slot references,"
                   f" paths={paths}, hopper units moved={moved}")
    print(summary["test"], summary["runId"], summary["status"], len(flows), "flows,",
          len(operations), "operations,", len(history["gaps"]), "gaps,", sum(ending.values()), "items at end" + details)


def verify_cases(base, original):
    for name in CASES:
        summary = read(base / name / "summary.json")
        history = restore(read(base / name / "history.json"))
        if base != BASE:
            prior = read(BASE / name / "summary.json")
            assert prior["runId"] != summary["runId"]
            for key in ("test", "designId", "specId", "profileId", "planId", "status"):
                assert summary[key] == prior[key], key
        raw = None
        if original is not None:
            folder = original / name / "out" / "runs" / summary["runId"]
            raw = read(folder / "observations.json")
            report = read(folder / "report.json")
            for field in ("status", "test", "designId", "checks", "diagnostics", "measurementOnly", "complete"):
                assert summary[field] == report[field], field
            for field in ("minecraft", "seed", "injections", "chunkCommands"):
                assert summary[field] == raw[field], field
            assert summary.get("players", []) == raw["players"]
            assert summary["drives"] == raw["trials"][summary["trialIndex"]]["driveReadbacks"]
            if "transport" in summary:
                assert summary["transport"] == report["transport"]
                assert summary["sampleCoverage"] == report["sampleCoverage"]
        check(history, summary, raw)


if __name__ == "__main__":
    from tower import check_tower, extract
    parser = argparse.ArgumentParser()
    parser.add_argument("--original", type=Path, help="original kit02 and kit04 case folders")
    parser.add_argument("--kit05-original", type=Path, help="original kit05 case folders")
    parser.add_argument("--tower", type=Path, help="original tower observations.json")
    args = parser.parse_args()
    print("kit02 / kit04")
    verify_cases(BASE, args.original)
    print("kit05")
    verify_cases(BASE / "kit05", args.kit05_original)
    tower = read(BASE / "tower.json")
    if args.tower:
        assert extract(read(args.tower)) == tower
    check_tower(tower)
