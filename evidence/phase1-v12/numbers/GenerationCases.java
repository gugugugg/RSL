import dev.rsl.compiler.RslCompiler;
import dev.rsl.core.BlueprintIO;
import dev.rsl.core.Json;
import dev.rsl.core.Scenario;
import dev.rsl.core.ValueProgram;
import dev.rsl.profile.TargetProfile;
import dev.rsl.route.WorkBudget;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

public class GenerationCases {
    static TargetProfile profile;
    static int total, errors;

    static void result(String label, boolean ok, Object actual) {
        total++;
        if (!ok) errors++;
        System.out.println((ok ? "OK " : "BAD ") + label + " -> " + actual);
    }

    static RslCompiler compiler(String source) {
        return new RslCompiler(Map.of("src/rack.rsl", "module audit.numbers\n" + source), profile);
    }

    static void run(String label, String source, String error) {
        try {
            var cells = compiler(source).compile("audit.numbers.Rack").blueprint().cells();
            boolean ok = error == null && cells.size() == 1 && cells.getFirst().block().equals("minecraft:glass");
            if (label.equals("valid-repeaters")) {
                var delays = cells.stream().filter(cell -> cell.block().equals("minecraft:repeater"))
                        .map(cell -> cell.state().get("delay")).sorted().toList();
                ok = delays.equals(List.of("2", "3"));
            }
            result(label, ok, cells.stream().map(cell -> cell.block() + new TreeMap<>(cell.state())).toList());
        } catch (IllegalArgumentException ex) {
            result(label, error != null && ex.getMessage().contains(error), ex.getMessage());
        }
    }

    static void machine(String name, String definitions, String body, String condition, String error) {
        run(name, definitions + "\nmachine Rack {\n" + body +
                "\nself[0,0,0] = " + condition + " ? mc.glass : mc.stone\n}", error);
    }

    static void test(String name, String body, String condition) {
        machine(name, "", body, condition, null);
    }

    static Scenario plan(String timeline) {
        return plan("",timeline);
    }

    static Scenario plan(String functions, String timeline) {
        String source = (functions.isEmpty() ? "" : functions + "\n") + """
                machine Rack {
                    self[0,0,0] = mc.stone
                    self[0,1,0] = mc.redstone_wire
                    input start: Signal<Bool> at self[0,1,0] face -X
                }
                environment Court {
                    world = empty(mc.overworld)
                    chunks = loaded
                    mount = Pos(32, 74, 96)
                }
                testbench Time for Rack() in Court() {
                    setup { drive dut.start = false }
                    timeline {
                        %s
                    }
                }
                """.formatted(timeline);
        var plan = compiler(source).compileTest("audit.numbers.Time", null, Map.of(),
                new WorkBudget(), Map.of(), Map.of()).scenario();
        return Json.GSON.fromJson(Json.GSON.toJson(plan),Scenario.class);
    }

    static void time(String delay, boolean valid) {
        try {
            var plan = plan("wait " + delay + "\ndrive dut.start = true\nwait 1gt\nexpect dut.start.value == true");
            var drives = plan.trials().getFirst().actions().stream().filter(a -> a.kind().equals("drive"))
                    .map(a -> a.gt()).toList();
            result("wait " + delay, valid && drives.equals(List.of(0, 1)), drives);
        } catch (IllegalArgumentException ex) {
            result("wait " + delay, !valid && ex.getMessage().contains("whole game ticks"), ex.getMessage());
        }
    }

    static void frozen() {
        String functions = """
                fn capacity<T,N: PositiveInt>(xs: Array<T,N>) -> Int { return N }
                fn first<T>(xs: Range<T>) -> T { return xs[0] }
                fn total(xs: Range<Duration>) -> Duration { return xs.fold(0gt,(a,b) => a + b) }
                fn copies<T,N: PositiveInt>(x: T) -> Array<T,N> {
                    let xs: Array<T,N> = array(N,x)
                    return xs
                }
                """;
        String timeline = """
                expect 1.1 == 1.9
                let saved = 1.1
                expect saved == 1.9
                let x: Float32 = 0.1
                expect x == 0.1
                expect (2**130 + 2**77 + 1) / (2**130) > 1
                expect 1gt / 2 + 1gt / 2 == 1gt
                expect true || 1 div 0 == 0
                expect addCarry((15 as Bits<4>),1)[1] == Bit(true)
                expect (11 as Bits<4>)[3..=0 step -1] == 13
                let m: Map<Int,Duration> = Map((2,3rt),(1,2rt))
                expect keys(m)[0] == 2
                expect m[1] == 4gt
                expect len(Set((1,2))) == 1
                expect Map(((1,2),7))[(1,2)] == 7
                expect (0..=3).filter(n => n > 0).map(n => n*2).fold(0,(s,x) => s+x) == 12
                let times: Range<Duration> = 4gt..=0gt step -2gt
                expect first(times) == 4gt
                expect total(times) == 6gt
                expect first(1..=5 step 2) == 1
                expect capacity([true,false,true]) == 3
                expect copies<Int8,2>(12)[1] == 12
                """;
        var checks = plan(functions,timeline).trials().getFirst().checks();
        var labels = timeline.lines().filter(line -> line.startsWith("expect ")).toList();
        var falseChecks = List.of("expect 1.1 == 1.9","expect saved == 1.9");
        if (checks.size() != labels.size())
            throw new AssertionError("Expected " + labels.size() + " checks, got " + checks.size());
        var program = new ValueProgram() {
            @Override protected Object observation(com.google.gson.JsonObject expr, int gt, String phase) {
                throw new AssertionError("Unexpected observation in pure expression " + expr);
            }
        };
        for (int i=0; i<checks.size(); i++) {
            var check = checks.get(i);
            try {
                var actual = program.evaluate(check.expression(),check.gt(),"post");
                boolean expected = !falseChecks.contains(labels.get(i));
                result("frozen " + labels.get(i),Boolean.valueOf(expected).equals(actual),actual);
            } catch (RuntimeException ex) {
                result("frozen " + labels.get(i),false,ex + " " + check.expression());
            }
        }
    }

    public static void main(String[] args) throws Exception {
        profile = TargetProfile.read(Path.of(args[0]));
        for (int i = 1; i < args.length; i++) {
            var bp = BlueprintIO.read(Path.of(args[i]));
            var blocks = bp.cells().stream().map(cell -> cell.block()).toList();
            result("G10 " + bp.candidateId(), blocks.equals(List.of("minecraft:glass")), blocks);
        }
        time("1gt / 2", false);
        time("1gt / 2 + 1gt / 2", true);
        frozen();
        test("exact-bigint","let x: BigInt = 2 ** 64","x == 18446744073709551616");
        test("signed-unsigned","let a: Int8 = 100\nlet b: UInt8 = 100\nlet sum: Int16 = a + b","sum == 200");
        test("alias-equal","let a: Int64 = 100\nlet b: Int8 = 100","a+b == 200");
        test("integer-division","","((-7) div 3 == -2) && ((-7) % 3 == -1) && (floorDiv(-1,16) == -1) && (floorMod(-1,16) == 15)");
        test("float32","let x: Float32 = 0.1","x == 0.1");
        test("float32-round","let x: Float32 = 1.0000000596046447753906250000000000001","x > 1");
        test("fraction-round","let x = (2 ** 130 + 2 ** 77 + 1) / (2 ** 130)","x > 1");
        test("float-not-integer","let x = 1.1\nlet y = 1.9","x != y");
        test("duration","let x = 1gt / 3","x + x + x == 1gt");
        test("units","","1s * unit.hz == 1");
        test("quantity","","1 * unit.item / 3gt * 3gt == 1 * unit.item");
        test("quantity-element","let q = 1 * unit.block / 3gt","q * 3gt == 1 * unit.block");
        test("fraction-restricted","let x: Duration[(1gt/3)..=1gt] = 1gt / 2","x + x == 1gt");
        test("bits","let x: Bits<4> = 15\nlet y: Bits<4> = 1\nlet z = addCarry(x,y)","(x+y == 16) && (addWrap(x,y) == 0) && (addSaturate(x,y) == 15) && (z[0] == 0) && Bool(z[1])");
        test("bit-reverse","let x: Bits<4> = 11","x[3..=0 step -1] == 13");
        test("map-keys","let m: Map<Int,Int> = Map((1,9),(2,8))\nlet q = put(remove(m,1),1,3)","q.fold(0,(x,y) => x * 10 + y) == 21");
        test("set-order","let x = Set(3rt,2rt)","x.fold(0gt,(a,b) => a*10 + b) == 64gt");
        test("map-operators","let a = Map((1,9),(2,8))\nlet b = Map((2,7),(3,6))","keys(a | b).fold(0, (x,y) => 10 * x + y) == 123");
        test("collection-membership","let m = Map((1,9),(2,8))","(0..<3).filter(x => contains(m,x)).fold(0,(n,x) => n * 10 + m[x]) == 98");
        machine("range-proved","fn good(n: Int[0..=15]) -> Float32 { return n }","","good(3) == 3",null);
        machine("range-reject","fn bad(n: Int) -> Float32 { return n - n }","","bad(3) == 0","TYPE_MISMATCH");
        machine("x-x-reject","","var x: Int = 0\nlet y: Float32 = x - x","y == 0","TYPE_MISMATCH");
        machine("mixed-reject","fn bad(n: Int) -> Float32 { return n + (0.5 as Float32) }","","bad(3) == 3.5","TYPE_MISMATCH");
        machine("int8-overflow","","let n: Int8 = 100\nlet z: Int = n + n","z == 200","overflow");
        machine("power-overflow","","let n: Int8 = 6\nlet z = n ** (3 as Int16)","z > 0","Integer overflow: 216 outside Int8");
        machine("integer-unbound","","let n = 2 ** 64","n > 1","overflow");
        machine("quantity-reject","","let x = 1s + 1 * wall.s","x == 2s","Incompatible dimensions");
        machine("bits-shift","","let x: Bits<4> = 3","x << 4 == 0","LOGIC_SHIFT");
        machine("bits-width","","let x: Bits<4> = 3\nlet y: Bits<5> = 3","x == y","Bits");
        machine("bits-implicit","","let x: Int = 3\nlet y: Bits<4> = x","y == 3","TYPE_MISMATCH");
        machine("try-as","","let result = tryAs<UInt8>(300)","match result { Ok(v) => false, Err(msg) => true }",null);
        run("valid-repeaters","machine Rack {\nself[0..=1,0,0] = mc.stone\nself[0,1,0] = repeater(output = +X, delay = 4gt)\nself[1,1,0] = repeater(output = +X, delay = 6gt)\n}",null);
        run("invalid-repeater","machine Rack {\nself[0,0,0] = mc.stone\nself[0,1,0] = repeater(output = +X, delay = 10gt / 2)\n}","DELAY");
        machine("proven-range-expr","fn good(n: Int[0..=(2**8 - 1)]) -> Float32 { return n }","","good(255) == 255",null);
        machine("float-param","fn f(n: Float32) -> Float32 { return n }","","f(0.1) == 0.1",null);
        test("float-mixed","let x: Float32 = 0.1\nlet y: Float32 = x + 0.2","y == 0.3");
        test("try-range","let x = tryAs<Int[0..=15]>(16)","match x { Ok(v) => false, Err(msg) => true }");
        test("set-remove-insert","let s: Set<Duration> = Set(3rt,2rt,3rt)\nlet t = insert(remove(s,3rt),3rt)","t.fold(0gt,(n,x) => n * 10 + x) == 46gt");
        test("map-int","let a = Map((4,3),(1,9),(2,8))\nlet b = Map((2,7),(4,6))","keys(a & b).fold(0, (x,y) => 10 * x + y) == 42");
        test("map-equals","let x = Map((1,2),(2,3))\nlet y = Map((2,3),(1,2))","x == y");
        test("set-equals","let x = Set(2,1)\nlet y = Set(1,2)","x == y");
        test("set-range","let x = Set(1..=3)","x.fold(0,(n,v) => n * 10 + v) == 123");
        test("array-merge","let numbers = [(100 as Int8),(200 as UInt8)]","numbers[0] + numbers[1] == 300");
        test("token-range","let n: Int[0..=15] = 15","n == 15");
        test("restricted-add","let n: Int[0..=15] = 15","n + 1 == 16");
        test("wide-bits","let x: Bits<4> = 15\nlet y: Bits<5> = 31","(x+y == 46) && (x*y == 465) && (addSaturate(x,y) == 31)");
        test("power-route","let p: Power = 15\nlet x: Float32 = p","x == 15");
        test("duration-exact","let x = 1gt / 2\nlet y = x * 2 + x * 2","y == 1rt");
        test("typed-empty-set","let s = Set(1,2)\nlet u = s - s","len(u) == 0");
        test("typed-empty-map","let m = Map((1,9))\nlet r = m - m","len(r) == 0");
        test("filtered-empty","let s = Set(1,2)\nlet u = s.filter(x => false)","len(u) == 0");
        test("untyped-intersection","let u = Set(1) & Set(2)","len(u) == 0");
        test("uint-range","let n: UInt8[0..<256] = 255","n == 255");
        test("int-range","let n: Int8[-128..<128] = 127","n == 127");
        test("tuple-set","let s = Set((1,2))","len(s) == 1");
        System.out.println(total + " integration cases, " + errors + " failed");
        if (errors != 0) throw new AssertionError("Generation checks failed");
    }
}
