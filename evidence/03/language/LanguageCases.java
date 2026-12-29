import dev.rsl.lang.Ast.Decl;
import dev.rsl.lang.Eval;
import dev.rsl.lang.Parser;
import dev.rsl.lang.SyntaxError;
import dev.rsl.lang.Values;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.rsl.lang.Values.*;

/** Run expressions through the production parser, binder and evaluator. */
public final class LanguageCases {
    private static final Path ROOT = Path.of("evidence/03/language");
    private static Eval evaluator;
    private static int total, failures;

    private static Eval evaluator() throws Exception {
        var main = new LinkedHashMap<String,Decl>();
        var helpers = new LinkedHashMap<String,Decl>();
        for (String file : List.of("sample.rsl", "helpers.rsl")) {
            var program = Parser.parse(file, Files.readString(ROOT.resolve(file)));
            for (Decl d : program.declarations()) {
                if (file.equals("sample.rsl")) main.put(d.name(), d);
                else {
                    helpers.put(d.name(), d);
                    if (d.exported()) main.put("helpers." + d.name(), d);
                }
            }
        }
        return new Eval(main, "sample.rsl", d -> d.span().file().equals("sample.rsl") ? main : helpers);
    }

    private static Object eval(String text) {
        return evaluator.eval(Parser.parseExpression("case-" + (total+1) + ".rsl", text), Map.of());
    }

    private static String show(Object value) {
        if (value instanceof Set<?> set) value = set.stream().map(Object::toString).sorted().toList();
        return String.valueOf(value).replace("\n", "\\n").replace("\t", "\\t");
    }

    private static void row(String expression, Object expected, Object actual, boolean pass) {
        if (!pass) failures++;
        System.out.printf("%03d\t%s\t%s\t%s\t%s%n", ++total, pass ? "PASS" : "FAIL",
                show(expression), show(expected), show(actual));
    }

    private static void expect(String source, Object expected) {
        try {
            Object value = eval(source);
            row(source, expected, value, expected.equals(value));
        } catch (RuntimeException e) {
            row(source, expected, e.getMessage(), false);
        }
    }

    private static void reject(String source, String reason) {
        try {
            row(source, "reject: " + reason, eval(source), false);
        } catch (SyntaxError e) {
            row(source, "reject: " + reason, e.getMessage(), e.getMessage().contains(reason));
        }
    }

    public static void main(String[] args) throws Exception {
        evaluator = evaluator();
        System.out.println("case\tstatus\texpression\texpected\tobserved");
        expect("2rt + 2rt", duration(8));
        expect("10gt / 2", duration(5));
        expect("0.05s", duration(1));
        expect("1min == 60s", true);
        expect("1h == 3600s", true);
        expect("1Hz * 1s", 1.0);
        expect("1block / 3gt * 3gt == 1block", true);
        expect("3items / 1gt * 3gt == 9items", true);
        expect("4gt as Duration[1gt..<5gt]", duration(4));
        reject("1wall.s + 1s", "Incompatible dimensions");
        reject("5gt as Duration[1gt..<5gt]", "outside");
        reject("0gt / 0", "Division by zero");
        Object half = eval("1gt / 2");
        try {
            row("Values.ticks(1gt / 2)", "reject", Values.ticks(half), false);
        } catch (IllegalArgumentException e) {
            row("Values.ticks(1gt / 2)", "reject: whole ticks", e.getMessage(), e.getMessage().contains("whole game ticks"));
        }
        expect("-2**2", -4L);
        expect("2**3**2", 512L);
        expect("-5 div 2", -2L);
        expect("-5 % 2", -1L);
        expect("floorDiv(-1,16)", -1L);
        expect("floorMod(-1,16)", 15L);
        expect("ceilDiv(-5,2)", -2L);
        expect("ceilDiv(5,2)", 3L);
        expect("1 + 2 << 3 & 31 ^ 2 | 32", 58L);
        expect("!true || false && false ? 0 : 42", 42L);
        expect("3.5 as Float32", 3.5F);
        reject("16777217 as Float32", "lossy float conversion");
        reject("1.5 as Int", "rounding policy");
        expect("round(2.5) as Int", 2L);
        expect("1.0 as Int", 1L);
        reject("0 as PositiveInt", "outside");
        expect("15 as Power", 15L);
        reject("16 as Power", "outside");
        expect("(2 as BigInt) ** 128", BigInteger.ONE.shiftLeft(128));
        reject("9223372036854775807 + 1", "overflow");
        reject("128 as Int8", "overflow");
        reject("(-1) as UInt32", "overflow");
        reject("(255 as UInt8) + 1", "overflow");
        reject("1 / 0", "Division by zero");
        expect("~(0 as UInt8) == 255", true);
        expect("18446744073709551615 as UInt64 == 18446744073709551615", true);
        expect("tryAs<UInt8>(256) == tryAs<UInt8>(256)", true);
        expect("Some(0) as Optional<Int>", new Variant("Some", List.of(0L)));
        expect("None() as Optional<Bool>", new Variant("None", List.of()));
        expect("Err(\"故障\") as Result<Int,String>", new Variant("Err", List.of("故障")));
        expect("addWrap(15 as Bits<4>,1)", new Bits(4, BigInteger.ZERO));
        expect("addSaturate(15 as Bits<4>,1)", new Bits(4, BigInteger.valueOf(15)));
        expect("addCarry(15 as Bits<4>,1)", List.of(new Bits(4, BigInteger.ZERO), new Bits(1, BigInteger.ONE)));
        expect("(15 as Bits<4>) + 1", new Bits(5, BigInteger.valueOf(16)));
        expect("slice(11 as Bits<4>,0,2)", new Bits(2, BigInteger.valueOf(3)));
        reject("16 as Bits<4>", "does not fit");
        reject("(7 as Bits<4>) as Bits<3>", "requires a slice");
        expect("slice([1,2,3],0,2)", List.of(1L,2L));
        expect("[1,2] as Array<Int,2>", List.of(1L,2L));
        reject("[1,2] as Array<Int,1>", "length");
        expect("Set(1,2) & Set(2,3)", Set.of(2L));
        expect("Set(1,2) | Set(2,3)", Set.of(1L,2L,3L));
        expect("keys(Map((\"b\",2),(\"a\",1)))", List.of("b","a"));
        expect("('中',true) as (Char,Bool)", List.of(new CharValue('中'),true));
        expect("'😀' as Int", 128512L);
        expect("\"汉字\\n\\u7532\"", "汉字\n甲");
        expect("[1,2,3,4].map(twice)", List.of(2L,4L,6L,8L));
        expect("[2,4,6,8].filter(dividesByFour)", List.of(4L,8L));
        expect("[4,8].fold(0,add)", 12L);
        reject("foreign()", "foreign");
        reject("1 as foreign", "foreign");
        reject("9007199254740993 + 1.0", "lossy float conversion");
        reject("16777217 * (1.0 as Float32)", "lossy float conversion");
        expect("9007199254740993 > 9007199254740992.0", true);
        expect("2 + 1.5", 3.5);
        reject("0..1", "指明区间终点");
        reject("0 < 1 < 2", "连续比较");
        reject("'ab'", "恰好一个字符");
        reject("3 + 中文", "无法识别");
        reject("/* unclosed", "块注释");

        expect("rowCount(10,4)", 3L);
        expect("capacity([3,4,5])", 3L);
        expect("capacity<Int,3>([3,4,5])", 3L);
        expect("defaults()", 6L);
        expect("defaults(b=8,a=1)", 9L);
        expect("defaults(5)", 15L);
        expect("positiveSum([1,-2,4])", 5L);
        expect("pair().right", 4L);
        expect("PortPair<Bool>(true,false).left", true);
        expect("identity<String>(\"测试\")", "测试");
        expect("match Some(0) { Some(n) => n, None => 99 }", 0L);
        expect("match None { Some(n) => n, None => 99 }", 99L);
        expect("match tryAs<UInt8>(256) { Ok(n) => 1, Err(e) => 0 }", 0L);
        expect("match Fit.Wider { Fit.Exact => 1, Fit.Wider => 2, Fit.TooSmall => 3 }", 2L);
        expect("match false { true => 1, false => 2 }", 2L);
        expect("[3,4] as Array<Width,2>", List.of(3L,4L));
        expect("helpers.resolve()", 8L);
        expect("helpers.resolve(helper())", 46L);
        expect("0..<16 step 2", new Eval.Range(0,16,false,2));
        expect("5..=1 step -2", new Eval.Range(5,1,true,-2));
        reject("a()", "a -> b -> a");
        reject("updateLet()", "not mutable");
        reject("rowCount(0,1)", "expected Width");
        reject("defaults(1,a=2)", "Duplicate argument");
        reject("defaults(z=3)", "Unknown parameter");
        reject("capacity<Int,2>([3,4,5])", "length");
        reject("match Some(3) { Some(n) => n }", "Missing patterns");
        reject("Fit.Unknown", "unknown variant");
        reject("[0,4] as Array<Width,2>", "outside");

        if (failures != 0) throw new AssertionError(failures + " failed out of " + total);
    }
}
