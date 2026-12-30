"""Export, inspect and reopen one R16 run through the packaged SDK, without a second world."""
from pathlib import Path
import argparse, gzip, io, json, os, re, sys, time, zipfile


def main():
    p = argparse.ArgumentParser(description=__doc__)
    for k in ("kit", "sample", "out"):
        p.add_argument(k, type=Path)
    p.add_argument("--phase", choices=["export", "check", "open", "all"], default="all")
    args = p.parse_args()
    kit, sample, out = (x.resolve() for x in (args.kit, args.sample, args.out))
    out.mkdir(parents=True, exist_ok=True)
    package = out / "R16-sample.rsproj"
    dest = out / "R16 迁入"
    sys.path.insert(0, str(kit / "sdk/python"))
    from rsl import Client
    cmd = ["java", "-Xmx6g", "-XX:ActiveProcessorCount=4", "-cp", str(kit/"tools/lib/*"),
           "dev.rsl.tools.Main"]

    def dump(name, value):
        (out / (name + ".json")).write_text(json.dumps(value, ensure_ascii=False, indent=2)+"\n", encoding="utf-8")

    def call(name, op, **params):
        print("start", op, flush=True)
        clock = time.monotonic()
        with Client(cmd, mcp=True) as c:
            result = c.call(op, params)
        elapsed = round(time.monotonic() - clock, 3)
        dump(name, result)
        dump(name + "-elapsed", {"operation":op, "seconds": elapsed})
        print("finished", name, elapsed, result.get("status"), result.get("verdict"), flush=True)
        return result

    def configure(state):
        os.environ.update(RSL_STATE_HOME=str(state), RSL_JOBS=str(state / "jobs"), RSL_LIBRARY=str(kit / "library"))

    b = json.loads((sample / "compile.json").read_text(encoding="utf-8-sig"))
    trial, = [t for t in (sample/"trials").glob("run-*") if t.is_dir()]
    if args.phase in ("all", "export"):
        configure(sample/"state")
        call("export", "project_export", project=str(sample/"project"), blueprint=b["blueprint"],
             specId=b["specId"], runs=[str(trial)], out=str(package))
    if args.phase in ("all", "check"):
        # Inspect logical contents, including large JSON; read entries to EOF so ZIP also checks their CRC.
        found = set()
        with zipfile.ZipFile(package) as archive:
            files = archive.infolist()
            for entry in files:
                name = entry.filename
                if name.startswith("/") or ".." in Path(name).parts or "\\" in name:
                    raise ValueError(name)
                if re.search(r"(?i)(?:^|/)(?:\.lab|world|\.engine|\.git)(?:/|$)|evidence\.rsi$", name):
                    raise ValueError(name)
                def scan(stream, label):
                    tail = b""
                    while True:
                        block = stream.read(1024*1024)
                        if not block:
                            break
                        data = tail + block
                        if any(mark in data for mark in (b":\\", b":/Projects/", b"/.lab/", b"\\.lab\\", b"/Users/")):
                            found.add(label)
                        tail = data[-24:]
                with archive.open(entry) as stream:
                    if name.endswith(".rsbp"):
                        with zipfile.ZipFile(io.BytesIO(stream.read())) as blueprint:
                            for section in blueprint.infolist():
                                with blueprint.open(section) as payload:
                                    if section.filename.endswith(".bin"):
                                        while payload.read(1024*1024):
                                            pass  # Packed numeric cell data. Check CRC only.
                                    else:
                                        scan(payload, name + "/" + section.filename)
                    elif name.endswith(".rsev"):
                        with gzip.GzipFile(fileobj=stream) as payload:
                            scan(payload, name)
                    else:
                        scan(stream, name)
        checked = {"members":len(files), "bytes":package.stat().st_size, "expanded":sum(i.file_size for i in files),
                   "crc":"PASS", "localPathHits":sorted(found)}
        dump("checked", checked)
        print(checked, flush=True)
        if found:
            raise ValueError("inspect possible host paths before release")
    if args.phase in ("all","open"):
        configure(out/"fresh-state")
        imported = call("import", "project_import", archive=str(package), out=str(dest))
        assert imported["specId"] == b["specId"]
        review = call("review", "acceptance_review", project=str(dest), blueprint=str(dest/imported["blueprint"]),
                      specId=imported["specId"], reports=[trial.name])
        assert review["status"] == "PASS" and review["freshRuns"] == 0
        page = call("comparison", "design_diagnose", project=str(dest), report=trial.name,
                    view="explain", section="comparison", limit=10)
        print("compared",page.get("verified"),page.get("comparisonSummary",{}).get("counts"), flush=True)
        assert page["verified"] and page["verdict"] == "PASS"


if __name__ == "__main__":
    main()
