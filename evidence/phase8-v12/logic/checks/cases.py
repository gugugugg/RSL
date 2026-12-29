"""One isolated module per independent contract, including deliberately invalid declarations."""
CASES = {}


def case(label, code, source):
    CASES[label] = (code, "module bench.meter\n\n"+source.strip().replace("ENTRY", label)+"\n")


SOCKET = """
component Socket {
    self[0,0,0] = mc.stone
    self[0,1,0] = mc.redstone_wire
    input pin: Signal<Bool> at self[0,1,0] face -X
    output level: Signal<Bool> at self[0,1,0] face +X
}
"""
PLUG = """
component Jack {
    input trigger: Signal<Bool> at self[0,1,0] face -X
    output result: Signal<Bool> at self[2,1,0] face +X
}
component Board {
    self[0..=2,0,0] = mc.stone
    self[0..=2,1,0] = mc.redstone_wire
    input trigger: Signal<Bool> at self[0,1,0] face -X
    output result: Signal<Bool> at self[2,1,0] face +X
}
impl Board for Jack
"""
PROVIDER = """
component Factory(unit: Component<Jack>) {
    place unit() as inside at (0,0,0)
    expose inside.result as readback
}
"""
case("Definition", None, PLUG + """
component Holder(unit: Component<Jack>) {
    self[0,0,0] = mc.copper_block
}
machine ENTRY { place Holder(Board) as token at (0,0,0) }
""")
case("Handle", None, PLUG + """
component Holder(unit: Instance<Board>) { place unit as inside at (0,0,0) }
machine ENTRY { place Holder(Board()) as token at (0,0,0) }
""")
case("DefinitionAsHandle", "TYPE", PLUG + """
component Holder(unit: Instance<Board>) { place unit as inside at (0,0,0) }
machine ENTRY { place Holder(Board) as token at (0,0,0) }
""")
case("HandleAsDefinition", "TYPE", PLUG + PROVIDER + """
machine ENTRY { place Factory(Board()) as token at (0,0,0) }
""")
case("FactoryBoard", None, PLUG + PROVIDER + """
machine ENTRY {
    place Factory(Board) as token at (0,0,0)
    expose token.readback as status
}
""")
wrong = PLUG.replace("face -X", "face +X", 2).replace("face +X", "face -X", 1)
case("FactoryFace", "接触面", wrong + PROVIDER + """
machine ENTRY { place Factory(Board) as unit at (0,0,0) }
""")
case("AutomaticFace", "IMPL", wrong + """
machine ENTRY { place Jack() as unit at (0,0,0) }
""")
case("SpecifiedFace", "IMPL", wrong + """
machine ENTRY { place Jack() as unit using Board at (0,0,0) }
""")
case("MovedLane", "IMPL_CONTACT", """
component Card {
    input pair: Signal<Bits<2>> at self[0,1,0..=2 step 2] face -X
}
component Swap {
    self[0,0,0..=2 step 2] = mc.stone
    self[0,1,0..=2 step 2] = mc.redstone_wire
    input pair: Signal<Bits<2>> at self[0,1,2..=0 step -2] face -X
}
impl Swap for Card
machine ENTRY { place Card() as lane using Swap at (0,0,0) }
""")

DEFAULTS = """
component Port(recovery: Duration=2rt) {
    input src: Signal<Bool> at self[0,1,0] face -X
    output dst: Signal<Bool> at self[2,1,0] face +X
}
component Real(recovery: Duration=3rt) {
    self[0..=2,0,0] = mc.stone
    self[0,1,0] = mc.redstone_wire
    self[1,1,0] = repeater(output=+X,delay=recovery)
    self[2,1,0] = mc.redstone_wire
    input src: Signal<Bool> at self[0,1,0] face -X
    output dst: Signal<Bool> at self[2,1,0] face +X
    output monitor: Signal<Bool> at self[2,1,0] face +Z
}
impl Real for Port
"""
case("OwnDefaults", None, DEFAULTS + """
machine ENTRY {
    place Real() as direct at (0,0,0)
    place Port() as via using Real at (0,0,4)
    expose direct.monitor as test
    expose via.dst as visible
}
""")
case("NoLeak", "UNKNOWN_OR_PRIVATE", DEFAULTS + """
machine ENTRY {
    place Port() as via using Real at (0,0,4)
    expose via.monitor as hidden
}
""")
case("ReadonlyAlias", "READONLY", SOCKET + """
component Observe {
    self[0,0,0] = mc.stone
    self[0,1,0] = mc.redstone_wire
    readonly input pin: Signal<Bool> at self[0,1,0] face -X
}
component Snoop {
    place Observe() as sensor at (0,0,0)
    expose sensor.pin as monitor
}
machine ENTRY {
    place Socket() as primary at (0,0,0)
    place Snoop() as secondary at (10,0,0)
    connect primary.level -> secondary.monitor auto
}
""")
case("TwoAliases", "MULTI_DRIVER", SOCKET + """
component Taps {
    place Socket() as sensor at (0,0,0)
    expose sensor.pin as listener
    expose sensor.pin as rival
}
machine ENTRY {
    place Socket() as primary at (0,0,0)
    place Socket() as secondary at (0,0,4)
    place Taps() as target at (10,0,0)
    connect primary.level -> target.listener auto
    connect secondary.level -> target.rival auto
}
""")
case("Mirrored", None, """
component Quad {
    self[0,0,0..=9 step 3] = mc.stone
    self[0,1,0..=9 step 3] = mc.redstone_wire
    output lines: Bus<4> at self[0,1,0..=9 step 3] face +X
}
component Panel {
    self[0,0,0..=9 step 3] = mc.stone
    self[0,1,0..=9 step 3] = mc.redstone_wire
    input ribbon: Signal<Bits<4>> at self[0,1,9..=0 step -3] face -X
}
machine ENTRY {
    place Quad() as sender at (0,0,9) mirror Z
    place Panel() as display at (10,0,0)
    connect sender.lines[1..=2] -> display.ribbon[1..=2] auto
    expose sender.lines as sourceBits
}
""")
for n in (3,5):
    case("Array"+str(n), None, SOCKET + """
machine Bundle(width: PositiveInt) {
    let cells = array(width,Socket())
    generate {
        for i in 0..<width {
            place cells[i] at (0,0,3*i)
        }
    }
    place Socket() as receiver at (10,0,3*(width div 2))
    connect cells[width div 2].level -> receiver.pin auto
    expose cells[width div 2].pin as drive
    expose receiver.level as reading
}
component ENTRY {
    place Bundle(COUNT) as unit at (-3,0,2)
    expose unit.drive as inputLine
    expose unit.reading as result
}
""".replace("COUNT", str(n)))
for name, code, first, last in (("CornerCut", "DIAGONAL", "0,1,0", "4,1,1"),
                                ("NoFoot", "SUPPORT", "0,1,0", "19,1,0"),
                                ("Exhausted", "WIRE_STRENGTH", "0,1,0", "16,1,0")):
    case(name, code, """
structure Base { self[0..=END,0,0] = mc.stone }
redstone ENTRY {
    place Base() as track at (0,0,0)
    wire pulseLine on track via [(FIRST),(LAST)] fixed
}
""".replace("END", "5" if name == "NoFoot" else "16").replace("FIRST", first).replace("LAST", last))
case("TouchAssembly", "WIRE_SHORT", """
structure Base { self[0..=4,0,0] = mc.stone }
redstone Row {
    place Base() as track at (0,0,0)
    wire line on track via [(0,1,0),(4,1,0)] fixed
}
component Box { place Row() as inside at (0,0,0) }
machine ENTRY {
    place Box() as one at (0,0,0)
    place Box() as two at (0,0,1)
}
""")
ORIENTED = DEFAULTS.replace("component Real(recovery: Duration=3rt) {", """component Real(recovery: Duration=3rt) {
    requires environment {
        orientationSensitive(up=+Y,forward=+Z)
        minecraft == "26.4.1"
        loader == "0.20.1"
    }""")
case("NearWire",None,SOCKET+"""
structure Underlay { self[0..=4,0,0] = mc.stone }
redstone Trace {
    place Underlay() as support at (0,0,0)
    wire privateLine on support via [(0,1,0),(4,1,0)] fixed
}
machine ENTRY {
    place Trace() as bus at (3,0,1)
    place Socket() as emitter at (0,0,0)
    place Socket() as detector at (10,0,0)
    connect emitter.level -> detector.pin auto
}
""")
case("AutoSensitive", "IMPL_EXPLICIT", ORIENTED + """
machine ENTRY { place Port() as card at (0,0,0) }
""")
case("VersionOnly", "IMPL_EXPLICIT", ORIENTED.replace("orientationSensitive(up=+Y,forward=+Z)","") + """
machine ENTRY { place Port() as card at (0,0,0) }
""")
case("InstallationSite",None,ORIENTED.replace(
    "component Port(recovery: Duration=2rt) {",
    "component Port(recovery: Duration=2rt) {\n    requires environment { dimension == mc.overworld }"
).replace(
    "orientationSensitive(up=+Y,forward=+Z)\n        minecraft",
    "dimension == mc.overworld && orientationSensitive(+Y,+Z) && minecraft"
) + """
machine ENTRY { place Port() as card using Real at (0,0,0) }
""")
for name,code,turn in (("ManualSensitive",None,""),("RotatedSensitive","INSTALLATION_ORIENTATION","forward -Z"),
                       ("ReflectedSensitive","INSTALLATION_ORIENTATION","mirror X")):
    case(name, code, ORIENTED + """
component Rack {
    place Port() as card using Real at (0,0,0)
    expose card.src as inlet
    expose card.dst as outlet
}
machine ENTRY { place Rack() as receiver at (6,0,0) TURN }
""".replace("TURN",turn))
case("WrongVersion","IMPL_ENVIRONMENT",ORIENTED.replace("26.4.1","26.4.0") + """
machine ENTRY { place Port() as card using Real at (0,0,0) }
""")
case("DoubleRotation",None,ORIENTED+"""
component Turn { place Port() as card using Real at (0,0,0) forward -Z }
machine ENTRY { place Turn() as receiver at (4,0,2) forward -Z }
""")
for label, connector, code in (("LocalWire", "auto", "CROSS_PART"), ("Phantom", "using Tunnel", "CONNECTOR_MISSING")):
    case(label, code, SOCKET + """
machine ENTRY {
    part upper in mc.overworld { place Socket() as one at (0,0,0) }
    part lower in mc.overworld { place Socket() as two at (0,0,0) }
    connect upper.one.level -> lower.two.pin METHOD
}
""".replace("METHOD", connector))
case("WrongMedium", "CONNECTOR", SOCKET + """
machine ENTRY {
    place Socket() as emitter at (-9,0,0)
    place Socket() as detector at (12,0,0)
    connect emitter.level -> detector.pin using Space
}
""")
case("NoConverter", "TYPE", SOCKET + """
component Level {
    self[0,0,0] = mc.stone
    self[0,1,0] = mc.redstone_wire
    output send: Signal<Power> at self[0,1,0] face +X
}
machine ENTRY {
    place Level() as meter at (0,0,0)
    place Socket() as sink at (7,0,0)
    connect meter.send -> sink.pin auto
}
""")

LOGIC = """
component ENTRY {
    input p: Signal<Bits<2>>
    input q: Signal<Bits<3>>
    output result: Signal<RESULT>
    logic { result = EXPRESSION }
}
"""
for trial, expr, typ, error in (
        ("WidthOrder","p < q","Bool","WIDTH"), ("WidthXor","p ^ q","Bits<3>","WIDTH"),
        ("TooFar","p[2]","Bit","INDEX"), ("TooWide","p << 2","Bits<2>","SHIFT")):
    case(trial,error,LOGIC.replace("EXPRESSION",expr).replace("RESULT",typ))
case("BuildSample","PHASE",SOCKET + """
machine ENTRY {
    place Socket() as source at (0,0,0)
    let voltage = source.level.value
}
""")
case("TinyBoard", "BOUNDS", """
component ENTRY {
    size = Size(3,2,3)
    self[4,1,1] = mc.stone
    input a: Signal<Bool>
    output b: Signal<Bool>
    logic { b = !a }
}
""")
CYCLE = """
component Loop {
    input x: Signal<Bool>
    output q: Signal<Bool>
    logic { q = !q }
}
"""
ALTERNATIVE = """
component Stable {
    input x: Signal<Bool>
    output q: Signal<Bool>
    logic { q = !x }
}
impl Stable for Loop
"""
for name, more, selection in (("LoopBare","",""),("LoopAuto",ALTERNATIVE,""),("LoopFixed",ALTERNATIVE,"using Stable")):
    case(name,"COMBINATIONAL_LOOP",CYCLE + more + """
machine ENTRY { place Loop() as inv CHOICE at (0,0,0) }
""".replace("CHOICE",selection))

LATCH = """
component ENTRY {
    input request: Signal<Bit>
    input clockIn: Clock
    output ack: Signal<Bit>
    logic {
        state held: Bit = 0
        timing on rising(clockIn) {
            setup = TIME
            hold = 16gt
            validAfter = 26gt
            minPeriod = 300gt
            minHigh = 6gt
            minLow = 6gt
        }
        on rising(clockIn) { held = request }
        ack = held
    }
}
"""
case("Payload", None, LATCH.replace("TIME","220gt"))
case("Insufficient", "TIMING", LATCH.replace("TIME","1gt"))
case("ChainedBits", None, LATCH.replace("TIME","220gt").replace("ENTRY","Latch") + """
machine ENTRY {
    place Latch() as src at (0,0,0)
    place Latch() as dst at (-120,0,0)
    connect src.ack -> dst.request auto
    expose src.request as request
    expose dst.ack as result
}
""")
COUNT = """
component ENTRY {
    input beat: Clock
    input begin: Signal<Bool>
    output number: Signal<Bits<WIDTH>>
    logic {
        state total: Bits<WIDTH> = 0
        timing on rising(beat) {
            setup = 2048gt
            hold = 36gt
            validAfter = WINDOW
            minPeriod = 2560gt
            minHigh = 8gt
            minLow = 8gt
        }
        on rising(beat) { total = begin ? 0 : addWrap(total, STEP) }
        number = total
    }
}
"""
for label, width, step, window, error in (("PlusTwo",4,2,36,None),("FiveBits",5,1,36,None),
                                          ("EightTooSoon",5,1,8,"TIMING")):
    case(label, error, COUNT.replace("WIDTH",str(width)).replace("STEP",str(step)).replace("WINDOW",str(window)+"gt"))
case("Arithmetic", None, """
component ENTRY {
    input u: Signal<Bits<2>>
    input v: Signal<Bits<2>>
    input choose: Signal<Bool>
    output product: Signal<Bits<4>>
    output sum: Signal<Bits<3>>
    output low: Signal<Bits<2>>
    output carry: Signal<Bit>
    output up: Signal<Bits<2>>
    output down: Signal<Bits<2>>
    output reversed: Signal<Bits<2>>
    output mux: Signal<Bits<2>>
    output ascending: Signal<Bool>
    logic {
        let pair = addCarry(u,v)
        product = u * v
        sum = addWide(u,v)
        low = pair[0]
        carry = pair[1]
        up = u << 1
        down = v >> 1
        reversed = u[1..=0 step -1]
        mux = choose ? u : v
        ascending = u < v
    }
}
""")

GEOMETRY = """
component PortPairs {
    self[0,1,0] = block(mc.hopper,facing="east")
    self[1,1,0] = mc.barrel
    self[0,2,3] = mc.barrel
    self[0,1,3] = block(mc.hopper,facing="east")
    self[1,1,3] = mc.barrel
    self[0,1,6] = mc.stone
    self[3,1,6] = mc.stone
    self[0,1,9] = mc.stone
    self[5,1,9] = mc.stone
    self[0..=2,0,12..=15 step 3] = mc.stone
    self[0,1,12..=15 step 3] = mc.redstone_wire
    self[1,1,12..=15 step 3] = repeater(output=+X,delay=1rt)
    self[2,1,12..=15 step 3] = mc.redstone_wire
    input small: Item at self[0,1,0] face -X
    output quickest: Item at self[1,1,0] face +X
    input large: Item at self[0,2,3] face -X
    output slowest: Item at self[1,1,3] face +X
    input narrow: Space at self[0,1,6] face -X
    output left: Space at self[3,1,6] face +X
    input wide: Space at self[0,1,9] face -X
    output right: Space at self[5,1,9] face +X
    input shortGate: Pulse at self[0,1,12] face -X
    output first: Pulse at self[2,1,12] face +X
    input longGate: Pulse at self[0,1,15] face -X
    output second: Pulse at self[2,1,15] face +X
    contract = contracts([
        transfer(small,quickest,capacity=5,delay=12gt),
        transfer(large,slowest,capacity=27,delay=24gt),
        transfer(narrow,left,clearance=2),
        transfer(wide,right,clearance=4),
        transfer(shortGate,first,pulse=3gt,delay=4gt),
        transfer(longGate,second,pulse=5gt,delay=4gt)
    ])
}
"""
case("PortPairs", None, GEOMETRY)
case("CapacityOnPulse","CONTRACT_MEDIUM", GEOMETRY.replace("PortPairs","ENTRY").replace("pulse=3gt","capacity=3"))
GATES = """
environment Bench {
    world = empty(mc.overworld)
    chunks = loaded
    mount = Pos(0,96,0)
}
testbench Limits for PortPairs() in Bench() {
    timeline {
        inject stack(mc.emerald,1) into dut[0,1,0] as fast
        inject stack(mc.quartz,1) into dut[0,2,3] as slow
        drive dut.shortGate = true
        drive dut.longGate = true
        wait 3gt
        drive dut.shortGate = false
        wait 2gt
        drive dut.longGate = false
        wait 35gt
        expect quantity(dut[1,1,0],mc.emerald)==1
        expect quantity(dut[1,1,3],mc.quartz)==1
        expect !dut.first.value && !dut.second.value
    }
}
"""
