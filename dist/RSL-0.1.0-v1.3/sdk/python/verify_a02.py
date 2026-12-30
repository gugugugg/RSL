"""Read TwinDelay evidence from two fresh Java processes and compare the returned data."""

import argparse
import json
from pathlib import Path
from zipfile import ZipFile

from rsl import Client


def capture(mode, args):
    output = args.out / mode / args.blueprint.parent.name if args.split else args.out
    with Client(args.command, mcp=mode == "mcp", journal=output / f"{mode}-messages.jsonl") as client:
        if mode == "mcp":
            names = {tool["name"] for tool in client.tools()}
            missing = {"design_query", "trace_read", "source_locate"} - names
            if missing:
                raise RuntimeError(f"Missing tools: {sorted(missing)}")
        query = client.design_query(args.blueprint, report=args.report, port="outB")
        trace = client.trace_read(args.report, port="outB", start=0, end=12)
        partial = client.trace_read(args.report,port="outB",start=0,end=12,offset=5,limit=7)
        if partial["samples"] != trace["samples"][5:12] or partial["next"] != 12:
            raise ValueError("Trace page differs from full data")
        source = client.source_locate(args.blueprint, instance="b.path.bed", pos=[2, 1, 0])
        record = {"pid": client.pid, "transport": client.mode, "design_query": query,
                  "trace_read": trace, "trace_page": partial, "source_locate": source}
        (output / f"{mode}-results.json").write_text(
            json.dumps(record, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        with ZipFile(args.blueprint) as blueprint:
            manifest = json.loads(blueprint.read("manifest.json"))
        report = json.loads(args.report.read_text(encoding="utf-8-sig"))
        if query.get("candidateId") != manifest["candidateId"]:
            raise ValueError(f"{mode} candidate does not match the selected blueprint")
        historical = query.get("historicalOnly", False)
        if historical and query.get("status") != "HISTORICAL":
            raise ValueError(f"{mode} unmarked historical evidence")
        for key in ("candidateId", "specId", "status"):
            field = "historicalStatus" if key == "status" and historical else key
            if not query.get(field) or query[field] != report[key]:
                raise ValueError(f"{mode} design_query does not match report field {key}")
        if trace["runId"] != report["runId"] or trace["specId"] != query["specId"]:
            raise ValueError(f"{mode} trace references a different run or specification")
        if any(item["candidateId"] != query["candidateId"] for item in (trace, source)):
            raise ValueError(f"{mode} trace or cell references another candidate")
        expected = [(gt, phase) for gt in range(13) for phase in ("pre", "post")]
        if [(row["gt"], row["phase"]) for row in trace["samples"]] != expected:
            raise ValueError(f"{mode} missing or reordered boundary samples")
        rise = next(row for row in trace["samples"] if row["value"] > 0)
        if rise["phase"] != "pre" or rise["gt"] != report["observedEdges"].get("default/outB/firstRise",report["observedEdges"].get("default.outB.firstRise")):
            raise ValueError(f"{mode} sampled edge does not match the report")
        if source["machinePos"] != {"x": 2, "y": 1, "z": 2} or source["sources"]["delay"]["path"] != "b.tail":
            raise ValueError(f"{mode} source_locate did not identify the B-lane repeater and argument")
        if query["diagnostics"] != report["diagnostics"]:
            raise ValueError(f"{mode} diagnostics differ from report")
        return record


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--blueprint", type=Path, required=True)
    parser.add_argument("--report", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--split", action="store_true", help="Group files by transport and candidate folder")
    parser.add_argument("--command", nargs=argparse.REMAINDER,
                        help="Local executable and arguments before serve or mcp. Put this option last.")
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    sdk = capture("sdk", args)
    mcp = capture("mcp", args)
    for key in ("design_query", "trace_read", "source_locate", "trace_page"):
        if sdk[key] != mcp[key]:
            raise ValueError(f"Responses differ for {key}. See {args.out}")
    print(json.dumps({"candidateId": sdk["design_query"]["candidateId"],
                      "specId": sdk["design_query"]["specId"],
                      "status": sdk["design_query"]["status"],
                      **{k: sdk["design_query"][k] for k in ("historicalStatus", "historicalOnly")
                         if k in sdk["design_query"]},
                      "sdkPid": sdk["pid"], "mcpPid": mcp["pid"], "matched": True},
                     ensure_ascii=False))


if __name__ == "__main__":
    main()
