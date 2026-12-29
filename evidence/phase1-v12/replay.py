"""Recompute recorded reports with the selected kit, without starting the game."""
import argparse
from collections import Counter
import json
import os
from pathlib import Path
import subprocess
from zipfile import ZipFile


def invoke(kit, folder):
    result = subprocess.run(
        [str(kit / "rsl.bat"), "test", "--blueprint", str(folder / "candidate.rsbp"),
         "--report", str(folder / "report.json"), "--json"],
        cwd=kit, capture_output=True, env=dict(os.environ, RSL_LIBRARY=str(kit / "library")))
    if result.stderr:
        (folder / "cli.log").write_bytes(result.stderr)
    return result.returncode, json.loads(result.stdout.decode("utf-8-sig"))


def save(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def review(kit, output, source):
    output.mkdir(exist_ok=False, parents=True)
    index = json.loads((source / "实测索引.json").read_text(encoding="utf-8-sig"))
    manifest = json.loads((kit / "manifest.json").read_text(encoding="utf-8-sig"))
    replayed, controls = [], []
    codes = {"PASS": 0, "FAIL": 1, "ERROR": 2, "INCONCLUSIVE": 3, "MEASURE": 0}
    totals = Counter()
    with ZipFile(source / "复核材料.zip") as data:
        for row in index["runs"]:
            folder = output / ("%03d" % (len(replayed) + 1))
            folder.mkdir()
            for name in ("candidate.rsbp", "observations.json", "scenario.json", "report.json"):
                (folder / name).write_bytes(data.read(row["folder"] + "/" + name))
            expected = json.loads((folder / "report.json").read_text(encoding="utf-8-sig"))
            status = expected.get("status", "MEASURE")
            assert expected["runId"] == row["runId"] and status == row["status"], row
            if status == "MEASURE":
                assert expected["measurementOnly"] and "status" not in expected, row
            code, actual = invoke(kit, folder)
            save(folder / "recomputed.json", actual)
            assert (code, actual) == (codes[status], expected), (row["folder"], code, actual.get("message"))
            totals[status] += 1
            replayed.append(dict(folder=row["folder"], runId=row["runId"], status=status,
                                 exit=code, sameReport=True))
            print(row["test"], status, row["runId"], flush=True)
            if status == "MEASURE" or (status == "FAIL" and totals[status] == 1):
                # Check an edited copy. Keep the original evidence and first recomputation intact.
                copy = folder / "forged"
                copy.mkdir()
                for name in ("candidate.rsbp", "observations.json", "scenario.json"):
                    (copy / name).write_bytes((folder / name).read_bytes())
                save(copy / "report.json", dict(expected, status="PASS"))
                exit_code, rejected = invoke(kit, copy)
                save(copy / "response.json", rejected)
                assert exit_code == 2 and rejected.get("status") == "ERROR", rejected
                assert "status" in rejected.get("message", ""), rejected
                controls.append(dict(runId=row["runId"], original=status, inserted="PASS",
                                     exit=exit_code, response=rejected))
    assert dict(totals) == index["statusCounts"], totals
    assert len(controls) == totals["MEASURE"] + 1 and len({r["runId"] for r in replayed}) == len(replayed)
    save(output / "verification.json", dict(build=manifest["build"], statusCounts=dict(totals),
                                            replayed=replayed, editedReports=controls))
    print(len(replayed), "reports matched,", len(controls), "edited verdicts rejected", dict(totals))


if __name__ == "__main__":
    options = argparse.ArgumentParser(description=__doc__)
    options.add_argument("kit", type=Path)
    options.add_argument("output", type=Path)
    args = options.parse_args()
    review(args.kit.resolve(), args.output.resolve(), Path(__file__).resolve().parent)

