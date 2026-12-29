"""Review an existing timing archive, or acquire fresh records via the installed CLI."""
from pathlib import Path
import argparse
import os
import shutil
import subprocess
import sys
import zipfile

from run_timing import CASES, acquire, save
import trace_controls
import supplement
import receiver
from verify_timing import archive, check, compare, counter_check

HERE=Path(__file__).resolve().parent
ROOT=HERE.parents[2]


def runtime(home):
    if home:
        return home.resolve()/'bin'
    candidates=[Path(os.environ.get('JAVA_HOME',''))]
    if os.name=='nt':
        candidates.extend(sorted(Path(os.environ['ProgramFiles']).glob('Eclipse Adoptium/jdk-25*'), reverse=True))
    java=shutil.which('javac')
    if java:
        candidates.append(Path(java).resolve().parent.parent)
    for path in candidates:
        release=path/'release'
        if release.is_file() and 'JAVA_VERSION="25' in release.read_text(encoding='utf-8'):
            return path.resolve()/'bin'
    raise ValueError('Supply --jdk pointing to a JDK 25 installation')


def run_controls(kit, work, runs, counter, tools, backfeed):
    classes=work/'classes'
    classes.mkdir(exist_ok=True)
    libraries=str(kit/'tools/lib/*')
    exe='.exe' if os.name=='nt' else ''
    subprocess.run([tools/('javac'+exe),'-encoding','UTF-8','--release','25','-proc:none','-d',classes,
                    '-cp',libraries,HERE/'TimingControls.java',HERE/'GroupControls.java'],check=True)
    command=[tools/('java'+exe),'-Dfile.encoding=UTF-8','-cp',os.pathsep.join([str(classes),libraries])]
    subprocess.run([*command,'dev.rsl.sim.TimingControls',runs,work/'timing-controls.json',counter,
                    work/'replayed.json'],check=True)
    subprocess.run([*command,'dev.rsl.tools.GroupControls',runs,work/'group-controls.json'],check=True)
    if backfeed.is_file():
        directory=work/'backfeed'
        directory.mkdir()
        with zipfile.ZipFile(backfeed) as saved:
            prefix='controls/backfeed01/' if 'controls/backfeed01/scenario.json' in saved.namelist() else 'runs/backfeed01/'
            for file in ('candidate.rsbp','scenario.json','observations.json','report.json','execution.json','site.json'):
                if prefix+file in saved.namelist():
                    (directory/file).write_bytes(saved.read(prefix+file))
        backfeed=directory
    subprocess.run([*command,'dev.rsl.sim.TimingControls','--input',backfeed,work/'input-controls.json'],check=True)
    trace_controls.verify(kit,runs,work/'history')
    return backfeed


def acquire_all(kit, root, work, counter, lane, tools):
    for name in CASES:
        if lane:
            subprocess.run([sys.executable,'-B',lane.resolve(),HERE/'run_timing.py',
                            '--kit',kit,'--results',root,name],check=True)
        else:
            acquire(kit,root,name,False)
    for name in supplement.CASES:
        if lane:
            subprocess.run([sys.executable,'-B',lane.resolve(),HERE/'supplement.py',
                            '--kit',kit,'--out',root,'--case',name],check=True)
        else:
            supplement.one(kit,root,name,False)
    if counter:
        return counter
    logic=work/'logic'
    command=[sys.executable,'-B','-X','utf8',HERE.parent/'logic/replay.py',kit,logic,
             '--only','CounterTiming','--java',tools/('java.exe' if os.name=='nt' else 'java')]
    if lane:
        command.extend(['--lane',lane.resolve()])
    subprocess.run(command,check=True)
    locations=list((logic/'demo/out/runs').glob('run-*/observations.json'))
    check(len(locations)==1, 'expected one native counter run')
    return locations[0].parent


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--kit',type=Path,default=ROOT/'dist/RSL-0.1.0-v1.2-stage8')
    p.add_argument('--work',type=Path,required=True,help='New work directory for this review')
    p.add_argument('--jdk',type=Path)
    p.add_argument('--lane',type=Path,help='Optional local queue wrapper for fresh runs')
    mode=p.add_mutually_exclusive_group()
    mode.add_argument('--fresh',action='store_true',help='Run new trials in isolated game worlds')
    mode.add_argument('--records',type=Path,help='Review archived records (default: records.zip)')
    mode.add_argument('--runs',type=Path,help='Review an existing run_timing.py result directory')
    p.add_argument('--counter',type=Path,help='Reuse one recorded CounterTiming run')
    p.add_argument('--backfeed',type=Path,help='Recorded backfeed01 directory or native archive')
    p.add_argument('--pack',type=Path,help='Create a new archive after successful independent review')
    args=p.parse_args()
    kit=args.kit.resolve()
    check((kit/'tools/lib').is_dir(),'missing kit',kit)
    work=args.work.resolve()
    work.mkdir(parents=True,exist_ok=False)
    tools=runtime(args.jdk)
    os.environ['JAVA_HOME']=str(tools.parent)
    counter=args.counter.resolve() if args.counter else None
    root=args.runs.resolve() if args.runs else work/'runs'
    if args.fresh:
        counter=acquire_all(kit,root,work,counter,args.lane,tools)
    elif not args.runs:
        with zipfile.ZipFile(args.records or HERE/'records.zip') as source:
            source.extractall(root)
    if not counter:
        locations=list((root/'counter').glob('run-*/observations.json'))
        check(len(locations)==1,'supply --counter with the recorded CounterTiming run')
        counter=locations[0].parent
    summary={case:compare(root,case) for case in CASES}
    summary.update(supplement.verify(root))
    save(work/'receiver.json',receiver.verify(root))
    summary['counter']=counter_check(counter)
    control=args.backfeed or root/'controls/backfeed01'
    if not args.backfeed and not control.exists():
        control=HERE.parent/'native/terminal.zip'
        if not control.exists():
            control=HERE/'records.zip'
    control=run_controls(kit,work,root,counter,tools,control.resolve())
    save(work/'summary.json',summary)
    if args.pack:
        archive(root,args.pack,summary,counter,control)
    print('Reviewed',len(summary),'recorded runs. Results in',work)


if __name__=='__main__':
    main()
