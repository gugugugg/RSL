"""One isolated mc-tick world. The Java host owns scheduling, checks and evidence."""
import importlib.metadata
import json
import math
import sys
from functools import cache
from itertools import chain
from time import perf_counter_ns


VERSION = {"name": "mc-tick", "binding": "0.22.0", "adapter": "rsl.mc-tick/2"}
AIR, SOURCE = "minecraft:air", "minecraft:redstone_block"
WIRE, REPEATER, COMP = "minecraft:redstone_wire", "minecraft:repeater", "minecraft:comparator"
TORCH, WALL = "minecraft:redstone_torch", "minecraft:redstone_wall_torch"
BULB, LAMP = "minecraft:waxed_copper_bulb", "minecraft:redstone_lamp"
STONE, GLASS = "minecraft:stone", "minecraft:glass"
DIRECTIONS = {"north": (0, -1), "south": (0, 1), "west": (-1, 0), "east": (1, 0)}
FALSE = {"false"}
STATES = {
    STONE: {}, GLASS: {}, SOURCE: {},
    WIRE: {"power": {"0"}, **{k: {"none", "side"} for k in DIRECTIONS}},
    REPEATER: {"delay": {"1", "2", "3", "4"}, "facing": DIRECTIONS, "locked": FALSE, "powered": FALSE},
    COMP: {"facing": DIRECTIONS, "mode": {"compare", "subtract"}, "powered": FALSE},
    TORCH: {"lit": {"true"}}, WALL: {"facing": DIRECTIONS, "lit": {"true"}},
    BULB: {"lit": {"false", "true"}, "powered": FALSE}, LAMP: {"lit": FALSE},
}
# Match the stable placement order of NativeLayout.Placement.order.
ORDER = {REPEATER: 1, COMP: 1, TORCH: 2, WALL: 2, WIRE: 3}
WIRE_VALUES = frozenset(str(i) for i in range(16))


class Refusal(Exception):
    def __init__(self, code, message, **fields):
        self.data = {"error": code, "message": message, **fields}
        super().__init__(message)


def binding():
    if sys.platform != "win32" or sys.implementation.name != "cpython" or sys.version_info[:2] != (3, 12):
        raise Refusal("UNSUPPORTED_PLATFORM", "请安装 Windows x64 CPython 3.12 预检组件。")
    try:
        actual = importlib.metadata.version("nucleation")
        if actual != VERSION["binding"]:
            raise Refusal("BINDING_VERSION", "Nucleation 版本不匹配，请重新安装预检组件。",
                          expected=VERSION["binding"], actual=actual)
        import nucleation
        nucleation.TickSimulation.max_volume()
        return nucleation
    except (importlib.metadata.PackageNotFoundError, ImportError, OSError, AttributeError) as exc:
        raise Refusal("BINDING_MISSING", "请安装 Nucleation 0.22.0 的 Windows x64 绑定。") from exc


def point(pos):
    return dict(zip("xyz", pos, strict=True))


def checked(pos):
    if len(pos) != 3 or any(type(v) is not int for v in pos):
        raise Refusal("INVALID_POSITION", "方块坐标必须包含三个整数。")
    x, y, z = pos
    if not (-30000000 <= x < 30000000 and -30000000 <= z < 30000000 and -64 <= y < 320):
        raise Refusal("WORLD_BOUNDS", "位置超出主世界的可安装范围。", position=point(pos))
    return tuple(pos)


def state(name, props, pos):
    rules = STATES.get(name)
    if rules is None:
        raise Refusal("UNSUPPORTED_BLOCK", "静态红石电路预检尚未支持此方块。",
                      position=point(pos), block=name)
    if (not isinstance(props, dict) or props.keys() != rules.keys()
            or any(not isinstance(v, str) or v not in rules[k] for k, v in props.items())
            or name == WIRE and len({props[k] for k in DIRECTIONS}) != 1):
        raise Refusal("UNSUPPORTED_STATE", "初始方块状态不完整或超出已验证范围。",
                      position=point(pos), block=name, properties=props,
                      supported={k: sorted(v) for k, v in rules.items()})
    if name == WIRE:
        # NativeLayout starts default dust connected so a later input can energize it.
        props = {**props, **dict.fromkeys(DIRECTIONS, "side")}
    fields = ",".join(f"{k}={v}" for k, v in sorted(props.items()))
    return name, props, name + ("[" + fields + "]" if fields else "")


def decode(request):
    palette = request.get("palette")
    decoded = {}
    cells = {}
    for row in request["blocks"]:
        pos = checked(row[:3])
        if pos in cells:
            raise Refusal("CELL_COLLISION", "同一位置存在多个方块。", position=point(pos))
        if palette is None:
            _, _, _, name, props = row
            cells[pos] = state(name, props, pos)
        else:
            _, _, _, index = row
            if type(index) is not int or not 0 <= index < len(palette):
                raise Refusal("INVALID_PALETTE", "方块的调色板索引无效。", position=point(pos))
            if index not in decoded:
                decoded[index] = state(*palette[index], pos)
            cells[pos] = decoded[index]
    if not cells:
        raise Refusal("EMPTY_LAYOUT", "没有可装载的方块。")
    return cells


def validate(cells, ports, drivers):
    for pos, (name, props, _) in cells.items():
        x, y, z = pos
        if name == WALL:
            dx, dz = DIRECTIONS[props["facing"]]
            support = (x - dx, y, z - dz)
        elif name in (WIRE, REPEATER, COMP, TORCH):
            support = (x, y - 1, z)
        else:
            continue
        base = cells[support][0] if support in cells else AIR
        if base not in (STONE, GLASS, SOURCE, BULB, LAMP):
            raise Refusal("UNSUPPORTED_SUPPORT", "缺少支撑，或支撑方块超出已验证范围。",
                          position=point(pos), block=name, support=point(support), actual=base)
    for key, pos in ports.items():
        name = cells[pos][0] if pos in cells else AIR
        if name in (AIR, COMP, STONE, GLASS):
            raise Refusal("UNSUPPORTED_CONTACT", "无法核实该接点的布尔信号。",
                          port=key, position=point(pos), block=name)
    used = set()
    for key, pos in drivers.items():
        if key not in ports or sum(abs(a - b) for a, b in zip(pos, ports[key])) != 1:
            raise Refusal("INVALID_DRIVER", "驱动夹具必须紧邻同名接点。", port=key, position=point(pos))
        if pos in cells or pos in used:
            raise Refusal("DRIVER_COLLISION", "驱动夹具位置已被占用。", port=key, position=point(pos))
        used.add(pos)


@cache
def parse(text):
    name, _, fields = text.partition("[")
    return name, dict(item.split("=", 1) for item in fields.rstrip("]").split(",") if item)


class World:
    def __init__(self, nuc):
        self.nuc = nuc
        self.sim = None
        self.context = {}

    def local(self, pos):
        return tuple(a - b for a, b in zip(pos, self.origin))

    def install(self, request):
        start = perf_counter_ns()
        self.context["loadedCells"] = 0
        cells = decode(request)
        self.ports, self.drivers = (
            {key: checked([p[k] for k in "xyz"]) for key, p in request[field].items()}
            for field in ("ports", "drivers"))
        # Empty, static layout. Include adjacent updates, contacts and every off-board driver.
        lo = list(next(iter(cells)))
        hi = lo.copy()
        for p in chain(cells, self.ports.values(), self.drivers.values()):
            for i in range(3):
                if p[i] < lo[i]:
                    lo[i] = p[i]
                if p[i] > hi[i]:
                    hi[i] = p[i]
        self.origin = [v - 2 for v in lo]
        size = [b - a + 5 for a, b in zip(lo, hi)]
        volume = math.prod(size)
        limit = self.nuc.TickSimulation.max_volume()
        bounds = dict(origin=self.origin, dimensions=size, volume=volume, limit=limit)
        if volume > limit:
            raise Refusal("VOLUME_LIMIT", "包含驱动、接点及邻域的包围盒超过 mc-tick 容量。", **bounds)
        validate(cells, self.ports, self.drivers)
        # Settle the complete circuit at tick zero. Placing dust into a running
        # world can miss power from a torch or redstone block installed first.
        scene = self.nuc.Schematic.create("rsl")
        points = [0, 0, 0, *(s - 1 for s in size)]
        indices = [0, 0]
        palette = {AIR: 0}
        comparators = []
        for pos in sorted(cells, key=lambda p: ORDER.get(cells[p][0], 0)):
            name, _, text = cells[pos]
            points.extend(self.local(pos))
            indices.append(palette.setdefault(text, len(palette)))
            if name == COMP:
                comparators.append(pos)
        if scene.set_blocks_indexed(points, indices, json.dumps(list(palette))) != len(indices):
            raise Refusal("INSTALLATION_FAILED", "无法完整装载候选及其世界边界。", **bounds)
        if comparators:
            for pos in comparators:
                self.context.update(position=point(pos), block=COMP)
                scene.set_block_entity(*self.local(pos), COMP, "{OutputSignal:0}")
            self.context = {"loadedCells": 0}
            audit = json.loads(self.nuc.TickSimulation.block_entity_audit_json(scene))
            if audit["missing_total"]:
                raise Refusal("INSTALLATION_FAILED", "比较器缺少方块实体初值。", missing=audit["missing_total"])
        self.context["uncertain"] = True
        self.sim = self.nuc.TickSimulation.from_schematic(
            scene, self.nuc.TickSettleMode.Placement, *self.origin, "")
        self.context = {"loadedCells": len(cells)}
        self.check_engine(0)
        self.contacts = {key: cells[p][0] for key, p in self.ports.items()}
        for pos, (name, props, _) in cells.items():
            self.context.update(position=point(pos), block=name)
            actual, fields = parse(self.sim.get_block(*self.local(pos)))
            fixed = ("facing", "delay", "mode")
            if actual != name or any(fields.get(k) != props[k] for k in fixed if k in props):
                raise Refusal("INSTALLATION_DIVERGENCE", "已安装方块与候选要求不一致。",
                              expected=props, actualBlock=actual, actual=fields)
        self.sim.clear_changes()
        return dict(**VERSION, **bounds, cells=len(cells), tick=0, installMs=(perf_counter_ns() - start) / 1e6)

    def check_engine(self, tick):
        if self.sim.refusal_detail():
            raise Refusal("BACKEND_REFUSAL", self.sim.refusal_detail())
        if self.sim.tick_count() != tick:
            raise Refusal("CLOCK_DIVERGENCE", "工作进程的时钟与预期不符。", expected=tick)

    def contact(self, key):
        pos = self.ports[key]
        self.context.update(port=key, position=point(pos))
        name, props = parse(self.sim.get_block(*self.local(pos)))
        if name == self.contacts[key]:
            if name == SOURCE:
                return 15
            if name == WIRE and props.get("power") in WIRE_VALUES:
                return int(props["power"])
            field = "powered" if name == REPEATER else "lit"
            if name in (REPEATER, TORCH, WALL, BULB, LAMP) and props.get(field) in ("true", "false"):
                return 15 if props[field] == "true" else 0
        raise Refusal("CONTACT_UNAVAILABLE", "接点缺失或无法读取。", block=name)

    def driver(self, key):
        pos = self.drivers[key]
        self.context.update(port=key, position=point(pos))
        name, _ = parse(self.sim.get_block(*self.local(pos)))
        if name not in (AIR, SOURCE):
            raise Refusal("DRIVER_UNAVAILABLE", "驱动位置需要空气或红石块。", block=name)
        return 15 if name == SOURCE else 0

    def drive(self, key, requested):
        if key not in self.drivers or type(requested) is not int or requested not in (0, 15):
            raise Refusal("UNSUPPORTED_DRIVE", "请使用已知输入端口的布尔驱动。", port=key)
        tick = self.sim.tick_count()
        if self.driver(key) != requested:
            self.sim.place_block(*self.local(self.drivers[key]), SOURCE if requested else AIR)
        self.check_engine(tick)
        driver = self.driver(key)
        self.context["driver"] = driver
        contact = self.contact(key)
        applied = requested == driver and bool(requested) == bool(contact)
        return dict(tick=tick, driver=driver, contact=contact, status="APPLIED" if applied else "MISMATCH")

    def dispatch(self, command):
        op = command["op"]
        if op == "install" and self.sim is None:
            return self.install(command)
        if self.sim is None:
            raise Refusal("NOT_INSTALLED", "电路尚未装载。")
        if op == "drive":
            return self.drive(command["port"], command["requested"])
        if op != "advance" and (op != "read" or type(command.get("advance")) is not bool):
            raise Refusal("INVALID_COMMAND", "已装载的电路只接受读取、推进和驱动请求。")
        tick = self.sim.tick_count()
        if op == "advance" or command["advance"]:
            tick += 1
            self.sim.run_checked(1)
            self.check_engine(tick)
            self.sim.clear_changes()
        if op == "advance":
            return dict(tick=tick)
        values, drivers = {}, {}
        self.context.update(values=values, drivers=drivers)
        for key in self.ports:
            values[key] = self.contact(key)
        for key in self.drivers:
            drivers[key] = self.driver(key)
        return dict(tick=tick, values=values, drivers=drivers)

    def reply(self, line):
        self.context = {}
        try:
            return self.dispatch(json.loads(line))
        except Refusal as exc:
            problem = exc.data
        except self.nuc.NucleationError:
            reason = self.nuc.TickSimulation.last_error_detail()
            problem = dict(error="BACKEND_REFUSAL", message=reason or "mc-tick 拒绝本次操作。")
        except (ValueError, TypeError, KeyError, IndexError, AttributeError):
            problem = dict(error="INVALID_COMMAND", message="请求或方块状态编码无效。")
        except Exception as exc:
            problem = dict(error="BACKEND_FAILURE", message="预检工作进程异常。", exception=type(exc).__name__)
        if self.sim is not None:
            self.context["tick"] = self.sim.tick_count()
        return {**self.context, **problem}


def emit(result):
    # Use bytes to avoid the Windows console code page changing UTF-8 port names.
    sys.stdout.buffer.write(json.dumps(result, separators=(",", ":")).encode("utf-8") + b"\n")
    sys.stdout.buffer.flush()


def main():
    try:
        nuc = binding()
    except Refusal as exc:
        # Consume the request before replying so a large install cannot mask the
        # diagnostic with a broken pipe on the host.
        if sys.argv[1:] != ["--version"]:
            sys.stdin.buffer.readline()
        emit(exc.data)
        return 1
    if sys.argv[1:] == ["--version"]:
        emit(dict(**VERSION, limit=nuc.TickSimulation.max_volume()))
        return 0
    world = World(nuc)
    for line in sys.stdin.buffer:
        result = world.reply(line)
        emit(result)
        if "error" in result:
            return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
