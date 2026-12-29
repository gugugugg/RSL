package dev.rsl.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonSerializationContext;
import com.google.gson.JsonSerializer;
import com.google.gson.TypeAdapter;
import com.google.gson.annotations.JsonAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;

import java.io.IOException;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static dev.rsl.core.NumericTypes.*;
import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;

/** The compiler and the offline judge use the same typed scalar operations. */
public abstract class Numbers {
    protected Numbers() {}
    private static final String ZERO_DIVISOR = "Division by zero（除数不能为零）";

    public record CharValue(int codePoint) {
        public CharValue {
            if (!Character.isValidCodePoint(codePoint) || codePoint >= 0xd800 && codePoint <= 0xdfff)
                throw new IllegalArgumentException("Invalid Unicode scalar");
        }
        @Override public String toString() { return Character.toString(codePoint); }
    }

    /** Exact until an operand, declaration, or argument supplies a type. */
    @JsonAdapter(IntLiteral.Adapter.class)
    public static final class IntLiteral extends Number {
        @java.io.Serial private static final long serialVersionUID = 1L;
        private final BigInteger value;
        public IntLiteral(BigInteger value) { this.value = value; }
        public BigInteger value() { return value; }
        @Override public int intValue() { return value.intValue(); }
        @Override public long longValue() { return value.longValue(); }
        @Override public float floatValue() { return value.floatValue(); }
        @Override public double doubleValue() { return value.doubleValue(); }
        @Override public String toString() { return value.toString(); }
        @Override public int hashCode() { return value.hashCode(); }
        @Override public boolean equals(Object o) { return o instanceof IntLiteral n && n.value.equals(value); }

        /** Ordinary manifest and game data use JSON numbers. Assertions carry a separate type tag. */
        public static final class Adapter extends TypeAdapter<IntLiteral> {
            @Override public void write(JsonWriter out, IntLiteral n) throws IOException { out.value(n.value); }
            @Override public IntLiteral read(JsonReader in) throws IOException { return new IntLiteral(new BigInteger(in.nextString())); }
        }
    }

    @JsonAdapter(Fixed.Serializer.class)
    public static final class Fixed extends Number {
        @java.io.Serial private static final long serialVersionUID = 1L;
        private final BigInteger value;
        private final int width;
        private final boolean signed;
        private Fixed(BigInteger value, int width, boolean signed) {
            this.value = value;
            this.width = width;
            this.signed = signed;
            if (signed ? value.bitLength() >= width : value.signum() < 0 || value.bitLength() > width)
                throw new IllegalArgumentException("Integer overflow: " + value + " outside " + type());
        }
        public String type() { return (signed ? "Int" : "UInt") + width; }
        public int width() { return width; }
        public boolean signed() { return signed; }
        public BigInteger value() { return value; }
        @Override public int intValue() { return value.intValue(); }
        @Override public long longValue() { return value.longValue(); }
        @Override public float floatValue() { return value.floatValue(); }
        @Override public double doubleValue() { return value.doubleValue(); }
        @Override public String toString() { return value.toString(); }
        @Override public int hashCode() { return Objects.hash(value,width,signed); }
        @Override public boolean equals(Object o) {
            return o instanceof Fixed n && n.width == width && n.signed == signed && n.value.equals(value);
        }
        public static final class Serializer implements JsonSerializer<Fixed> {
            @Override public JsonElement serialize(Fixed n, Type type, JsonSerializationContext context) {
                return new JsonPrimitive(n.value);
            }
        }
    }

    public record Bits(int width, BigInteger value) {
        public Bits {
            if (width <= 0 || value.signum() < 0 || value.bitLength() > width)
                throw new IllegalArgumentException(value + " does not fit Bits<" + width + ">");
        }
        public Bits slice(int start, int end) {
            if (start < 0 || end > width || end <= start)
                throw new IllegalArgumentException("Invalid bit slice [" + start + "," + end + ")");
            return new Bits(end-start,value.shiftRight(start).and(mask(end-start)));
        }
        public Bits slice(Iterable<?> indices) {
            int count = 0;
            BigInteger result = ZERO;
            for (Object index : indices) {
                int i = integer(index);
                if (i < 0 || i >= width) throw invalid("bit index",i,width);
                if (value.testBit(i)) result = result.setBit(count);
                count++;
            }
            if (count == 0) throw invalid("位组切片必须是非空整数范围",indices);
            return new Bits(count,result);
        }
    }

    /** Exponents in game ticks, wall seconds, blocks, degrees, and items. */
    public record Dimension(int game, int wall, int length, int angle, int items) {
        Dimension combine(Dimension b, int sign) {
            return new Dimension(game + sign*b.game, wall + sign*b.wall, length + sign*b.length,
                    angle + sign*b.angle, items + sign*b.items);
        }
        public String type() {
            if (equals(SCALAR)) return "Float";
            if (equals(GAME)) return "Duration";
            if (equals(WALL)) return "WallDuration";
            if (equals(LENGTH)) return "Length";
            if (equals(ANGLE)) return "Angle";
            if (equals(COUNT)) return "ItemCount";
            if (equals(FREQUENCY)) return "Frequency";
            return "Quantity<" + game + "," + wall + "," + length + "," + angle + "," + items + ">";
        }
    }
    static final Dimension SCALAR = new Dimension(0,0,0,0,0);
    static final Dimension GAME = new Dimension(1,0,0,0,0);
    static final Dimension WALL = new Dimension(0,1,0,0,0);
    static final Dimension LENGTH = new Dimension(0,0,1,0,0);
    static final Dimension ANGLE = new Dimension(0,0,0,1,0);
    static final Dimension COUNT = new Dimension(0,0,0,0,1);
    static final Dimension FREQUENCY = new Dimension(-1,0,0,0,0);

    public record Quantity(BigInteger numerator, BigInteger denominator, Dimension dimension) {
        public Quantity {
            if (denominator.signum() == 0) throw new IllegalArgumentException(ZERO_DIVISOR);
            BigInteger divisor = numerator.gcd(denominator);
            if (denominator.signum() < 0) divisor = divisor.negate();
            numerator = numerator.divide(divisor);
            denominator = denominator.divide(divisor);
        }
        @Override public String toString() {
            String number = numerator + (denominator.equals(ONE) ? "" : "/" + denominator);
            if (dimension.equals(GAME)) return number+"gt";
            if (dimension.equals(WALL)) return number+"wall.s";
            return number+" "+dimension.type();
        }
    }

    public static String typeOf(Object value) {
        return switch (value) {
            case IntLiteral l -> "IntLiteral";
            case BigDecimal d -> "FloatLiteral";
            case BigInteger b -> "BigInt";
            case Fixed f -> f.type();
            case Float f -> "Float32";
            case Double d -> "Float";
            case Number n -> "Int";
            case Bits b -> bits(b.width);
            case Quantity q -> q.dimension.type();
            case null, default -> null;
        };
    }
    public static String commonType(String a, String b) { return common(a,b); }
    public static String commonType(List<String> types) { return common(types); }
    public static String binaryType(String op, String a, String b) { return NumericTypes.binary(op,a,b); }
    public static boolean lossless(String from, String to) { return NumericTypes.lossless(from,to); }
    public static Object bind(Object value) {
        if (value instanceof IntLiteral n) return represented(n.value,"Int");
        if (value instanceof BigDecimal d) return finite(d.doubleValue());
        if (value instanceof Integer || value instanceof Short || value instanceof Byte) return ((Number)value).longValue();
        return value;
    }

    public static Quantity unit(String name) {
        return switch (name) {
            case "wall.s" -> new Quantity(ONE,ONE,WALL);
            case "unit.block" -> new Quantity(ONE,ONE,LENGTH);
            case "unit.deg" -> new Quantity(ONE,ONE,ANGLE);
            case "unit.item" -> new Quantity(ONE,ONE,COUNT);
            case "unit.hz" -> new Quantity(ONE,BigInteger.valueOf(20),FREQUENCY);
            default -> throw new IllegalArgumentException("Unknown unit " + name);
        };
    }
    private static Quantity quantity(BigDecimal d, Dimension dimension) {
        if (d.scale() <= 0) return new Quantity(d.toBigIntegerExact(),ONE,dimension);
        return new Quantity(d.unscaledValue(),BigInteger.TEN.pow(d.scale()),dimension);
    }
    public static Quantity duration(int gt) { return new Quantity(BigInteger.valueOf(gt),ONE,GAME); }
    public static Quantity duration(String text, String unit) {
        int scale = switch (unit) {
            case "gt" -> 1;
            case "rt" -> 2;
            case "s" -> 20;
            case "min" -> 1200;
            case "h" -> 72000;
            default -> throw new IllegalArgumentException("Unknown game time unit " + unit);
        };
        return quantity(new BigDecimal(text).multiply(BigDecimal.valueOf(scale)),GAME);
    }
    public static boolean isTime(Object value) { return value instanceof Quantity q && q.dimension.equals(GAME); }
    public static int ticks(Object value) {
        if (!(value instanceof Quantity q) || !isTime(q)) throw new IllegalArgumentException("Expected game time, got " + value);
        if (!q.denominator.equals(ONE)) throw new IllegalArgumentException("Expected whole game ticks, got " + q);
        return integer(q.numerator);
    }
    public static boolean bool(Object value) {
        if (value instanceof Boolean b) return b;
        throw new IllegalArgumentException("Expected Bool, got " + value);
    }
    public static int integer(Object value) {
        BigInteger n = whole(value);
        if (n.bitLength() > 31) throw new IllegalArgumentException("Expected integer in 32-bit range, got " + value);
        return n.intValue();
    }
    public static BigInteger whole(Object value) {
        if (value instanceof IntLiteral n) return n.value;
        if (value instanceof BigInteger n) return n;
        if (value instanceof Fixed n) return n.value;
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long)
            return BigInteger.valueOf(((Number)value).longValue());
        throw new IllegalArgumentException("Expected integer, got " + value);
    }
    private static BigDecimal exactDecimal(Object value) {
        if (value instanceof BigDecimal d) return d;
        if (value instanceof Double || value instanceof Float) return new BigDecimal(finite(((Number)value).doubleValue()));
        return new BigDecimal(whole(value));
    }
    public static double finite(double value) {
        if (!Double.isFinite(value)) throw new IllegalArgumentException("Floating point overflow");
        return value;
    }
    private static float finite(float value) {
        if (!Float.isFinite(value)) throw new IllegalArgumentException("Floating point overflow");
        return value;
    }
    public static BigInteger mask(int width) { return ONE.shiftLeft(width).subtract(ONE); }
    private static Number represented(BigInteger value, String type) {
        return switch (type) {
            case "IntLiteral" -> new IntLiteral(value);
            case "BigInt" -> value;
            case "Int" -> {
                if (value.bitLength() >= 64) throw new IllegalArgumentException("Int overflow: " + value);
                yield value.longValue();
            }
            default -> new Fixed(value,width(type),!type.startsWith("U"));
        };
    }
    private static Number asFloat(Object value, boolean single) {
        if (!(value instanceof Number n)) throw invalid("float",value);
        if (value instanceof BigDecimal d) {
            if (single) return finite(d.floatValue());
            return finite(d.doubleValue());
        }
        double out = single ? finite(n.floatValue()) : finite(n.doubleValue());
        if (new BigDecimal(out).compareTo(exactDecimal(value)) != 0) throw invalid("lossy float conversion",value);
        if (single) return (float)out;
        return out;
    }
    private static BigInteger asInteger(Object value, boolean explicit) {
        if (explicit && value instanceof Bits b) return b.value;
        if (explicit && value instanceof CharValue c) return BigInteger.valueOf(c.codePoint);
        if (value instanceof Float || value instanceof Double || value instanceof BigDecimal) {
            if (!explicit) throw invalid("implicit float to integer",value);
            try { return exactDecimal(value).toBigIntegerExact(); }
            catch (ArithmeticException e) { throw invalid("specify a rounding policy",value); }
        }
        return whole(value);
    }

    public static Object cast(Object value, String type) { return convert(value,type,true); }
    public static Object check(Object value, String type) { return convert(value,type,false); }

    private static Object convert(Object value, String type, boolean explicit) {
        if (type.equals("Power")) type = "Int[0..=15]";
        if (type.equals("PositiveInt")) type = "Int[1..]";
        int range = type.indexOf('[');
        if (range >= 0 && type.endsWith("]")) {
            Object result = convert(value,type.substring(0,range),explicit);
            String bounds = type.substring(range+1,type.length()-1);
            return checkedRange(result,bounds,Numbers::bound);
        }
        type = base(type);
        if (type.equals("Bool")) {
            if (explicit && value instanceof Bits b && b.width == 1) return b.value.signum() != 0;
            return bool(value);
        }
        if (type.equals("String")) {
            if (explicit && value instanceof CharValue c) return c.toString();
            if (value instanceof String) return value;
            throw invalid(type,value);
        }
        if (type.equals("Char")) {
            if (explicit && value instanceof Number) return new CharValue(integer(value));
            if (value instanceof CharValue) return value;
            throw invalid(type,value);
        }
        if (integral(type)) return represented(asInteger(value,explicit),type);
        if (floating(type)) return asFloat(value,type.equals("Float32"));
        int width = bitWidth(type);
        if (width > 0) {
            if (value instanceof Bits b) {
                if (b.width == width) return b;
                if (b.width > width) throw invalid("narrowing requires a slice",value,width);
                if (explicit) return new Bits(width,b.value);
            } else if (explicit && width == 1 && value instanceof Boolean b) {
                return new Bits(1,b ? ONE : ZERO);
            } else if (explicit || value instanceof IntLiteral) {
                return new Bits(width,whole(value));
            }
            throw invalid("explicit bit conversion required",value,type);
        }
        Dimension dimension = dimension(type);
        if (dimension != null) {
            if (value instanceof Quantity q && q.dimension.equals(dimension)) return q;
            throw invalid("expected " + type,value);
        }
        throw new UnsupportedOperationException(type);
    }

    /** Resolved range bounds are literals or the compiler's exact quantity spelling. */
    private static Object bound(String text) {
        if (text.startsWith("(") && text.endsWith(")")) {
            String value = text.substring(1,text.length()-1);
            int slash = value.lastIndexOf('/');
            return slash < 0 ? bound(value) : binary("/",bound(value.substring(0,slash)),bound(value.substring(slash+1)));
        }
        int star = text.indexOf('*');
        if (star > 0) return binary("*",bound(text.substring(0,star)),unit(text.substring(star+1)));
        for (String unit : List.of("gt","rt","min","s","h")) {
            if (text.endsWith(unit)) return duration(text.substring(0,text.length()-unit.length()),unit);
        }
        if (text.contains(".") || text.contains("e") || text.contains("E")) return new BigDecimal(text);
        return new IntLiteral(new BigInteger(text));
    }
    public static Object checkedRange(Object value, String range, java.util.function.Function<String,Object> parse) {
        int split = range.indexOf("..");
        if (split < 0) throw invalid("expected range",range);
        String lo = range.substring(0,split), tail = range.substring(split+2);
        if (!lo.isEmpty() && !inRange(">=",value,parse.apply(lo))) throw invalid("outside " + range,value);
        if (tail.isEmpty()) return value;
        String op = switch (tail.charAt(0)) {
            case '=' -> "<=";
            case '<' -> "<";
            default -> throw invalid("expected ..= or ..<",range);
        };
        if (!inRange(op,value,parse.apply(tail.substring(1)))) throw invalid("outside " + range,value);
        return value;
    }
    private static boolean inRange(String op, Object value, Object endpoint) {
        // The value has already been checked against its base type. A bound such as the
        // exclusive 256 in UInt8[0..<256] is not itself stored in a UInt8 slot.
        if (value instanceof Number && endpoint instanceof Number &&
                integral(typeOf(value)) && integral(typeOf(endpoint)))
            return compare(op,whole(value).compareTo(whole(endpoint)));
        return bool(binary(op,value,endpoint));
    }

    public static IllegalArgumentException invalid(String op, Object... args) {
        return new IllegalArgumentException("Invalid operands for " + op + ": " + java.util.Arrays.toString(args));
    }
    public static boolean compare(String op, int sign) {
        return switch (op) {
            case "==" -> sign == 0;
            case "!=" -> sign != 0;
            case "<" -> sign < 0;
            case ">" -> sign > 0;
            case "<=" -> sign <= 0;
            case ">=" -> sign >= 0;
            default -> throw invalid(op,"comparison");
        };
    }

    public static Object unary(String op, Object x) {
        if (op.equals("!")) return !bool(x);
        if (op.equals("~")) {
            if (x instanceof Bits b) return new Bits(b.width,b.value.xor(mask(b.width)));
            if (x instanceof Fixed f && !f.signed) return represented(f.value.xor(mask(f.width)),f.type());
            return represented(whole(x).not(),typeOf(x));
        }
        if (op.equals("+") && (x instanceof Number || x instanceof Quantity)) return x;
        if (op.equals("-")) {
            if (x instanceof Quantity q) return new Quantity(q.numerator.negate(),q.denominator,q.dimension);
            if (x instanceof BigDecimal n) return n.negate();
            if (x instanceof Double n) return -n;
            if (x instanceof Float n) return -n;
            return represented(whole(x).negate(),typeOf(x));
        }
        throw invalid(op,x);
    }

    public static Object binary(String op, Object a, Object b) {
        if (a instanceof Quantity || b instanceof Quantity) return quantities(op,a,b);
        if (a instanceof Bits || b instanceof Bits) return bitOperation(op,a,b);
        if (a instanceof Number x && b instanceof Number y) return numbers(op,x,y);
        if (a instanceof Boolean x && b instanceof Boolean y) {
            return switch (op) {
                case "&", "&&" -> x && y;
                case "|", "||" -> x || y;
                case "^", "!=" -> !x.equals(y);
                case "==" -> x.equals(y);
                default -> throw invalid(op,a,b);
            };
        }
        if (a instanceof String x && b instanceof String y) {
            if (op.equals("+")) return x+y;
            if (comparison(op)) return compare(op,x.compareTo(y));
        }
        if (a instanceof CharValue x && b instanceof CharValue y && comparison(op))
            return compare(op,Integer.compare(x.codePoint,y.codePoint));
        if (a instanceof List<?> x && b instanceof List<?> y && (op.equals("==") || op.equals("!="))) {
            boolean same = x.size() == y.size();
            for (int i=0; same && i<x.size(); i++) same = bool(binary("==",x.get(i),y.get(i)));
            return same == op.equals("==");
        }
        throw invalid(op,a,b);
    }

    private static Object quantities(String op, Object a, Object b) {
        Quantity x = a instanceof Quantity q ? q : quantity(exactDecimal(a),SCALAR);
        Quantity y = b instanceof Quantity q ? q : quantity(exactDecimal(b),SCALAR);
        BigInteger left = x.numerator.multiply(y.denominator);
        BigInteger right = y.numerator.multiply(x.denominator);
        BigInteger base = x.denominator.multiply(y.denominator);
        if (op.equals("*") || op.equals("/")) {
            boolean mul = op.equals("*");
            Dimension d = x.dimension.combine(y.dimension,mul ? 1 : -1);
            Quantity result = mul ? new Quantity(x.numerator.multiply(y.numerator),base,d)
                    : new Quantity(left,right,d);
            if (d.equals(SCALAR)) return ratio(result.numerator,result.denominator);
            return result;
        }
        if (!x.dimension.equals(y.dimension))
            throw new IllegalArgumentException("Incompatible dimensions: " + x + " and " + y);
        if (comparison(op)) return compare(op,left.compareTo(right));
        return switch (op) {
            case "min" -> left.compareTo(right) <= 0 ? x : y;
            case "max" -> left.compareTo(right) >= 0 ? x : y;
            case "+" -> new Quantity(left.add(right),base,x.dimension);
            case "-" -> new Quantity(left.subtract(right),base,x.dimension);
            case "div", "%" -> {
                if (right.signum() == 0) throw new IllegalArgumentException(ZERO_DIVISOR);
                if (op.equals("div")) yield represented(left.divide(right),"Int");
                yield new Quantity(left.remainder(right),base,x.dimension);
            }
            default -> throw invalid(op,a,b);
        };
    }

    private static Object bitOperation(String op, Object a, Object b) {
        if (typeOf(a) == null || typeOf(b) == null) throw invalid(op,a,b);
        binaryType(op,typeOf(a),typeOf(b));
        int width = a instanceof Bits bits ? bits.width : ((Bits)b).width;
        Bits x = a instanceof Bits bits ? bits : new Bits(width,whole(a));
        if (op.equals("<<") || op.equals(">>")) {
            int shift = integer(b);
            if (shift < 0 || shift >= width) throw invalid("shift count must be in [0,"+width+")",b);
            return new Bits(width,op.equals("<<") ? x.value.shiftLeft(shift).and(mask(width)) : x.value.shiftRight(shift));
        }
        Bits y = b instanceof Bits bits ? bits : new Bits(width,whole(b));
        width = Math.max(x.width,y.width);
        if (comparison(op)) return compare(op,x.value.compareTo(y.value));
        return switch (op) {
            case "+","addWide" -> new Bits(width+1,x.value.add(y.value));
            case "addWrap" -> new Bits(width,x.value.add(y.value).and(mask(width)));
            case "addSaturate" -> new Bits(width,x.value.add(y.value).min(mask(width)));
            case "addCarry" -> {
                BigInteger sum = x.value.add(y.value);
                yield List.of(new Bits(width,sum.and(mask(width))),new Bits(1,sum.shiftRight(width)));
            }
            case "*" -> new Bits(x.width+y.width,x.value.multiply(y.value));
            case "&" -> new Bits(width,x.value.and(y.value));
            case "|" -> new Bits(width,x.value.or(y.value));
            case "^" -> new Bits(width,x.value.xor(y.value));
            default -> throw invalid(op,a,b);
        };
    }

    /** Scale the exact fraction into significand units, then decide the last bit once.
     *  Subnormals all have the same unit, 2^-1074. */
    private static double ratio(BigInteger x, BigInteger y) {
        if (y.signum() == 0) throw new IllegalArgumentException(ZERO_DIVISOR);
        boolean negative = x.signum() * y.signum() < 0;
        x = x.abs();
        y = y.abs();
        if (x.signum() == 0) return 0.0;
        int exponent = x.bitLength() - y.bitLength();
        if (exponent > 1024) throw new IllegalArgumentException("Floating point overflow");
        if (exponent < -1075) return negative ? -0.0 : 0.0;
        if ((exponent < 0 ? x.shiftLeft(-exponent).compareTo(y) : x.compareTo(y.shiftLeft(exponent))) < 0)
            exponent--;
        int unit = Math.max(-1022,exponent) - 52;
        if (unit < 0) x = x.shiftLeft(-unit);
        else y = y.shiftLeft(unit);
        BigInteger[] parts = x.divideAndRemainder(y);
        int half = parts[1].shiftLeft(1).compareTo(y);
        BigInteger significand = parts[0];
        if (half > 0 || half == 0 && significand.testBit(0)) significand = significand.add(ONE);
        double out = finite(Math.scalb(significand.doubleValue(),unit));
        return negative ? -out : out;
    }

    private static Object numbers(String op, Number a, Number b) {
        String left = typeOf(a), right = typeOf(b);
        String result = binaryType(op,left,right);
        if (floating(left) || floating(right)) {
            boolean single = commonType(left,right).equals("Float32");
            Number x = asFloat(a,single), y = asFloat(b,single);
            if (comparison(op)) return compare(op,exactDecimal(x).compareTo(exactDecimal(y)));
            if (op.equals("/") && y.doubleValue() == 0.0) throw new IllegalArgumentException(ZERO_DIVISOR);
            if (single) return float32(op,x.floatValue(),y.floatValue());
            return float64(op,x.doubleValue(),y.doubleValue());
        }
        BigInteger x = whole(a), y = whole(b);
        boolean shift = op.equals("<<") || op.equals(">>");
        if (shift || op.equals("**")) {
            if (y.signum() < 0) throw invalid("nonnegative exponent or shift count",b);
            int width = width(left);
            if (shift && width > 0 && y.compareTo(BigInteger.valueOf(width)) >= 0)
                throw invalid("shift count must be in [0,"+width+")",b);
            if (!shift && width > 0 && x.abs().compareTo(ONE) > 0 && y.compareTo(BigInteger.valueOf(width)) >= 0)
                throw new IllegalArgumentException("Integer overflow in ** for " + left);
        } else {
            if (a instanceof IntLiteral) represented(x,right);
            if (b instanceof IntLiteral) represented(y,left);
        }
        if (comparison(op)) return compare(op,x.compareTo(y));
        if (op.equals("/")) return ratio(x,y);
        if ((op.equals("div") || op.equals("%") || op.endsWith("Div") || op.equals("floorMod")) && y.signum() == 0)
            throw new IllegalArgumentException(ZERO_DIVISOR);
        try {
            BigInteger value = switch (op) {
                case "+" -> x.add(y);
                case "-" -> x.subtract(y);
                case "*" -> x.multiply(y);
                case "min" -> x.min(y);
                case "max" -> x.max(y);
                case "div" -> x.divide(y);
                case "%" -> x.remainder(y);
                case "floorDiv", "ceilDiv", "floorMod" -> divide(op,x,y);
                case "**" -> {
                    if (y.signum() == 0 || x.equals(ONE)) yield ONE;
                    if (x.equals(ZERO)) yield ZERO;
                    if (x.equals(ONE.negate())) yield y.testBit(0) ? x : ONE;
                    yield x.pow(integer(y));
                }
                case "<<" -> x.signum() == 0 ? ZERO : x.shiftLeft(integer(y));
                case ">>" -> y.bitLength() > 31 ? (x.signum() < 0 ? ONE.negate() : ZERO) : x.shiftRight(integer(y));
                case "&" -> x.and(y);
                case "|" -> x.or(y);
                case "^" -> x.xor(y);
                default -> throw invalid(op,a,b);
            };
            return represented(value,result);
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Integer overflow in " + op,e);
        }
    }

    private static BigInteger divide(String name, BigInteger x, BigInteger y) {
        BigInteger[] result = x.divideAndRemainder(y);
        BigInteger q = result[0];
        if (result[1].signum() != 0) {
            if (name.equals("ceilDiv") && x.signum() == y.signum()) q = q.add(ONE);
            if (!name.equals("ceilDiv") && x.signum() != y.signum()) q = q.subtract(ONE);
        }
        return name.equals("floorMod") ? x.subtract(q.multiply(y)) : q;
    }
    private static float float32(String op, float x, float y) {
        return finite(switch (op) {
            case "+" -> x+y;
            case "-" -> x-y;
            case "*" -> x*y;
            case "/" -> x/y;
            case "min" -> Math.min(x,y);
            case "max" -> Math.max(x,y);
            case "**" -> (float)Math.pow(x,y);
            default -> throw invalid(op,x,y);
        });
    }
    private static double float64(String op, double x, double y) {
        return finite(switch (op) {
            case "+" -> x+y;
            case "-" -> x-y;
            case "*" -> x*y;
            case "/" -> x/y;
            case "min" -> Math.min(x,y);
            case "max" -> Math.max(x,y);
            case "**" -> Math.pow(x,y);
            default -> throw invalid(op,x,y);
        });
    }

    public static Object builtin(String name, List<Object> args) {
        if (name.startsWith("std.math.")) name = name.substring(9);
        if (name.startsWith("math.")) name = name.substring(5);
        int count = switch (name) {
            case "abs", "floor", "ceil", "trunc", "round", "Bit", "Bool", "len", "size", "count" -> 1;
            case "floorDiv", "ceilDiv", "floorMod", "min", "max", "addWide", "addCarry", "addWrap", "addSaturate" -> 2;
            case "slice" -> 3;
            default -> throw new UnsupportedOperationException(name);
        };
        if (args.size() != count) throw invalid(name + " expects " + count + " arguments",args);
        Object a = args.getFirst();
        return switch (name) {
            case "Bit", "Bool" -> cast(a,name);
            case "abs" -> {
                if (a instanceof Quantity q) yield new Quantity(q.numerator.abs(),q.denominator,q.dimension);
                if (a instanceof Float n) yield Math.abs(n);
                if (a instanceof Double n) yield Math.abs(n);
                if (a instanceof BigDecimal n) yield finite(n.abs().doubleValue());
                yield represented(whole(a).abs(),typeOf(a));
            }
            case "floor", "ceil", "trunc", "round" -> {
                RoundingMode mode = switch (name) {
                    case "floor" -> RoundingMode.FLOOR;
                    case "ceil" -> RoundingMode.CEILING;
                    case "trunc" -> RoundingMode.DOWN;
                    default -> RoundingMode.HALF_EVEN;
                };
                if (a instanceof Quantity q)
                    yield new Quantity(new BigDecimal(q.numerator).divide(new BigDecimal(q.denominator),0,mode)
                            .toBigIntegerExact(),ONE,q.dimension);
                if (!(a instanceof Number)) throw invalid(name,a);
                if (integral(typeOf(a))) yield a;
                yield represented(exactDecimal(bind(a)).setScale(0,mode).toBigIntegerExact(),"Int");
            }
            case "len", "size", "count" -> {
                if (a instanceof Bits bits) yield (long)bits.width;
                if (a instanceof List<?> list) yield (long)list.size();
                if (a instanceof String s) yield (long)s.codePointCount(0,s.length());
                throw invalid(name,a);
            }
            case "slice" -> {
                int start = integer(args.get(1)), end = integer(args.getLast());
                if (a instanceof Bits bits) yield bits.slice(start,end);
                if (a instanceof List<?> list && start >= 0 && end >= start && end <= list.size())
                    yield List.copyOf(list.subList(start,end));
                throw invalid(name,a,start,end);
            }
            default -> binary(name,a,args.getLast());
        };
    }

    /** Preserve exact literals, widths, and units in assertions across JSON round trips. */
    public static JsonElement encode(Object value) {
        if (value instanceof String s) return new JsonPrimitive(s);
        if (value instanceof Boolean b) return new JsonPrimitive(b);
        if (value instanceof CharValue c) return Json.obj("type","Char","value",c.codePoint);
        if (value instanceof List<?> list) {
            var out = new JsonArray();
            for (Object entry : list) out.add(encode(entry));
            return out;
        }
        String type = typeOf(value);
        if (type == null) throw invalid("scalar",value);
        if (value instanceof Quantity q)
            return Json.obj("type",type,"value",q.numerator.toString(),"denominator",q.denominator.toString());
        return Json.obj("type",type,"value",value instanceof Bits b ? b.value.toString() : value.toString());
    }
    public static Object decode(JsonElement element) {
        if (element.isJsonPrimitive()) {
            var p = element.getAsJsonPrimitive();
            if (p.isBoolean()) return p.getAsBoolean();
            if (p.isString()) return p.getAsString();
            return bind(bound(p.getAsString()));
        }
        if (element.isJsonArray()) {
            var out = new ArrayList<>();
            for (JsonElement entry : element.getAsJsonArray()) out.add(decode(entry));
            return List.copyOf(out);
        }
        var json = element.getAsJsonObject();
        String type = json.get("type").getAsString(), value = json.get("value").getAsString();
        Dimension dimension = dimension(type);
        if (dimension != null)
            return new Quantity(new BigInteger(value),json.get("denominator").getAsBigInteger(),dimension);
        return switch (type) {
            case "FloatLiteral" -> new BigDecimal(value);
            case "Float32" -> finite(Float.parseFloat(value));
            case "Float", "Float64" -> finite(Double.parseDouble(value));
            default -> cast(new IntLiteral(new BigInteger(value)),type);
        };
    }
}
