"""从公开接口操作原版存档。参考执行器只生成预期和操作时间表，不接游戏运行时。"""
import argparse
import json
import gzip
from machine import layout, read_program, json_out, write_text, vec, plus, save_sparse
from pathlib import Path
from cpu import CPU
from screen import Screen
from program_rom import patch


def bits(name,n,width):
    return {name+str(i):(n>>i)&1 for i in range(width)}


def value(state,prefix,width):
    return sum(state[prefix+str(i)]<<i for i in range(width))


def image(rows):
    return [format(row,'032b')[::-1] for row in rows]


class Run:
    def __init__(self, folder, label='test', installed=False):
        self.folder=Path(folder)
        self.name=label
        self.info=json.loads((self.folder/'map.json').read_text(encoding='utf-8'))
        self.machine=self.info['machine']
        self.f=layout(self.machine)
        self.t=self.info['timing_gt']
        self.period=self.t['interval']
        self.switch=self.info['controls']
        self.ind=self.info['indicators']
        self.graphics=self.machine!='u4'
        self.program=self.info.get('program')
        self.script=[] if installed else ['include install.txt']
        if not installed and self.graphics and (self.folder/'观景台.lab').exists():
            self.script.append('include 观景台.lab')
        self.checks={}
        self.cycles=0
        self.cases=[]
        self.settings={}
        self.frames=Screen()

    def lever(self,name,on):
        self.script.append(f'lever {vec(self.switch[name])} {int(on)}')
        self.settings[name]=int(on)

    def step(self):
        self.script.append('button '+vec(self.switch['step']))

    def tick(self,count):
        if count:self.script.append(f'tick {count}')

    def disk(self,name):
        self.script+=['mark paused','save '+name]

    def reset(self,program=None):
        self.lever('auto',0)
        self.lever('reset',1)
        self.lever('valid',0)
        if program is not None and program!=self.program:
            name='load-'+self.program+'-'+program+'.txt.gz'
            diff=patch(read_program(program),read_program(self.program),tuple(self.info['rom']))
            save_sparse(diff,self.folder/name)
            self.script.append('patch '+name)
            self.program=program
        for k in self.switch:
            if k not in ('auto','valid','reset','step') and self.settings.get(k,1):
                self.lever(k,0)
        self.tick(self.period+120)
        self.step()
        self.tick(self.period+80)
        self.lever('reset',0)
        self.tick(self.period+80)
        self.sim=self.f.g.sim()
        self.ref=CPU(read_program(self.program),self.frames)
        self.frames.coords=[0]*6
        self.read('reset'+str(len(self.cases)),{'regs':'0'*len(self.sim.state)})
        self.script.append('mark reset_'+str(self.program))

    def apply(self,events):
        for k,v in events.items():
            if self.settings.get(k)!=v:
                self.lever(k,v)

    def read(self,tag,expected):
        if tag in self.checks:
            raise ValueError(tag)
        self.checks[tag]=expected
        self.script.append(f'points {tag}.regs registers.txt')
        if 'lamp' in expected:
            self.script.append('scan '+tag+'.lamp '+vec(self.ind['led0'])+' 0 0 -2 16 0 1 0 1')
        for channel in ('back','front','lampgrid'):
            if channel in expected:
                pos=self.info['pixels']['lamp' if channel=='lampgrid' else channel]
                self.script.append('scan '+tag+'.'+channel+' '+vec(pos)+' 6 0 0 32 0 0 6 32')
        if 'halt' in expected:
            self.script.append(f"assert {tag}.halt {vec(self.ind['halt'])} {expected['halt']}")

    def record(self,screen=False,final=False):
        rec={'regs':''.join(map(str,self.sim.state))}
        if self.machine!='u5':
            rec.update(lamp=[format(self.ref.out,'016b')[::-1]],pc=self.ref.PC,acc=self.ref.A)
            if final:
                rec['halt']=int(self.ref.rom[self.ref.PC]>>11==0)
        if screen:
            rec.update(back=image(self.frames.back),front=image(self.frames.front),lampgrid=image(self.frames.front))
        return rec

    def clock(self, label, stages, steps):
        """整段只起动一次。采样、提交和下个周期均由电路生成。"""
        n=len(stages)
        if not n:return
        self.script.append('mark begin_'+label)
        self.apply(stages[0])
        self.lever('auto',n>1)
        self.tick(self.period+40)
        self.step()
        late=self.t['phaseA']+self.t['commit_max']+56
        for k,(expected,action) in enumerate(zip(steps,stages,strict=True)):
            self.tick(late)
            if k==n-1:
                self.lever('auto',0)
            elif stages[k+1]:
                self.apply(stages[k+1])
            self.tick(self.period-late)
            self.read(f'{label}-{k+1:05d}',expected)
            self.cycles+=1
        # 最后一拍还会触发提交锁。等延迟支路把锁放开再停表。
        self.tick(260)
        x,y,z=self.switch['valid']
        self.script.append(f'assert {label}.unlocked {x+11} {y} {z} locked=0')
        self.script.append('mark done_'+label)

    def cpu(self,words,label=None):
        """仅下发键盘字。每次指令提交与独立的指令集执行器核对。"""
        remaining=list(words)
        index=len(self.cases)
        case={'program':self.program,'input':list(words)}
        self.cases.append(case)
        label=label or self.program+str(index)
        ref=self.ref
        first_output=len(ref.outputs)
        stages,checks=[],[]
        valid=0
        key=0
        while True:
            signals=bits('rom',ref.rom[ref.PC],16)
            before=self.sim.peek(signals)
            busy=bool(before.get('busy',0))
            if not busy and (before['halt'] or (ref.waiting and not remaining)):
                break
            if ref.waiting and not busy and not before['ack']:
                key=remaining.pop(0)&65535
                valid=1
            else:
                valid=0
            ui=bits('key',key,16)|{'valid':valid}
            self.sim.advance(signals|ui)
            stages.append(ui)
            if not busy:
                ref.step(key if valid else None)
            r=self.sim.registers()
            values=(value(r,'pc',8),value(r,'a',16),value(r,'x',4),r['carry'],value(r,'lamp',16),
                    [value(r,f'r{i}.',16) for i in range(16)])
            if values!=(ref.PC,ref.A,ref.X,ref.C,ref.out,ref.ram):
                raise AssertionError((len(stages),self.program,values,ref.state()))
            after=self.sim.peek(bits('rom',ref.rom[ref.PC],16))
            checks.append(self.record(self.graphics and busy and not after['busy']))
        if remaining:
            raise ValueError(('unused input words',remaining))
        if checks:
            checks[-1]=self.record(self.graphics,True)
        case.update(cycles=len(checks),pc=ref.PC,outputs=ref.outputs[first_output:],final=ref.state())
        self.clock(label,stages,checks)
        self.lever('valid',0)
        self.script.append('points '+label+'.nodes nodes.txt')
        print(label,'cycles',len(checks),'pc',ref.PC,'out',hex(ref.out),'frames',len(self.frames.frames))

    def gpu(self,cmd,*coords):
        index=len(self.cases)
        coords=list(coords)+[0]*(6-len(coords))
        assert len(coords)==6 and all(-64<=n<=63 for n in coords)
        self.frames.coords=coords[:]
        self.frames(7,cmd)
        ui=bits('cmd',cmd,4)
        for i,v in enumerate(coords):
            ui.update(bits(f'arg{i}.',v,7))
        stages,checks=[],[]
        while True:
            ui['valid']=int(not stages)
            stages.append(ui.copy())
            out=self.sim.step(ui)
            checks.append(self.record(bool(out['ready'])))
            if out['ready']:break
        self.cases.append({'cmd':cmd,'coords':coords,'cycles':len(stages)})
        label=f'cmd{index}_{cmd}'
        self.clock(label,stages,checks)
        print(label,coords,len(checks),'cycles')

    def finish(self):
        self.script.append('mark complete')
        json_out(self.folder/(self.name+'.expected.json'),dict(cases=self.cases,cycles=self.cycles,checks=self.checks))
        write_text(self.folder/(self.name+'.txt'),'\n'.join(self.script)+'\n')
        print('total',self.cycles,'cycles')

    def demo(self):
        self.reset()
        if self.machine=='u4':
            self.disk('R16-Fibonacci')
            self.cpu([5])
        elif self.machine=='u5':
            self.disk('G32-Graphics')
            for command in [(0,),(11,-3,25,35,26),(9,27,4),(5,),(12,9,19,16,7,23,19),(10,22,22,10,21),(9,16,4),(5,)]:
                self.gpu(*command)
        elif self.machine=='u6':
            self.disk('R16-LightTower')
            self.cpu([5])
        self.finish()


def check(folder, label, log,partial=False):
    folder=Path(folder)
    expect=json.loads((folder/(label+'.expected.json')).read_text(encoding='utf8'))
    checks=expect['checks']
    tags={tag+'.'+k:v for tag,values in checks.items() for k,v in values.items() if k not in ('pc','acc')}
    done=0
    rows=0
    events=None
    with (gzip.open if str(log).endswith('.gz') else open)(log,'rt',encoding='utf8') as stream:
        for line in stream:
            event=json.loads(line)
            if event['op']=='error':raise ValueError(event)
            if event['op']=='done':events=event
            tag=event.get('tag')
            if tag not in tags:continue
            wanted=tags.pop(tag)
            actual=event.get('bits',event.get('rows',event.get('bit')))
            if wanted!=actual:
                if isinstance(wanted,str):
                    regs=(folder/'registers.txt').read_text(encoding='utf8').splitlines()
                    wrong=[(regs[j],v,u) for j,(v,u) in enumerate(zip(wanted,actual)) if u!=v]
                    raise AssertionError((tag,'registers',len(wrong),wrong[:8]))
                if isinstance(wanted,list):
                    wrong=[(i,j,a,b) for i,(aa,bb) in enumerate(zip(wanted,actual)) for j,(a,b) in enumerate(zip(aa,bb)) if a!=b]
                    raise AssertionError((tag,'pixels',len(wrong),wrong[:8]))
                raise AssertionError((tag,wanted,actual))
            if tag.endswith('.regs'):done+=1
            if tag.endswith('.lampgrid'):rows+=1
    if not partial and (events is None or tags):
        raise ValueError(('incomplete',len(tags),next(iter(tags),None)))
    result=dict(register_snapshots=done,display_snapshots=rows,remaining=len(tags),last=events)
    print(result)
    return result


if __name__=='__main__':
    p=argparse.ArgumentParser()
    p.add_argument('folder',type=Path)
    p.add_argument('--label',default='test')
    p.add_argument('--check',type=Path)
    p.add_argument('--partial',action='store_true')
    opt=p.parse_args()
    if opt.check:
        check(opt.folder,opt.label,opt.check,opt.partial)
    else:
        job=Run(opt.folder,opt.label)
        job.demo()
