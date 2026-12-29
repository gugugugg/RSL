"""Run the complete logic acceptance suite for one unpacked distribution."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path
import subprocess
import sys

from replay import HERE, NATIVE, STATIC, read, require


# With the shared queue each game process acquires a slot separately. Compilation can overlap.
BATCHES = (
    (("counter", "--suite", "counter"), ("adverse", "--suite", "adverse")),
    (("media", "--suite", "media"), ("protocol", "--suite", "protocol", "connectors")),
    (("a03", "--suite", "adder", "state", "logic"), ("startup", "--suite", "startup")),
    (("static", "--mode", "static"),),
)


def run(script, *args):
    return subprocess.run([sys.executable, "-B", HERE/script, *args],
                          env=dict(os.environ,PYTHONUTF8="1")).returncode


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bundle", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("--lane", type=Path, help="Queue each game server separately through this launcher")
    parser.add_argument("--java", type=Path)
    parser.add_argument("--gather", action="store_true", help="Assemble and verify already completed suites")
    args = parser.parse_args()
    bundle, root = args.bundle.resolve(), args.work.resolve()
    java = ["--java", args.java.resolve()] if args.java else []
    queue = ["--lane", args.lane.resolve()] if args.lane else []
    groups = [root/item[0] for batch in BATCHES for item in batch]

    def launch(batch):
        errors = []
        for folder, *selection in batch:
            if run("replay.py", bundle, root/folder, *selection, *java, *queue):
                errors.append(folder)
        return errors

    if not args.gather:
        with ThreadPoolExecutor(max_workers=len(BATCHES) if queue else 1) as pool:
            problems = [folder for errors in pool.map(launch, BATCHES) for folder in errors]
        if problems:
            print("See the logs and summary.json in", ", ".join(problems))
            return 1

    merged = root/"combined"
    if run("combine.py", bundle, merged, *groups):
        return 1
    require(read(merged/"records.json")["runs"].keys()==NATIVE.keys(), "missing native cases")
    require(read(merged/"static.json")["cases"].keys()==STATIC.keys(), "missing static cases")
    archive = merged/"records.zip"
    if run("archive.py", "create", merged/"records.json", archive):
        return 1
    return run("archive.py", "verify", bundle, root/"offline", "--archive", archive, *java)


if __name__=="__main__":
    sys.exit(main())
