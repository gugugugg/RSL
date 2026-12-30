"""组装实体机，安装程序板、操作台、图形输出和测量点。"""
import argparse
from collections import Counter
import json
from pathlib import Path
from layout import ROOT, anchors, declare, DISPLAY_PINS
from console import Desk
from fabric import paste, pos, offset, place, save_sparse
import panel
import program_rom

HERE=Path(__file__).resolve().parent
ORIGIN=(0,16,0)
DEFAULTS={'u4':'fib','u5':None,'u6':'beacon'}


def vec(p):
    return ' '.join(map(str,p))


def plus(a,b):
    return tuple(x+y for x,y in zip(a,b,strict=True))


def write_text(path,text):
    Path(path).write_text(text,encoding='utf-8',newline='\n')


def json_out(path,value):
    write_text(path,json.dumps(value,ensure_ascii=False,indent=2)+'\n')


def read_program(name):
    return program_rom.read_hex(ROOT/'programs'/(name+'.hex')) if name else []


def layout(machine):
    return declare(machine).load(HERE/'layouts'/(machine+'.map.gz'))


def rim(w,p):
    """深色屏框，八像素一道外缘刻度。刻度不接任何电路。"""
    for d in range(1,6):
        l=-3-d
        r=188+d
        for k in range(l,r+1):
            color='polished_deepslate' if d==5 else 'black_concrete'
            if d in (3,4) and (k+3)%48==0:color='light_blue_concrete'
            if d==4 and k in (l+1,r-1):color='sea_lantern'
            for x,z in [(k,l),(k,r),(l,k),(r,k)]:
                place(w,plus(p,(x,0,z)),'minecraft:'+color)
    # 屏幕正上方可落脚。前台仍由底下的 25,600 盏灯直接发光。
    deck=plus(p,(93,151,93))
    for u in range(-2,3):
        for v in range(-2,3):
            place(w,plus(deck,(u,-1,v)),'minecraft:glass')
    return deck


def cabinet(w,f):
    """用不导出信号的立柱标记处理器四角。"""
    width,height,length=f.size
    x1=(width-1)*6
    z1=(length-1)*6
    cap=(height-1)*3+3
    for x in (-3,x1):
        for z in (-4,z1+4):
            for y in range(-1,cap):
                item='sea_lantern' if y%24==0 else 'polished_deepslate'
                place(w,(x,y,z),'minecraft:'+item)
    for y in (-1,cap):
        for x in range(-3,x1+1):
            for z in (-4,z1+4):
                place(w,(x,y,z),'minecraft:polished_deepslate')
        for x in (-3,x1):
            for z in range(-3,z1+4):
                place(w,(x,y,z),'minecraft:polished_deepslate')


def assemble(machine,folder,program=None):
    folder=Path(folder)
    folder.mkdir(parents=True,exist_ok=True)
    f=layout(machine)
    w=f.draw()
    desk=Desk(machine,f,w)
    rom,lcd=(offset(pos(p),0) for p in anchors(machine,f.size))
    meta={'machine':machine,'origin':ORIGIN,'controls':desk.switches,'indicators':desk.lamps,'timing_gt':desk.timing}
    segments={'processor':len(w)}
    if machine!='u5':
        program=program or DEFAULTS[machine]
        words=read_program(program)
        board,pins=program_rom.build(words)
        for label,coord in pins.items():
            pin=('addr' if label.startswith('a') else 'rom')+label[1:]
            assert offset(f.point(pin),0)==plus(rom,coord)
        paste(w,board,rom)
        meta.update(rom=rom,program=program)
        segments['rom']=len(board)
    if machine!='u4':
        display,pins=panel.build()
        for label in DISPLAY_PINS:
            assert offset(f.point('screen.'+label),0)==plus(lcd,pins[label])
        paste(w,display,lcd)
        grid={name:plus(lcd,p) for name,p in zip(('back','front','lamp'),(panel.BACK,panel.FRONT,panel.LIGHT))}
        deck=rim(w,grid['lamp'])
        meta.update(display=lcd,pixels=grid,deck=deck)
        segments['screen']=len(display)
    cabinet(w,f)
    spawn=(-43,desk.h+(-22 if machine=='u5' else -16),desk.z)
    meta.update(spawn=spawn)
    if machine!='u4':
        s=plus(meta['deck'],ORIGIN)
        desk.sign(10,16,'屏幕观景台','X '+str(s[0]),'Y '+str(s[1]),'Z '+str(s[2]))
    if machine!='u5':
        s=plus(meta['rom'],ORIGIN)
        desk.sign(10,-16,'程序板入口','X '+str(s[0]),'Y '+str(s[1]),'Z '+str(s[2]))
    meta.update(signs=desk.signs,blocks=len(w),subassemblies=segments)
    axes=list(zip(*w))
    meta['min']=[min(a) for a in axes]
    meta['max']=[max(a) for a in axes]
    meta['world_bounds']=[plus(meta[b],ORIGIN) for b in ['min','max']]
    meta['size']=[max(a)-min(a)+1 for a in axes]
    materials=Counter(s.split('[')[0] for s in w.values())
    write_text(folder/'materials.csv','block,count\n'+''.join(f'{k},{n}\n' for k,n in materials.most_common()))
    print(machine,meta['size'],len(w),'blocks',desk.timing['interval'],'gt',flush=True)
    save_sparse(w,folder/'blocks.txt.gz')
    json_out(folder/'map.json',meta)
    write_text(folder/'nodes.txt',''.join(f'{vec(f.probe(c.name))} # {c.id} {c.kind} {c.name}\n' for c in f.cells))
    write_text(folder/'registers.txt',''.join(f'{vec(f.point(k))} # {k}\n' for k in f.g.regs))
    lines=['origin '+vec(ORIGIN),'load blocks.txt.gz']
    for p,s in desk.signs:
        lines.append(f'sign {vec(p)} {s}')
    lines+=['tick 1500','spawn '+vec(spawn)+' -90 -45','mark loaded']
    write_text(folder/'install.txt','\n'.join(lines)+'\n')
    return meta


if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('machine',choices=DEFAULTS)
    parser.add_argument('folder',type=Path)
    parser.add_argument('--program')
    args=parser.parse_args()
    assemble(args.machine,args.folder,args.program)
