"""Boot a private, diskless Linux guest with exactly one package and an exported local engine."""
from pathlib import Path
import argparse, subprocess, sys, os, time
root=Path(__file__).resolve().parents[3]
ap=argparse.ArgumentParser()
for k in ('kit','archive','out'):ap.add_argument(k,type=Path)
ap.add_argument('--os',type=Path,default=root/'.lab/a10-vm')
ap.add_argument('--engine',type=Path,default=Path(os.environ.get('RSL_ENGINE_HOME','.')))
ap.add_argument('--run')
args=ap.parse_args()
home,kit,archive,out=[p.resolve() for p in (args.os,args.kit,args.archive,args.out)]
out.mkdir(exist_ok=False,parents=True)
image=out/'boot.cpio'
cmd=[sys.executable,'-B',root/'scripts/portable/prepare_guest.py',home,args.engine.resolve(),kit,image,'--project',archive]
if args.run:cmd.extend(['--run',args.run])
subprocess.run(cmd,check=True)
relative=lambda path:os.path.relpath(path,out)
boot=[home/'qemu/qemu-system-x86_64.exe','-L',relative(home/'qemu/share'),'-name','rsl-replay','-no-reboot','-nodefaults',
    '-machine','pc,accel=tcg','-cpu','max','-smp','2','-m','4096','-display','none','-monitor','none','-nic','none',
    '-kernel',relative(home/'vmlinuz-virt'),'-initrd',relative(image),
    '-append','console=ttyS0,115200 quiet loglevel=4 random.trust_cpu=on rdinit=/init panic=2','-serial','file:serial.log']
(out/'launch.txt').write_text(subprocess.list2cmdline(list(map(str,boot)))+'\n',encoding='utf8')
with (out/'boot.log').open('wb') as stream:
    process=subprocess.Popen(boot,cwd=out,stdout=stream,stderr=subprocess.STDOUT,creationflags=getattr(subprocess,'CREATE_NO_WINDOW',0))
    last=''
    while True:
        try:
            rc=process.wait(15)
            break
        except subprocess.TimeoutExpired:
            if not (out/'serial.log').exists():continue
            tail=(out/'serial.log').read_bytes().decode('utf8','replace').strip().splitlines()
            if tail and len(tail[-1])<320 and tail[-1]!=last:
                last=tail[-1]
                print(last,flush=True)
    if rc:sys.exit(rc)
if 'RSL_GUEST_PASS' not in (out/'serial.log').read_text('utf8',errors='replace'):raise RuntimeError('guest failed, see '+str(out/'serial.log'))
print('guest completed',out)
