"""U4 和 U6 共用的 256 字 × 16 位可换程序板。坐标以 a0 中继器为原点。"""

from __future__ import annotations

import argparse
import csv
import gzip
from pathlib import Path

Pos = tuple[int, int, int]
Blocks = dict[Pos, str]

WORDS = 256
BITS = 16
SETTLE_GT = 84
PITCH = 6
FIRST_ROW = 14
DATA_Z = PITCH * 8
AIR = "minecraft:air"
WIRE = "minecraft:redstone_wire"
SUPPORT = "minecraft:light_gray_concrete"
CODE = "minecraft:redstone_wall_torch[facing=east]"
TAP = "minecraft:redstone_wall_torch[facing=south]"
NORTH_TAP = "minecraft:redstone_wall_torch[facing=north]"
# 中继器方块状态的 facing 指向信号来源。常量名按信号流向命名。
EAST = "minecraft:repeater[facing=west]"
WEST = "minecraft:repeater[facing=east]"
SOUTH = "minecraft:repeater[facing=north]"
NORTH = "minecraft:repeater[facing=south]"
GROUPS = ("minecraft:white_concrete", "minecraft:cyan_concrete",
          "minecraft:yellow_concrete", "minecraft:red_concrete")
LIGHT = "minecraft:sea_lantern"
DARK = "minecraft:gray_concrete"


def _image(words: list[int]) -> list[int]:
    if len(words) > WORDS:
        raise ValueError("程序超过 256 字")
    for i, w in enumerate(words):
        if not isinstance(w, int) or not 0 <= w <= 0xffff:
            raise ValueError(f"地址 {i:02X} 的机器码超出 0000..FFFF")
    return [*words, *([0] * (WORDS - len(words)))]


def _row(address: int) -> tuple[int, int]:
    # 高半字节用有符号层号，使短程序从中央的接口层开始。
    floor = (address >> 4) - (16 if address >= 128 else 0)
    return FIRST_ROW + 3 * (address & 15), floor * 8


def slot(address: int, bit: int, origin: Pos = (0, 0, 0)) -> Pos:
    """指定地址、数据位的火把坐标。支撑色块在该点的西邻。"""
    if not (0 <= address < WORDS and 0 <= bit < BITS):
        raise ValueError("地址范围 0..255，位号范围 0..15")
    x, y = _row(address)
    ox, oy, oz = origin
    return ox + x + 1, oy + y - 3, oz + DATA_Z + PITCH * bit


def _changes(words, previous):
    new = _image(words)
    old = _image(previous) if previous is not None else None
    for a, word in enumerate(new):
        mask = word ^ old[a] if old is not None else 0xffff
        for b in range(BITS):
            if mask & (1 << b):
                yield a, b, CODE if word & (1 << b) else AIR


def patch(words: list[int], previous: list[int] | None = None,
          origin: Pos = (0, 0, 0)) -> Blocks:
    """只改程序火把。未给旧映像时重写 4096 个插槽，短程序尾部清零。"""
    return {slot(a, b, origin): state for a, b, state in _changes(words, previous)}


class _Board:
    def __init__(self):
        self.blocks: Blocks = {}
        self.pins: dict[str, Pos] = {}

    def put(self, x, y, z, block):
        pos = (x, y, z)
        if pos in self.blocks:
            raise ValueError(f"方块冲突 {pos}: {self.blocks[pos]} / {block}")
        self.blocks[pos] = block

    def line(self, x, y, z, part=WIRE, base=SUPPORT):
        self.put(x, y - 1, z, base)
        self.put(x, y, z, part)

    def tower(self, i):
        """每八格高度一圈。输入从中层向两端分发，输出从两端向中层汇合。"""
        z = i * PITCH
        read = i >= 8
        name = f"d{i - 8}" if read else f"a{i}"
        self.pins[name] = (0, 0, z)
        self.line(0, 0, z, WEST if read else EAST,
                  GROUPS[(i - 8) // 4] if read else "minecraft:lime_concrete")
        if i < 4:
            for x in range(1, 8):
                self.line(x, max(-4, 1 - x), z)
            return
        # 从北侧绕到螺旋的东北角，给上下楼梯留出通道。
        for x, dz in [(1, 0), (1, -1), *((x, -2) for x in range(1, 7)), (6, -1)]:
            self.line(x, 0, z + dz)
        for floor in range(-8, 8):
            y = floor * 8
            self.line(6, y, z)
            self.line(7, y, z, WEST if read else WIRE)
            if floor == 7:
                continue
            # 上行从西向东经过中继器，下行相反。
            relay = EAST if (floor < 0) == read else WEST
            for x, dy, dz in ((5, 1, 0), (4, 2, 0), (3, 3, 0), (3, 4, 1),
                              (3, 5, 2), (5, 5, 2), (6, 6, 2), (6, 7, 1)):
                self.line(x, y + dy, z + dz)
            self.line(4, y + 5, z + 2, relay)

    def address(self, y, bit):
        """低四位只在中央译码一次。高四位在各层选择整层。"""
        z = bit * PITCH
        direction = 1 if bit < 4 else -1
        self.line(8, y, z)
        self.line(8, y, z + direction)
        self.put(8, y, z + 2 * direction, SUPPORT)
        self.put(8, y, z + 3 * direction, TAP if bit < 4 else NORTH_TAP)
        self.line(9, y, z, EAST)
        self.line(9, y, z + 3 * direction)
        for x in range(10, FIRST_ROW + 46 if bit < 4 else 12):
            part = EAST if x in (22, 37, 52) else WIRE
            self.line(x, y, z, part, "minecraft:green_concrete")
            self.line(x, y, z + 3 * direction, part, "minecraft:blue_concrete")

    def row_select(self, index):
        """低四位逐行比较。每行一条竖直线，把不匹配信号分发到 16 层。"""
        x = FIRST_ROW + 3 * index
        for bit in range(4):
            z = bit * PITCH + (1 if index & (1 << bit) else 4)
            self.put(x, -5, z, TAP)
        for z in range(1, 38):
            self.line(x, -6, z, SOUTH if z in (15, 31) else WIRE)
        for floor in range(-8, 8):
            y = floor * 8 - 2
            self.line(x, y, 42)
            if floor == 7:
                continue
            for dz in range(1, 5):
                self.line(x, y + dz, 42 - dz)
            self.line(x + 1, y + 5, 38)
            self.line(x + 1, y + 5, 39, NORTH if floor < -1 else SOUTH)
            for dz in range(3):
                self.line(x + 1, y + 5 + dz, 40 + dz)

    def page_select(self, floor):
        """高四位逐层比较。选中时点亮 z44 的横线，撤去本层所有行的禁止信号。"""
        y = floor * 8
        for bit in range(4, 8):
            self.address(y, bit)
            z = bit * PITCH - (1 if floor & (1 << (bit - 4)) else 4)
            self.put(11, y - 1, z, NORTH_TAP)
        for z in range(20, 43):
            self.line(11, y - 2, z, SOUTH if z in (30, 42) else WIRE)
        self.put(11, y - 2, 43, SUPPORT)
        self.put(11, y - 2, 44, TAP)
        for x in range(11, FIRST_ROW + 46):
            self.line(x, y, 44, EAST if x in (25, 40, 55) else WIRE)

    def data(self, y, bit):
        """每条数据轨收集这一层 16 个码位，从东向西送入独立的竖井。"""
        z = DATA_Z + bit * PITCH
        for x in range(8, 12):
            self.line(x, y + 8 - x, z)
        for x in range(12, FIRST_ROW + 47):
            self.line(x, y - 4, z, WEST if x in (16, 31, 46) else WIRE)

    def word(self, a, code):
        """任一地址不符就让该行着电，关掉全部程序火把。"""
        x, y = _row(a)
        self.put(x, y - 1, 45, TAP)
        for z in range(43, DATA_Z + PITCH * BITS):
            base = SUPPORT
            if z >= DATA_Z:
                b, offset = divmod(z - DATA_Z, PITCH)
                if offset == 0:
                    base = GROUPS[b // 4]
                    if code & (1 << b):
                        self.put(x + 1, y - 3, z, CODE)
                elif offset <= 4:
                    base = LIGHT if offset == 1 + b % 4 else DARK
                else:
                    base = "minecraft:black_concrete"
            relay = z in (43, 59, 74, 89, 104, 119, 134)
            self.line(x, y - 2, z, SOUTH if relay else WIRE, base)
        # 从东侧看，+Z 在左。高四位用橙色，低四位用浅绿，深灰表示 0。
        for i in range(8):
            color = "minecraft:lime_concrete" if i < 4 else "minecraft:orange_concrete"
            self.put(x, y - 3, 144 + i, color if a & (1 << i) else DARK)
        self.put(x, y - 3, 152, LIGHT)


def build(words: list[int]) -> tuple[Blocks, dict[str, Pos]]:
    """生成相对坐标的原版方块表和 a0..a7、d0..d15 引脚。"""
    image = _image(words)
    board = _Board()
    for i in range(8 + BITS):
        board.tower(i)
    for bit in range(4):
        board.address(-4, bit)
    for i in range(16):
        board.row_select(i)
    for floor in range(-8, 8):
        board.page_select(floor)
        for bit in range(BITS):
            board.data(8 * floor, bit)
    for a, word in enumerate(image):
        board.word(a, word)
    return board.blocks, board.pins


def read_hex(path: Path) -> list[int]:
    return [int(line, 16) for line in path.read_text(encoding="utf-8-sig").splitlines()
            if line.strip()]


def write_sparse(path: Path, blocks: Blocks):
    writer = gzip.open if path.suffix == ".gz" else open
    with writer(path, "wt", encoding="ascii", newline="\n") as out:
        for (x, y, z), state in blocks.items():
            out.write(f"{x} {y} {z} {state}\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("image", type=Path, help="每行一个十六进制机器字的 .hex")
    parser.add_argument("--previous", type=Path, help="已装程序，指定时只改差异")
    parser.add_argument("--origin", type=int, nargs=3, default=(0, 0, 0), metavar=("X", "Y", "Z"))
    parser.add_argument("--patch", type=Path, help="写出仅含程序插槽的原版验收工具 patch 文件")
    parser.add_argument("--list", type=Path, dest="changes", help="写出供手工换码的 CSV 坐标清单")
    parser.add_argument("--board", type=Path, help="导出整块 ROM 的相对坐标稀疏文件")
    args = parser.parse_args()
    if not any((args.patch, args.changes, args.board)):
        parser.error("请选择 --patch、--list 或 --board")
    words = read_hex(args.image)
    previous = read_hex(args.previous) if args.previous else None
    changes = list(_changes(words, previous))
    if args.patch:
        write_sparse(args.patch, {slot(a, b, args.origin): s for a, b, s in changes})
    if args.changes:
        with args.changes.open("w", encoding="utf-8-sig", newline="") as out:
            rows = csv.writer(out)
            rows.writerow(["地址HEX", "数据位", "操作", "X", "Y", "Z"])
            for a, b, state in changes:
                rows.writerow([f"{a:02X}", b, "插入" if state == CODE else "移除",
                               *slot(a, b, args.origin)])
    if args.board:
        write_sparse(args.board, build(words)[0])
    print(f"{len(words)} / {WORDS} 字，{len(changes)} 个程序插槽")


if __name__ == "__main__":
    main()
