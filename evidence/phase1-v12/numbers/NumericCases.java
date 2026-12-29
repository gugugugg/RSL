import dev.rsl.core.Aggregates;
import dev.rsl.core.Json;
import dev.rsl.core.Numbers;
import dev.rsl.lang.Eval;
import dev.rsl.lang.Parser;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static dev.rsl.lang.Values.*;
import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;

public class NumericCases {
    static int cases, failed;

    static Object eval(String text) {
        return new Eval(Map.of(), "examples.rsl").eval(Parser.parseExpression("examples.rsl", text), Map.of());
    }

    static void expect(String title, Object expected, Object actual) {
        cases++;
        boolean ok = Objects.equals(actual, expected);
        if (!ok) failed++;
        System.out.println((ok ? "OK " : "BAD ") + title + " -> " + actual + (ok ? "" : ", expected " + expected));
    }

    static void expr(String text, Object expected) {
        expect(text, expected, bind(eval(text)));
    }

    static void rejects(String text, String reason) {
        try {
            Object value = bind(eval(text));
            throw new AssertionError(text + " accepted as " + value);
        } catch (IllegalArgumentException err) {
            if (!err.getMessage().contains(reason)) throw err;
            cases++;
            System.out.println("OK reject " + text + " -> " + err.getMessage());
        }
    }

    static void typed(String text, String type, String digits) {
        Object result = eval(text);
        expect(text + " type", type, typeOf(result));
        expect(text + " value", digits, result.toString());
    }

    static void verify(Object n) {
        var json = Json.GSON.toJson(Numbers.encode(n));
        var restored = Numbers.decode(com.google.gson.JsonParser.parseString(json));
        expect("JSON " + json, n, restored);
        if (n instanceof List<?> parts) {
            expect("JSON element types " + json, parts.stream().map(Eval::typeOf).toList(),
                    ((List<?>)restored).stream().map(Eval::typeOf).toList());
        } else expect("JSON type " + json, Eval.typeOf(n), Eval.typeOf(restored));
    }

    static void collections() {
        Object map = eval("Map((2,3rt),(1,2rt))");
        var nested = List.of(map,eval("Set(3rt,2rt)"),new Variant("Some",List.of(map)),new CharValue(0x1f600));
        var encoded = Json.GSON.toJson(Aggregates.encode(nested));
        var restored = (List<?>)Aggregates.decode(com.google.gson.JsonParser.parseString(encoded));
        expect("nested aggregate JSON round trip",true,Aggregates.equal(nested,restored));
        Object keys = Aggregates.builtin("keys",List.of(restored.getFirst()));
        expect("map key order",true,Aggregates.equal(List.of(2L,1L),keys));
        expect("map lookup after JSON",duration(6),Aggregates.index(restored,List.of(0,2L)));
        expect("set insertion order after JSON",duration(6),Aggregates.index(restored,List.of(1,0)));
        Object byPair = Aggregates.decode(Aggregates.encode(eval("Map(((1,2),3rt))")));
        expect("tuple key after JSON",duration(6),
                Aggregates.index(byPair,List.of(Aggregates.tuple(List.of(1L,2L)))));
        expect("Unicode code point",new CharValue(0x1f600),Aggregates.index("a😀b",List.of(1L)));
        expect("reverse by code point","b😀a",Aggregates.index("a😀b",List.of(List.of(2,1,0))));
        expect("bit slice ordering",new Bits(4,BigInteger.valueOf(13)),Aggregates.index(
                new Bits(4,BigInteger.valueOf(11)),List.of(List.of(3,2,1,0))));
        expect("multidimensional",4,Aggregates.index(List.of(List.of(1,2),List.of(3,4)),List.of(1,1)));
        try {
            Aggregates.encode(new java.util.HashMap<>(Map.of(1,2,3,4)));
            throw new AssertionError("Unordered input map accepted");
        } catch (IllegalArgumentException ex) {
            expect("reject unordered external map",true,ex.getMessage().contains("排序"));
        }
    }

    public static void main(String[] args) {
        expr("-2 ** 2",-4L);
        expr("2 ** 3 ** 2",512L);
        expr("(-7) div 3",-2L);
        expr("(-7) % 3",-1L);
        expr("7 div -3",-2L);
        expr("7 % -3",1L);
        expr("floorDiv(-1,16)",-1L);
        expr("floorMod(-1,16)",15L);
        expr("ceilDiv(5,2)",3L);
        expr("ceilDiv(-5,2)",-2L);
        expr("(2 ** 64 as BigInt)",ONE.shiftLeft(64));
        expr("2 ** 64 - 2 ** 64",0L);
        rejects("2 ** 64", "overflow");
        rejects("(100 as Int8) + (100 as Int8)", "overflow");
        typed("(100 as Int) + (100 as Int8)","Int","200");
        typed("(100 as Int8) + (100 as UInt8)","Int16","200");
        typed("(100 as UInt8) + (200 as UInt16)","UInt16","300");
        typed("(100 as Int64) + (100 as UInt64)","BigInt","200");
        typed("(100 as Int64) + (100 as Int)","Int","200");
        typed("~(0 as UInt8)","UInt8","255");
        typed("(-8 as Int8) >> 2","Int8","-2");
        rejects("(6 as Int8) ** (3 as Int16)", "overflow");
        rejects("-(1 as UInt16)", "overflow");
        rejects("(2 as UInt8) << 7", "overflow");
        rejects("(1 as Int8) >> 8", "shift count");
        rejects("(-128 as Int8) div -1", "overflow");
        rejects("(0 as Int8) + 128", "overflow");
        rejects("1 div 0", "Division by zero");
        expr("1.1 == 1.9",false);
        expr("1.1 != 1.9",true);
        expr("1 / 2",0.5);
        expr("0.1 + (0.25 as Float32)",0.35f);
        expect("direct Float32",0.1f,check(eval("0.1"),"Float32"));
        expect("decimal once",Math.nextUp(1.0f),check(eval("1.0000000596046447753906250000000000001"),"Float32"));
        rejects("(16777217 as Float32)", "lossy float conversion");
        rejects("1.5 / 0.0", "Division by zero");
        rejects("(3.6e38 as Float32)", "overflow");
        rejects("((0.1 as Float) as Float32)", "lossy float conversion");
        expr("((2**130 + 2**77 + 1) / (2**130))",Math.nextUp(1.0));
        expr("((2**130 + 2**77) / (2**130))",1.0);
        expr("((2**130 + 2**77 - 1) / (2**130))",1.0);
        expr("1 / (2**1075)",0.0);
        expr("3 / (2**1075)",Double.MIN_VALUE*2);
        expr("1 / (2**1074)",Double.MIN_VALUE);
        expr("1gt / 2 + 1gt / 2",duration(1));
        expr("10gt / 2",duration(5));
        expr("1rt == 2gt",true);
        expr("1min == 60s",true);
        expr("1h == 3600s",true);
        expr("0.05s == 1gt",true);
        expr("1s * unit.hz",1.0);
        expr("(1 * unit.block) / 3gt * 3gt == 1 * unit.block",true);
        expr("2 * unit.item / 3gt * 3gt == 2 * unit.item",true);
        rejects("1s + 2 * wall.s", "Incompatible dimensions");
        rejects("(5gt as Duration[1gt..<5gt])", "outside");
        try {
            ticks(eval("1gt / 2"));
            throw new AssertionError("Half a tick was accepted as a whole tick");
        } catch (IllegalArgumentException e) {
            expect("whole tick check", true, e.getMessage().contains("whole game ticks"));
        }
        expr("Bit(false)",new Bits(1,ZERO));
        expr("Bool(Bit(true))",true);
        expr("(11 as Bits<4>)[3..=0 step -1]",new Bits(4,BigInteger.valueOf(13)));
        expr("(11 as Bits<4>)[3]",new Bits(1,ONE));
        expr("addWrap((15 as Bits<4>),1)",new Bits(4,ZERO));
        expr("addCarry((15 as Bits<4>),1)",List.of(new Bits(4,ZERO),new Bits(1,ONE)));
        rejects("(1 as Bits<4>) == (1 as Bits<5>)", "Bits<5>");
        rejects("(1 as Bits<4>) & (1 as Bits<5>)", "same bit width");
        rejects("(1 as Bits<4>) << 4", "shift count");
        rejects("(1 as Bits<4>)[0..<0]", "非空");
        rejects("Bool((1 as Bits<4>))", "Expected Bool");
        rejects("(1 as Bits<4>) + (1 as Int)", "Bits<4>");
        for(int i=0;i<4;i++) for(int j=0;j<8;j++) {
            Bits a=new Bits(2,BigInteger.valueOf(i)), b=new Bits(3,BigInteger.valueOf(j));
            expect("sum " + i + "," + j,new Bits(4,BigInteger.valueOf(i+j)),binary("+",a,b));
            expect("product " + i + "," + j,new Bits(5,BigInteger.valueOf(i*j)),binary("*",a,b));
            expect("wrap " + i + "," + j,new Bits(3,BigInteger.valueOf((i+j)&7)),builtin("addWrap",List.of(a,b)));
            expect("sat " + i + "," + j,new Bits(3,BigInteger.valueOf(Math.min(i+j,7))),builtin("addSaturate",List.of(a,b)));
            expect("carry " + i + "," + j,List.of(new Bits(3,BigInteger.valueOf((i+j)&7)),new Bits(1,BigInteger.valueOf((i+j)>>3))),builtin("addCarry",List.of(a,b)));
        }
        expect("lossless Int to Float32",false,lossless("Int","Float32"));
        expect("lossless Power to Float32",true,lossless("Power","Float32"));
        expect("lossless PositiveInt to Float32",false,lossless("PositiveInt","Float32"));
        expect("lossless range",true,lossless("Int[-128..<128]","Int8"));
        expect("lossless range",false,lossless("Int[-129..<128]","Int8"));
        expr("contains(0..<3, 1)",true);
        expr("contains(Set(0,1,2), (1 as Int))",true);
        expr("Map((1, 19), (2, 2))[(1 as Int)] == 19",true);
        expr("keys(put(Map((1, 19), (2, 2)), 1, 3)) == List(1,2)",true);
        expr("keys(put(remove(Map((1, 19), (2, 2)), 1), 1, 3)) == List(2,1)",true);
        expr("Map((1, 9), (2, 8)).fold(0, (x,y) => x * 10 + y)",12L);
        expr("Set(3rt,2rt).fold(0gt,(x,y) => x * 10 + y)",duration(64));
        for(Object value:List.of(eval("2 ** 64"),eval("1.1"),-0.0f,0.1f,-0.0d,0.1d,0L,ONE,
                        eval("(255 as UInt8)"),eval("(15 as Bits<4>)"),eval("1gt / 3"),eval("unit.hz"),
                        eval("1 * unit.item / 3gt"),eval("addCarry((15 as Bits<4>),1)"),true,"hello")) verify(value);
        expect("plain JSON", "[1,2,3]", Json.GSON.toJson(eval("[1,2,3]")));
        expect("plain JSON signed and unsigned", "[-128,18446744073709551615]",
                Json.GSON.toJson(List.of(eval("(-128 as Int8)"),eval("((2**64 - 1) as UInt64)"))));
        expect("resolved duration range", duration(1), Numbers.check(duration(1), "Duration[(1gt/3)..=1gt]"));
        expect("resolved frequency range", unit("unit.hz"),
                Numbers.check(unit("unit.hz"), "Frequency[(1*unit.hz/2)..=2*unit.hz]"));
        collections();
        System.out.println(cases + " checks, " + failed + " failed");
        if (failed != 0) throw new AssertionError("Numeric checks failed");
    }
}
