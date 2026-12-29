"""Re-run the original five cell write forms against the named distribution."""
from pathlib import Path
import sys, os
kit,out=map(lambda v:Path(v).resolve(),sys.argv[1:])
sys.path.insert(0,str(Path(__file__).resolve().parents[2]/'phase1-v12'))
from verify_binding import compare_bindings,compare_writes
out.mkdir(parents=True,exist_ok=False)
os.environ.update(RSL_STATE_HOME=str(out/'state'),RSL_JOBS=str(out/'state/jobs'),RSL_HOME=str(kit))
compare_bindings(kit,out)
compare_writes(kit,out)
