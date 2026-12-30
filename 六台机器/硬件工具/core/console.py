"""玩家操作面板。单次步进和连续运行共用一条纯中继器延迟环。"""
from fabric import *
from timing import timing


def direction(a,b):
    return DIR.index((b[0]-a[0], b[2]-a[2]))


def walk(*corners):
    track = [corners[0]]
    for end in corners[1:]:
        start=track[-1]
        dx,dy,dz=(b-a for a,b in zip(start,end))
        n=max(abs(dx),abs(dz))
        if not n:
            assert not dy
            continue
        assert abs(dx)+abs(dz)==n and abs(dy) in (0,n)
        track.extend((start[0]+i*dx//n,start[1]+i*dy//n,start[2]+i*dz//n) for i in range(1,n+1))
    return track


def line(w, path, relays, floor=SUPPORT):
    for i in range(1,len(path)-1):
        p=path[i]
        if i in relays:
            d=direction(path[i-1],p)
            assert d==direction(p,path[i+1]) and path[i-1][1]==p[1]==path[i+1][1]
            block=repeater(d,relays[i])
        else:
            block=DUST
        mount(w,p,block,floor)


def delay_track(w, path, gt, floor):
    sites = [j for j in range(1,len(path)-1) if direction(path[j-1],path[j])==direction(path[j],path[j+1])]
    n=len(sites)
    rt=(gt+1)//2
    if not n<=rt<=n*4:
        raise ValueError(('delay',n,gt))
    delays={s:(i+1)*rt//n - i*rt//n for i,s in enumerate(sites)}
    line(w,path,delays,floor)
    return 2*sum(delays.values())



def input_lock(w, h, z, extra=0):
    """在下一次采样前锁住提交线。新输入只会整字进入本次或下次采样。"""
    def p(x,k,y=0):
        return x,h+y,z+k
    floor='minecraft:light_blue_concrete'
    branch=walk(p(-3,16),p(-2,16,1),p(-2,17,2),p(-18,17,2),p(-18,19,2),p(-18,21))
    line(w,branch,{branch.index(p(x,17,2)):1 for x in (-4,-13)},floor)
    source=branch[-1]
    mount(w,source,DUST,floor)
    lamp=p(-24,21)
    place(w,lamp,'minecraft:copper_bulb')
    # 先置位再复原。两路同源，即使当前一拍是手动单步也会成对触发。
    line(w,walk(source,lamp),{5:1},floor)
    end=33+extra
    delay=walk(source,p(-18,end),p(-30,end),p(-30,21),lamp)
    relays={i:4 for i in range(1,len(delay)-1)
            if delay[i][0]==delay[i-1][0]==delay[i+1][0] or delay[i][2]==delay[i-1][2]==delay[i+1][2]}
    line(w,delay,relays,floor)
    mount(w,p(-24,20),'minecraft:comparator[facing=south,mode=compare]',floor)
    mount(w,p(-24,19),repeater(3),floor)


class Desk:
    FRONT=-34
    def __init__(self,machine,f,world):
        self.f,self.machine,self.w = f,machine,world
        self.h=(f.size[1]//2)*3
        self.z=(f.size[2]//2)*6
        self.switches={}
        self.lamps={}
        self.signs=[]
        self.timing=timing(f)
        self.add_clock()
        for label,pad in f.pads.items():
            if not pad.center[0] and label not in ('sample','commit'):
                self.connect(label,pad)
        input_lock(self.w,self.h+6,self.z,2 if machine=='u6' else 0)
        self.face()

    def sign(self,y,z,*text):
        at=(self.FRONT-1,self.h+y,self.z+z)
        place(self.w,at,'minecraft:dark_oak_wall_sign[facing=west]')
        self.signs.append([at,'|'.join(text)])

    def connect(self,name,pad):
        # 从 6 格接口间距展开到面板上 2 格间距。外侧线先转向，不交叉。
        u,h,z=pos(pad.center)
        is_input=pad.kind=='IN'
        d=(z-self.z)//6
        small=z if name in ('valid','reset') else self.z+2*d
        at=(self.FRONT,h,small)
        if is_input:
            place(self.w, at, LAMP)
            self.switches[name]=offset(at,2)
            place(self.w,self.switches[name],lever(2,name=='reset'))
        else:
            place(self.w, at, LAMP)
            self.lamps[name]=at
        elbow=-4-2*abs(d)
        path=walk(at,(elbow,h,small),(elbow,h,z),(u,h,z))
        if not is_input:
            path.reverse()
        relays={1:1,len(path)-2:1}
        last=1
        for i in range(2,len(path)-2):
            if i-last>=9 and direction(path[i-1],path[i])==direction(path[i],path[i+1]):
                relays[i]=1;last=i
        line(self.w,path,relays,'minecraft:light_blue_concrete' if is_input else 'minecraft:purple_concrete')

    def add_clock(self):
        w=self.w
        def p(x,z,y=0):
            return (x,self.h+6+y,self.z+z)
        a=p(-5,-6); b=p(-5,6); tap=p(-26,6); start=p(-26,-6)
        for j in (a,b,start,tap):
            mount(w,j,DUST,'minecraft:yellow_concrete')
        manual=p(self.FRONT,-6)
        place(w,manual,LAMP)
        self.switches['step']=offset(manual,2)
        place(w,self.switches['step'],'minecraft:stone_button[face=wall,facing=west]')
        line(w,walk(manual,start),{1:1,7:1})
        launch=walk(start,a)
        line(w,launch,{1:1,4:1,13:1,20:1})
        line(w,walk(a,p(0,-6)),{4:1})
        line(w,walk(b,p(0,6)),{4:1})
        phase=walk(a,p(-5,-2),p(-17,-2),p(-17,2),p(-5,2),b)
        rest=walk(b,p(-5,8),p(-23,8),p(-23,10),p(-3,10),p(-3,12),
                  p(-23,12),p(-23,14),p(-3,14),p(-3,16),p(-26,16),tap)
        gap=delay_track(w,phase,self.timing['gap'],'minecraft:orange_concrete')
        settle=delay_track(w,rest,self.timing['rest'],'minecraft:lime_concrete')
        line(w,walk(tap,p(-26,-3)),{k:2 for k in range(1,9)})
        mount(w,p(-26,-3),'minecraft:comparator[facing=south,mode=subtract]')
        mount(w,p(-26,-4),DUST)
        mount(w,p(-26,-5),repeater(3))
        auto=p(self.FRONT,2)
        place(w,auto,LAMP)
        self.switches['auto']=offset(auto,2)
        place(w,self.switches['auto'],lever(2))
        mount(w,p(-33,2),repeater(0))
        place(w,p(-32,2),BODY)
        place(w,p(-31,2),wall(0))
        path=walk(p(-31,2),p(-30,2),p(-30,-3),p(-26,-3))
        line(w,path,{len(path)-2:1})
        # 采样、返回两个独立窄脉冲翻转同一枚铜灯。熄灭表示本周期完整结束。
        mark=p(-31,-2,4)
        mount(w,mark,DUST)
        r0=walk(p(-24,-6),p(-24,-7),p(-24,-11,4),p(-31,-11,4),mark)
        line(w,r0,{8:1,len(r0)-2:1})
        r1=walk(tap,p(-27,6),p(-31,6,4),mark)
        line(w,r1,{len(r1)-2:1})
        self.lamps['cycle']=p(self.FRONT,-2,4)
        line(w,walk(mark,self.lamps['cycle']),{2:1})
        place(w,self.lamps['cycle'],'minecraft:copper_bulb')
        self.timing.update(phaseA=gap,phaseB=settle+44,interval=gap+settle+44)

    def face(self):
        f,w=self.FRONT,self.w
        low=-22 if self.machine=='u5' else -16
        for y in range(low,14):
            for z in range(-22,23):
                p=(f,self.h+y,self.z+z)
                if p in w:continue
                state='black_concrete'
                if z in (-22,22) or y in (low,13):
                    state='polished_deepslate'
                elif y in (12,low+1):
                    state='sea_lantern' if z%10==0 else 'cyan_concrete'
                elif y in (-4,-10,-16) and y>low+1 and -17<=z<=16:
                    state=('blue_concrete','light_blue_concrete')[(z+17)//8%2]
                elif y in (3,9) and z!=-2:
                    state='oxidized_cut_copper'
                else:
                    if z in (-21,21) and y%4==0:state='sea_lantern'
                place(w,p,'minecraft:'+state)
        for x in range(-45,f):
            for z in range(-22,23):
                state='polished_deepslate' if x not in (-45,-35) else 'polished_basalt'
                if x==-42 and z%6==0:state='sea_lantern'
                place(w,(x,self.h+low-1,self.z+z),'minecraft:'+state)
        self.sign(11,0,'R16','图形处理器' if self.machine=='u5' else '红石计算机' if self.machine=='u6' else '中央处理器','周期 '+str(self.timing['interval'])+' gt')
        self.sign(8,-18,'复位','拨下置零','步进一轮','再拨回')
        self.sign(8,-6,'启动 / 步进','按一次','铜灯熄灭','再操作')
        self.sign(8,2,'连续运行','先开拉杆','再按启动','关杆跑完本轮')
        self.sign(8,18,'提交','数据设好后','保持到回执亮','再关闭')
        self.sign(5,-2,'上方铜灯','亮起计算中','暗下本轮结束')
        if self.machine!='u5':
            self.sign(1,-6,'停机')
            self.sign(1,-2,'等待输入')
            self.sign(1,2,'输入回执')
            if self.machine=='u6':self.sign(1,6,'绘图中')
            for z,n in [(-13,'15 — 12'),(-5,'11 — 8'),(3,'7 — 4'),(11,'3 — 0')]:
                self.sign(-5,z,'输入',n);self.sign(-11,z,'输出',n)
        else:
            self.sign(1,4,'就绪');self.sign(1,8,'回执')
            self.sign(1,-7,'颜色 + 命令','高位在左')
            for j in range(3):
                for n,z in [('X',-10),('Y',8)]:
                    self.sign(-5-6*j,z,n+str(j),'符号位在左','7 位坐标')
        self.sign(6,-13,'1 设定输入','2 选择单步','或连续运行','3 按下启动')
        self.sign(6,11,'上电先复位','等铜灯熄灭','关闭复位杆','再开始')
