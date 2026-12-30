"""按出厂存档复演换码、交互和屏幕效果。"""
from exercise import Run
import argparse

CASES={
    'cpu':[('probe',[0x1234]),('sort',[4,3,1,3,-2]),('muldiv',[7,3])],
    'calc':[('calc',[1,2,7,10,0,11,8,5,9,-3,10,2,0,6])],
    'bars':[('bars',[3,3,1,1,0])],
    'tide':[('tide',[0x1100,1,3,0,5,0x6600,6])],
    'input':[('beacon',[21])],
}
NAMES={'sort':'R16-Sort','muldiv':'R16-MulDiv','calc':'R16-Calculator','bars':'R16-Bars','tide':'R16-Tide'}


def programs(folder, label):
    r=Run(folder,label,installed=True)
    for image, inputs in CASES[label]:
        r.reset(image)
        if image in NAMES:
            r.disk(NAMES[image])
        r.cpu(inputs)
    r.finish()


if __name__=='__main__':
    p=argparse.ArgumentParser()
    p.add_argument('folder')
    p.add_argument('case',choices=CASES)
    opt=p.parse_args()
    programs(opt.folder,opt.case)
