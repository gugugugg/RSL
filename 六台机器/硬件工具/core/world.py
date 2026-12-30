"""从 RSL 分区回读的方块和可选程序生成一个新的原版单人存档。"""
import argparse
from datetime import datetime
import json
from pathlib import Path
import shutil
import subprocess
import sys
import zipfile
from machine import ROOT, vec, save_sparse, write_text
from assembler import assemble
from program_rom import patch, read_hex


def archive(folder, path):
    folder, path = Path(folder), Path(path)
    with zipfile.ZipFile(path,'x',zipfile.ZIP_DEFLATED,compresslevel=6) as z:
        for f in sorted(folder.rglob('*')):
            if f.is_file() and f.name!='session.lock':
                z.write(f,f.relative_to(folder.parent).as_posix())
    with zipfile.ZipFile(path) as z:
        if z.testzip() is not None or folder.name+'/level.dat' not in z.namelist():
            raise IOError('存档压缩包回读失败')
        for item in z.namelist():
            if z.read(item)!=(folder.parent/item).read_bytes():
                raise IOError(item)


def program(input_name):
    p=Path(input_name)
    if p.suffix=='' and not p.exists():
        p=ROOT/'programs'/(input_name+'.hex')
    if p.suffix.lower()=='.asm':
        return assemble(p.read_text(encoding='utf-8-sig'))
    return read_hex(p)


def prepare(site, out, name, image=None, rsl=None):
    circuit=site/'装配'
    info=json.loads((circuit/'map.json').read_text(encoding='utf-8'))
    blocks=(rsl or site/'RSL')/'blocks.gz'
    if not blocks.is_file():raise FileNotFoundError(blocks)
    script=['origin '+vec(info['origin']), 'load '+str(blocks.resolve())]
    if image:
        if 'rom' not in info:raise ValueError('独立图形处理器没有 CPU 程序区。')
        edit=patch(program(image),previous=None,origin=tuple(info['rom']))
        save_sparse(edit,out/'rom.gz')
        script.extend(['tick 300','patch rom.gz'])
    if 'deck' in info:
        # 体验存档把观景台的 25 块玻璃换成无纹理屏障，防止俯视时遮挡灯面。
        script.append('include '+str((circuit/'观景台.lab').resolve()))
    for p,caption in info['signs']:
        script.append('sign '+vec(p)+' '+caption)
    switches=info['controls']
    period=info['timing_gt']['interval']
    script += ['tick 1500','button '+vec(switches['step']),'tick '+str(period+80),
               'lever '+vec(switches['reset'])+' 0','tick '+str(period+80),
               'points boot '+str((circuit/'registers.txt').resolve()),
               'spawn '+vec(info['spawn'])+' -90 -45','save '+name]
    write_text(out/'create.txt','\n'.join(script)+'\n')


def main():
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument('machine',type=str.upper,choices=('U4','U5','U6'))
    ap.add_argument('--program',help='示例名、自定义 .hex 或 .asm')
    ap.add_argument('--out',type=Path,help='新的输出目录')
    ap.add_argument('--rsl',type=Path,help='另一个重编译后的 RSL 分区目录')
    ap.add_argument('--server',type=Path,help='26.4.1 官方 server.jar')
    ap.add_argument('--engine',type=Path,help='解压后的引擎目录')
    ap.add_argument('--java-home',type=Path)
    ap.add_argument('--prepare',action='store_true',help='只生成装配指令与程序差分')
    args=ap.parse_args()
    site,=ROOT.parent.glob(args.machine+'-*')
    name='R16-'+args.machine+('-'+Path(args.program).stem if args.program else '')
    out=(args.out or ROOT.parent.parent/'.lab'/'six'/'custom'/(name+'-'+datetime.now().strftime('%Y%m%d-%H%M%S'))).resolve()
    out.mkdir(parents=True,exist_ok=False)
    prepare(site,out,name,args.program,args.rsl)
    if args.prepare:
        print(out/'create.txt')
        return
    shell=shutil.which('pwsh') or shutil.which('powershell')
    cmd=[shell,'-NoProfile','-File',str(ROOT/'native'/'Run-Native.ps1'),'-Script',str(out/'create.txt'),
         '-Out',str(out/'run'),'-Heap','3500M']
    for flag,path in [('-ServerJar',args.server),('-Engine',args.engine),('-JavaHome',args.java_home)]:
        if path:cmd.extend([flag,str(path.resolve())])
    with (out/'run.log').open('w',encoding='utf8') as log:
        print('原版运行记录',log.name,flush=True)
        subprocess.run(cmd,stdout=log,stderr=subprocess.STDOUT,check=True)
    events=[json.loads(row) for row in (out/'run/events.jsonl').read_text(encoding='utf8').splitlines()]
    boot=next(e['bits'] for e in events if e.get('tag')=='boot')
    if '1' in boot or events[-1]['op']!='done':raise RuntimeError('寄存器复位未完成。')
    path=out/(name+'.zip')
    archive(out/'run/worlds'/name,path)
    print(path)


if __name__=='__main__':
    main()
