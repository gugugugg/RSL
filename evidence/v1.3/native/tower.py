"""Project the tower's actual same-slot dispenser pairs out of a native journal."""
from collections import Counter, defaultdict


def extract(raw):
    trial = raw["trials"][0]
    history = trial["history"]
    data = {k: raw[k] for k in ("runId", "designId", "specId", "profileId", "semanticRevision")}
    data.update(trial=trial["id"], completedGt=history["completedGt"], gaps=history["gaps"],
                machines=[], transitions=[], groups=[],
                columns=["machine", "operation", "conversionSeq", "dispenseSeq"])
    groups = defaultdict(list)
    flows = defaultdict(list)
    for flow in history["events"]:
        if flow.get("machine") == "minecraft:dispenser":
            flows[flow["operation"]].append(flow)
    for action in history["operations"]:
        if action["kind"] != "dispense":
            continue
        conversion, = flows.pop(action["operation"])
        for row in [conversion, action]:
            assert trial["events"][row["seq"] - 1]["data"] == row
        before, after = action["sourceBefore"], action["sourceAfter"]
        assert action["accepted"] == conversion["count"] == conversion["outCount"] == 1
        assert conversion["kind"] == "convert" and conversion["mapping"] == "inherit"
        assert (conversion["step"], action["step"]) == (1, 2)
        assert action["gt"] == conversion["gt"] and action["result"] == conversion["role"]
        assert action["delivery"] == "RELOADED" and action["output"] == after
        assert action["from"] == action["to"] == conversion["from"] == conversion["to"] == before["holder"] == after["holder"]
        assert before["instance"] == after["instance"] == conversion["fromInstance"] == conversion["toInstance"]
        assert action["world"] == conversion["fromWorld"] == conversion["toWorld"] == before["world"] == after["world"]
        assert before["count"] == conversion["fromBefore"] == conversion["toAfter"] == after["count"] == 1
        assert conversion["fromAfter"] == conversion["toBefore"] == 0
        assert (before["item"], before["components"]) == (conversion["item"], conversion["components"])
        assert (after["item"], after["components"]) == (conversion["outputItem"], conversion["outputComponents"])
        machine = {k: action[k] for k in ("from", "selected", "world", "targetWorld", "dimension")}
        machine["instance"] = before["instance"]
        change = {k: action[k] for k in ("targetBefore", "targetAfter", "attempts", "result", "delivery")}
        change.update({k: conversion[k] for k in ("item", "components", "outputItem", "outputComponents")})
        for key, entry in (("machines", machine), ("transitions", change)):
            if entry not in data[key]:
                data[key].append(entry)
        group = action["gt"], data["transitions"].index(change)
        groups[group].append([data["machines"].index(machine), action["operation"], conversion["seq"], action["seq"]])
    assert not flows
    for (gt, transition), pairs in groups.items():
        data["groups"].append(dict(gt=gt, transition=transition, pairs=pairs))
    return data


def check_tower(data):
    counts = Counter()
    actions, seen, prior = set(), set(), {}
    for group in data["groups"]:
        gt = group["gt"]
        assert 0 <= gt <= data["completedGt"]
        change = data["transitions"][group["transition"]]
        assert change["attempts"][-1]["result"] == "SUCCESS"
        assert change["attempts"][-1]["kind"] == change["result"]
        assert change["attempts"][-1]["targetAfter"] == change["targetAfter"]
        assert change["targetBefore"]["source"] != change["targetAfter"]["source"]
        assert {i for i, *_ in group["pairs"]} == set(range(len(data["machines"])))
        for machine, operation, conversion_seq, dispense_seq in group["pairs"]:
            entry = data["machines"][machine]
            assert entry["from"].endswith("#" + str(entry["selected"]))
            assert operation not in actions and conversion_seq < dispense_seq
            assert not {conversion_seq, dispense_seq} & seen
            actions.add(operation)
            seen.update([conversion_seq, dispense_seq])
            if machine in prior:
                assert prior[machine] == (change["item"], change["components"])
            prior[machine] = change["outputItem"], change["outputComponents"]
            counts[change["result"]] += 1
    print("Tower", data["runId"], len(data["groups"]), "groups,", len(actions), "pairs,", dict(counts))
