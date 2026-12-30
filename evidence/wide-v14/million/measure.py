"""Run one compiler process, collecting its peak working set and the on-disk receipt."""
import argparse
import json
import os
from pathlib import Path
import subprocess
import time

import psutil


p = argparse.ArgumentParser()
p.add_argument("kit", type=Path)
p.add_argument("project", type=Path)
p.add_argument("out", type=Path)
p.add_argument("--span", type=int, required=True)
p.add_argument("--parent", type=Path)
p.add_argument("--heap", default="6g")
p.add_argument("--processors", type=int, default=4)
args = p.parse_args()
out = args.out.resolve()
out.mkdir(parents=True, exist_ok=False)
budget = out / "budget.json"
budget.write_text('{"work":50000000}\n', encoding="ascii")
command = [str(args.kit.resolve() / ("rsl.bat" if os.name == "nt" else "rsl")),
           "compile", "--project", str(args.project.resolve()), "--entry", "bench.physical.Unified",
           "--budget", "@"+str(budget), "--json"]
if args.parent:
    command += ["--incremental-from", str(args.parent.resolve(strict=True))]
vm = (f"-Xmx{args.heap} -XX:ActiveProcessorCount={args.processors} "
      f"-Drsl.sliceSections={args.span} -Xlog:gc:file=gc.log")
env = dict(os.environ, JAVA_TOOL_OPTIONS=vm)
start = time.perf_counter()
peaks = {}
with (out / "compile.json").open("wb") as raw, (out / "stderr.txt").open("wb") as errors:
    with psutil.Popen(command, cwd=out, env=env, stdout=raw, stderr=errors) as task:
        while task.poll() is None:
            try:
                for proc in [task, *task.children(recursive=True)]:
                    if proc.name().lower() in ("java.exe", "java"):
                        info = proc.memory_info()
                        prev = peaks.get(proc.pid, 0)
                        peaks[proc.pid] = max(prev, info.rss, getattr(info, "peak_wset", 0))
            except psutil.NoSuchProcess:
                pass
            time.sleep(.5)
elapsed = round(time.perf_counter()-start, 3)
result = dict(command=command, options=vm, seconds=elapsed, exitCode=task.returncode,
              peakWorkingSetBytes=max(peaks.values(), default=None), processPeaks=peaks)
summary = out / "measurement.json"
summary.write_text(json.dumps(result, indent=2), encoding="utf8")
if task.returncode != 0:
    print((out / "stderr.txt").read_text(encoding="utf8", errors="replace")[-1300:])
    print((out / "compile.json").read_text(encoding="utf8")[:1200])
    raise SystemExit(task.returncode)
response = json.loads((out / "compile.json").read_text(encoding="utf8"))
assert response["status"] == "STATIC_OK", response.get("status")
for key in ("candidateId", "blueprint", "cells", "status", "budget", "incremental", "materialization"):
    if key in response:
        result[key] = response[key]
assert result["cells"] == 1365811 and peaks
summary.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf8")
print(summary, result["candidateId"], elapsed, result["peakWorkingSetBytes"])
