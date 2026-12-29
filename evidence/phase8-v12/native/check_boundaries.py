"""Compile and run the in-memory timing controls using jars in the supplied distribution."""
import argparse
import os
from pathlib import Path
import subprocess
import zipfile

base = Path(__file__).resolve().parent
parser = argparse.ArgumentParser()
parser.add_argument('--kit', type=Path, required=True)
parser.add_argument('--out', type=Path, required=True)
parser.add_argument('--records', type=Path, default=base/'records.zip')
args = parser.parse_args()
classes = args.out / 'classes'
classes.mkdir(exist_ok=True, parents=True)
with zipfile.ZipFile(args.records) as archive:
    for key in ('chapter', 'prefix', 'sample', 'early01', 'passage02'):
        folder = args.out / key
        folder.mkdir(exist_ok=True)
        for file in ('candidate.rsbp', 'scenario.json', 'observations.json'):
            (folder / file).write_bytes(archive.read(f'runs/{key}/{file}'))

def binary(name):
    return Path(os.environ['JAVA_HOME'])/'bin'/name if 'JAVA_HOME' in os.environ else name

cp = str(args.kit / 'tools' / 'lib' / '*')
subprocess.run([binary('javac'), '-proc:none', '-encoding', 'UTF-8', '-cp', cp, '-d', classes,
                base / 'BoundaryControls.java'], check=True)
subprocess.run([binary('java'), '-cp', str(classes) + os.pathsep + cp,
                'dev.rsl.sim.BoundaryControls', args.out], check=True)
