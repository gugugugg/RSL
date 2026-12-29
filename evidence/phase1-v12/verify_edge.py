"""Check one real run and remove just one contact reading from a separate offline copy."""
import shutil
import zipfile
from pathlib import Path
from verify_projects import arguments, invoke, read, save

def test():
    kit, out, native = arguments()
    prior = Path(__file__).resolve().parent.parent / "gap-v12"
    (out / "src").mkdir()
    with zipfile.ZipFile(prior / "复核材料.zip") as archived:
        (out / "rsl.toml").write_bytes(archived.read("cases/oknone/rsl.toml"))
        code = archived.read("cases/oknone/src/rack.rsl").decode("utf-8-sig").replace("\r\n", "\n")
    sample = kit / "examples/twin"
    shutil.copyfile(sample / "rsl.lock", out / "rsl.lock")
    shutil.copytree(sample / "profiles", out / "profiles")
    code = code.replace("span: Duration = 2rt", "span: Duration")
    code = code.split("        wait 10gt")[0] + """        wait 3gt
        let edge = firstRise(dut.arrival)
        let keepLow = match edge { Ok(found) => found == None, Err(gap) => true }
        drive dut.start = !keepLow
        wait 7gt
        report firstRise(dut.arrival)
        report edge
        report dut.arrival.lastChange
        report dut.arrival.history(0gt..=3gt)
        expect true || firstRise(dut.arrival) == 2gt
        expect match firstRise(dut.arrival) { Ok(value) => value == None, Err(gap) => true }
        expect keepLow
        expect !(edge != Ok(None))
        expect firstFall(dut.arrival) == Ok(None)
    }
}
"""
    (out / "src/rack.rsl").write_text(code, encoding="utf-8")
    save(out / "required.json", {"span": "2rt"})
    a = invoke(kit, out, out, "build", "compile", "--test", "Arrival", "--parameters", "@required.json",
               "--out", out / "build")
    assert "blueprint" in a, a
    if not native:
        return
    b = invoke(kit, out, out, "live", "test", "Arrival", "--blueprint", a["blueprint"],
               "--offline", "--results", out / "runs")
    assert b.get("status") == "PASS" and b["specId"] == a["specId"], (a["specId"], b)
    print("complete", b["runId"], b["status"], flush=True)
    folder = Path(b["report"]).parent
    broken = out / "offline-copy"
    original = read(folder / "observations.json")
    row, = [s for s in original["trials"][0]["samples"] if s["gt"] == 1 and s["phase"] == "post"]
    del row["values"]["arrival"]
    save(broken / "observations.json", original)
    shutil.copyfile(folder / "scenario.json", broken / "scenario.json")
    c = invoke(kit, out, out, "replay", "test", "--blueprint", a["blueprint"], "--report", broken / "report.json")
    assert c.get("status") == "INCONCLUSIVE", c
    assert [x["value"]["tag"] for x in c["metrics"]] == ["Err"] * 4, c
    assert [x["status"] for x in c["checks"] if x["mode"] != "report"] == ["PASS"] + ["INCONCLUSIVE"] * 4, c
    assert [x["port"] for x in c["unappliedActions"]] == ["start"], c
    print("offline missing post(1) arrival", c["status"], c["unappliedActions"], flush=True)

if __name__ == "__main__":
    test()
