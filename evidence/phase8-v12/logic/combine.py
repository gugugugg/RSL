"""Combine completed suites from one installation and re-read the original observations."""
import argparse
import json
from pathlib import Path

import replay as checks


def reference(p):
    root = checks.HERE.parents[2]
    return p.relative_to(root).as_posix() if p.is_relative_to(root) else p.as_posix()


def native(label, summary, folder, bundle):
    directory = (folder / summary["report"]).parent
    report = checks.read(directory / "report.json")
    raw = checks.read(directory / "observations.json")
    build = checks.read(folder / (label + ".build.json"))
    for field in ("specId", "candidateId", "runId"):
        checks.require(raw[field] == report[field] == summary[field], f"{label} inconsistent {field}")
        if field != "runId":
            checks.require(build[field] == raw[field], f"{label} changed after compilation")
    checks.require(report["status"] == checks.NATIVE[label] == summary["status"], f"{label} wrong verdict")
    model = folder / (label + ".rsbp.files") / "ir" / "physical.json"
    sample = checks.measured(label, report, raw, model)
    if label == "Direct":
        proof = checks.read(folder / "replacement.json")
        rejection = proof["changedUpstream"]
        checks.require(rejection["recordedRun"] == report["runId"], "wrong wiring archive")
        sample["changedUpstream"] = rejection
    checks.require(json.loads(json.dumps(sample)) == summary["detail"], f"{label} observations changed")
    record = dict(bundle=bundle, status=report["status"], expected=checks.NATIVE[label],
                  candidateId=report["candidateId"], specId=report["specId"], runId=report["runId"],
                  profileId=report["profileId"], evidence=reference(directory), verdict="report.json",
                  advancedGt=raw["advancedGt"], installed=len(raw["cells"]), observations=sample)
    if "truthCoverage" in report:
        record["truthCoverage"] = report["truthCoverage"]
    initial = [rule["initialState"] for rule in report.get("obligations", ()) if rule.get("initialState")]
    if initial:
        record["initialState"] = initial[0]
    return record


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("bundle", type=Path)
    p.add_argument("destination", type=Path)
    p.add_argument("suites", nargs="+", type=Path)
    args = p.parse_args()
    dist = args.bundle.resolve()
    bundle = checks.bundle_info(dist)
    index = dict(location=dist.as_posix(), **bundle)
    runs, static = {}, {}
    holder = None
    for folder in args.suites:
        folder = folder.resolve()
        checks.require(checks.read(folder / "bundle.json") == index, f"different installation in {folder}")
        for label, row in checks.read(folder / "summary.json").items():
            checks.require(row.get("matched"), f"{label} has not met its criteria in {folder}")
            if label in checks.STATIC:
                build = checks.read(folder / (label + ".build.json"))
                checks.require(build["status"] == row["status"], f"{label} changed verdict")
                artifact = folder / (label + (".logic.json" if label in checks.LOGIC_ONLY else ".rsbp"))
                verified = checks.static_result(label, build, artifact)
                for field, value in verified.items():
                    checks.require(row[field] == json.loads(json.dumps(value)), f"{label} changed {field}")
                static[label] = dict(row, bundle=dist.name, directory=reference(folder))
            else:
                runs[label] = native(label, row, folder, dist.name)
                if label == "Direct":
                    holder = checks.read(folder / "replacement.json")
    dest = args.destination.resolve()
    dest.mkdir(parents=True, exist_ok=True)
    if runs:
        checks.write(dest / "records.json", dict(format="rsl.logic-evidence/1", installation=bundle, runs=runs))
    if static:
        checks.write(dest / "static.json", dict(installation=bundle, cases=static))
    if holder:
        checks.write(dest / "replacement.json", holder)
    print(f'{len(runs)}/{len(checks.NATIVE)} native and {len(static)}/{len(checks.STATIC)} static cases')
    pending = (checks.STATIC.keys() | checks.NATIVE.keys()) - static.keys() - runs.keys()
    if pending:
        print("Not included in this selection", ", ".join(sorted(pending)))


if __name__ == "__main__":
    main()
