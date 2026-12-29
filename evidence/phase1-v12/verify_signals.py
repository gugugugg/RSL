"""Test feedback, history, copies, short circuits and evaluated faults on a separate server per test."""
import re
import shutil
from pathlib import Path
from verify_projects import arguments, invoke, run

kit, out, native = arguments()
board = out / "board"
shutil.copytree(Path(__file__).resolve().parent / "signals/board", board)
shutil.copytree(kit / "examples/twin/profiles", board / "profiles")
invoke(kit, board, board, "lock", "api", "lock_update")
tests = re.findall(r"testbench (\w+) for", (board / "src/layout.rsl").read_text(encoding="utf-8-sig"))
for name in tests:
    dest = out / name
    a = invoke(kit, board, dest, "compile", "compile", "--test", name, "--out", dest / "built")
    assert a.get("status") == "STATIC_OK", a
    if native:
        b = run(kit, board, dest, "sim", a)
        error = name == "Now" or name.startswith("Selected")
        assert b.get("status") == ("ERROR" if error else "PASS"), b
        if error:
            assert any(row["code"] == "TEST_EVALUATION" for row in b["diagnostics"]), b
        if name == "Now":
            assert "TEST_PHASE" in str(b["diagnostics"])
        if name == "EdgeControl":
            assert b["observedEdges"] == {"default.gate.firstRise":0,"default.gate.firstFall":1}
            assert [item["value"]["tag"] for item in b["metrics"]] == ["Ok","Ok"]
print("Verified", len(tests), "bench declarations", "with native runs" if native else "offline")

