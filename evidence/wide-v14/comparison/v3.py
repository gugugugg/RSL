"""Run the same project through normal CLI trials and explicitly separated diagnostic controls."""
from pathlib import Path
import argparse
import json
import os
import shutil
import subprocess
import sys


def read(path):
    return json.loads(path.read_bytes())


def main():
    p = argparse.ArgumentParser()
    p.add_argument("kit", type=Path)
    p.add_argument("work", type=Path)
    p.add_argument("steps", nargs="+")
    p.add_argument("--classes", type=Path, help="Optional read-only comparison classes for development builds")
    args = p.parse_args()
    kit, work = args.kit.resolve(), args.work.resolve()
    project = work / "project"
    cli = kit / ("rsl.bat" if os.name == "nt" else "rsl")
    javabin = Path(os.environ["JAVA_HOME"]) / "bin"
    classes = work / "classes"
    cp = str(classes) + os.pathsep + str(kit / "tools" / "lib" / "*")
    here = Path(__file__).resolve().parent

    def run(name, command):
        print(name, flush=True)
        with (work / (name + ".stderr")).open("wb") as err:
            result = subprocess.run(command, stdout=subprocess.PIPE, stderr=err)
        (work / (name + ".json")).write_bytes(result.stdout)
        if not result.stdout or not result.stdout.lstrip().startswith(b"{"):
            raise RuntimeError((name, result.returncode, (work / (name + ".stderr")).read_text(errors="replace")[-600:]))
        data = json.loads(result.stdout)
        print({k: data[k] for k in ("status", "runId", "advancedGt", "message", "specId") if k in data}, flush=True)
        return data

    def tool(label, operation, *params):
        return run(label, [str(cli), operation, *map(str, params), "--project", str(project), "--json"])

    def control(label, op, master, *params):
        src = Path(read(work / (master + ".json"))["report"]).parent
        return run(label, [str(javabin / "java"), "-Xmx2300m", "-XX:ActiveProcessorCount=2",
                           "-Dfile.encoding=UTF-8", f"-Drsl.home={kit}", "-cp", cp,
                           "dev.rsl.tools.ObservationFault", op, str(project), str(src), *params])

    for step in args.steps:
        if step == "prepare":
            work.mkdir(parents=True, exist_ok=False)
            shutil.copytree(kit / "examples" / "logic-lab", project)
            for name, test, controls in [("mail", "bench.slot.Issue", []),
                                         ("onTime", "bench.delay.Boundary", []),
                                         ("late", "bench.delay.Boundary", ["--test-parameters", '{"late":true}'])]:
                built = tool("build-" + name, "compile", "--test", test, *controls)
                if built.get("status") != "STATIC_OK":
                    raise ValueError((name, built.get("message")))
        elif step == "prepare-lock":
            mailbox = project / "src" / "Mailbox.rsl"
            text = mailbox.read_text(encoding="utf-8")
            closed = text[text.index("testbench Issue for "):].replace("testbench Issue for ", "testbench Closed for ", 1)
            if "drive dut.busy = false" not in closed or "testbench Closed for " in text:
                raise ValueError("Use an unmodified copy of the mailbox test")
            closed = closed.replace("drive dut.busy = false", "drive dut.busy = true", 1)
            with mailbox.open("a", encoding="utf-8") as out:
                out.write("\n" + closed)
            built = tool("build-locked", "compile", "--test", "bench.slot.Closed")
            if built.get("status") != "STATIC_OK":
                raise ValueError(built.get("message"))
        elif step in ("mail", "onTime", "late", "locked"):
            b = read(work / ("build-" + step + ".json"))
            result = tool(step, "test", "--blueprint", b["blueprint"], "--spec-id", b["specId"],
                          "--offline", "--results", work / "trials")
            if "runId" not in result:
                raise ValueError((step, result.get("message")))
        elif step == "helper":
            classes.mkdir(exist_ok=True)
            subprocess.run([str(javabin / "javac"), "-J-Xmx192m", "-encoding", "UTF-8", "-proc:none",
                            "-cp", cp, "-d", str(classes), str(here / "ObservationFault.java")], check=True)
        elif step == "swap":
            control(step,step,"mail","request","datum")
        elif step == "wire":
            control(step,step,"mail","last")
        elif step == "gap":
            control(step,step,"mail")
        elif step in ("read", "reread"):
            reports = []
            for n in ("mail", "onTime", "late", "swap", "wire", "locked"):
                if (work / (n + ".json")).is_file():
                    reports.append(read(work / (n + ".json"))["report"])
            command = [sys.executable, "-B", str(here / "replay.py"), "--kit", str(kit), "--java", str(javabin / "java"),
                       "--project", str(project)]
            if args.classes:
                command.extend(["--classes", str(args.classes.resolve())])
            if step == "reread":
                source = project / "src" / "Mailbox.rsl"
                old = source.read_bytes()
                changed = old.replace(b"(take ? datum : last)", b"(take ? !datum : last)", 1)
                if changed == old or b"testbench Closed for " not in old:
                    raise ValueError("Use the prepared disposable project")
                report = read(work / "wire.json")
                output = work / "reread"
                try:
                    source.write_bytes(changed)
                    subprocess.run([*command, "--scratch", str(output), "--reports", report["report"]], check=True)
                finally:
                    source.write_bytes(old)
                name = report["runId"] + ".json"
                if read(work / "views" / name) != read(output / name):
                    raise ValueError("The archived explanation changed")
                (work / "reread.json").write_text(json.dumps({
                    "runId": report["runId"], "test": "bench.slot.Issue",
                    "sourceChanged": "take ? datum : last -> take ? !datum : last",
                    "sameSummaryRowsAndTraces": True, "restored": source.read_bytes() == old
                }, indent=2), encoding="utf-8")
                continue
            subprocess.run([*command, "--scratch", str(work / "views"), "--summary", str(work / "summary.json"),
                            "--reports", *reports], check=True)
            if (work / "gap.json").is_file():
                subprocess.run([*command, "--scratch", str(work / "gap-view"), "--summary", str(work / "gap-summary.json"),
                                "--reports", read(work / "gap.json")["report"]], check=True)
        else:
            raise ValueError(step)


if __name__ == "__main__":
    main()
