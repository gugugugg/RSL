package dev.rsl.lang;

import dev.rsl.core.Aggregates;
import dev.rsl.core.Numbers;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Adds source literals, user-level types, and ordered collections to the shared scalar evaluator. */
public final class Values extends Numbers {
    private Values() {}

    public record Variant(String tag, List<Object> items, String type) implements Aggregates.Tagged {
        public Variant { items = List.copyOf(items); }
        public Variant(String tag, List<Object> items) { this(tag,items,null); }
        @Override public boolean equals(Object o) {
            return o instanceof Variant v && tag.equals(v.tag) && items.equals(v.items);
        }
        @Override public int hashCode() { return Objects.hash(tag,items); }
    }

    public static Object literal(Ast.Literal literal) {
        String text = literal.text();
        if (!literal.unit().isEmpty()) return duration(text,literal.unit());
        return switch (literal.kind()) {
            case "int" -> new IntLiteral(new BigInteger(text));
            case "float" -> new BigDecimal(text);
            case "direction", "string" -> text;
            case "char" -> new CharValue(text.codePointAt(0));
            case "bool" -> Boolean.valueOf(text);
            default -> throw new IllegalArgumentException("Unknown literal " + literal.kind());
        };
    }

    public static Object cast(Object value, String type) { return ValueTypes.convert(value,type,true); }
    public static Object check(Object value, String type) { return ValueTypes.convert(value,type,false); }
    public static Object builtin(String name, List<Object> args) { return Builtins.call(name,args); }
    public static boolean lossless(String from, String to) {
        if (Numbers.lossless(from,to)) return true;
        return ValueTypes.provesRange(from,to);
    }

    public static Object mapKey(Map<?,?> map, Object key) { return Aggregates.mapKey(map,key); }
    static boolean equal(Object a, Object b) { return Aggregates.equal(a,b); }

    public static Object binary(String op, Object a, Object b) { return Aggregates.binary(op,a,b); }
}
