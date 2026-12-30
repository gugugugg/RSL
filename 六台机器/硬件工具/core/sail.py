"""G32 现场绘图。只提供图元参数，像素由控制器推进。"""
from exercise import Run, vec, plus
from pathlib import Path
import argparse

SAIL = [
    (0,),
    # 弦月、星光
    (11,24,3,28,5), (11,25,2,27,6), (3,26,2,29,4), (9,4,5), (9,9,8),
    # 桅杆和小旗
    (11,15,2,15,19),(10,15,2,10,3),
    # 双帆和船舷
    (12,4,17,13,7,13,17),(12,26,17,17,4,17,17),
    (11,3,19,28,20),(11,5,21,26,21),(11,7,22,24,22),
    # 两舷的水纹和倒影
    (11,-6,24,9,24),(11,14,24,21,24),(11,26,24,35,24),
    (11,4,27,13,27),(11,18,27,25,27),(11,12,29,18,29),
    (5,)
]


def sail(folder):
    r=Run(folder,'sail',installed=True)
    r.reset()
    for command in SAIL:
        r.gpu(*command)
    # 保留刚呈现的前台，清空手动操作的命令拉杆。
    r.apply({k:0 for k in r.switch if k.startswith(('cmd','arg'))})
    r.tick(310)
    r.script.append('spawn '+vec(r.info['deck'])+' 180 90')
    r.disk('G32-Sail')
    r.finish()


if __name__=='__main__':
    p=argparse.ArgumentParser()
    p.add_argument('folder',type=Path)
    sail(p.parse_args().folder)
