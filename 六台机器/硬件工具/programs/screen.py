"""U5 drawing reference for visualizing U6 OUT operations on a 32 x 32 screen."""
from __future__ import annotations

Frame = tuple[int, ...]  # row 0 first, bit 0 at the left


def segment(x0, y0, x1, y1):
    """Sample the major axis inclusively. At an exact tie choose the lower pixel."""
    steep = abs(y1 - y0) > abs(x1 - x0)
    if steep:
        x0, y0, x1, y1 = y0, x0, y1, x1
    if x1 < x0:
        x0, y0, x1, y1 = x1, y1, x0, y0
    dx, dy = x1 - x0, y1 - y0
    if not dx:
        yield x0, y0
        return
    for i in range(dx + 1):
        delta, rem = divmod(i * dy, dx)
        x, y = x0 + i, y0 + delta + int(2 * rem > dx)
        yield (y, x) if steep else (x, y)


def triangle(a, b, c):
    def side(p, q, r):
        return (q[0] - p[0]) * (r[1] - p[1]) - (q[1] - p[1]) * (r[0] - p[0])

    # Bounding the zero-area case keeps only lattice points of the convex hull.
    xs, ys = zip(a, b, c)
    for y in range(max(0, min(ys)), min(32, max(ys) + 1)):
        for x in range(max(0, min(xs)), min(32, max(xs) + 1)):
            p = (x, y)
            edges = side(a, b, p), side(b, c, p), side(c, a, p)
            if min(edges) >= 0 or max(edges) <= 0:
                yield p


class Screen:
    def __init__(self):
        self.coords = [0] * 6
        self.back = [0] * 32
        self.front: Frame = tuple(self.back)
        self.frames: list[Frame] = []

    def _plot(self, x, y, on):
        if 0 <= x < 32 and 0 <= y < 32:
            if on:
                self.back[y] |= 1 << x
            else:
                self.back[y] &= ~(1 << x)

    def __call__(self, port: int, word: int) -> None:
        if port == 0:
            return
        if port != 7:
            self.coords[port - 1] = (word & 63) - (word & 64)
            return
        x0, y0, x1, y1, x2, y2 = self.coords
        on = bool(word & 8)
        match word & 7:
            case 0:
                self.back = [0xffffffff if on else 0] * 32
            case 1:
                self._plot(x0, y0, on)
            case 2:
                for x, y in segment(x0, y0, x1, y1):
                    self._plot(x, y, on)
            case 3:
                first, last = max(0, min(x0, x1)), min(31, max(x0, x1))
                if first <= last:
                    mask = ((2 << (last - first)) - 1) << first
                    for y in range(max(0, min(y0, y1)), min(32, max(y0, y1) + 1)):
                        self.back[y] = self.back[y] | mask if on else self.back[y] & ~mask
            case 4:
                for x, y in triangle((x0, y0), (x1, y1), (x2, y2)):
                    self._plot(x, y, on)
            case 5:
                self.front = tuple(self.back)
                self.frames.append(self.front)
            case _:
                raise ValueError(f"reserved drawing command: {word & 7}")


def render(frame: Frame) -> str:
    return "\n".join("".join("##" if row & (1 << x) else "  " for x in range(32))
                     for row in frame)
