package dev.rsl.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Set;

import static dev.rsl.core.Numbers.*;
import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;

/** Type selection does not inspect a variable's current value. */
final class NumericTypes {
    private NumericTypes() {}

    private static final Set<String> INTEGERS = Set.of("IntLiteral","Int8","Int16","Int32","Int",
            "UInt8","UInt16","UInt32","UInt64","BigInt");
    private static final Set<String> DECIMALS = Set.of("FloatLiteral","Float32","Float");

    static String base(String type) {
        int range = type.indexOf('[');
        if (range >= 0) type = type.substring(0,range);
        return switch (type) {
            case "Int64", "Power", "PositiveInt" -> "Int";
            case "Float64" -> "Float";
            case "Bits<1>" -> "Bit";
            default -> type;
        };
    }

    static boolean integral(String type) { return INTEGERS.contains(type); }
    static boolean floating(String type) { return DECIMALS.contains(type); }
    static boolean numeric(String type) { return integral(type) || floating(type); }
    static boolean comparison(String op) {
        return switch (op) {
            case "==", "!=", "<", ">", "<=", ">=" -> true;
            default -> false;
        };
    }
    static int width(String type) {
        return switch (type) {
            case "IntLiteral", "BigInt" -> 0;
            case "Int" -> 64;
            default -> Integer.parseInt(type.substring(type.startsWith("U") ? 4 : 3));
        };
    }
    static int bitWidth(String type) {
        if (type.equals("Bit")) return 1;
        if (!type.startsWith("Bits<") || !type.endsWith(">")) return 0;
        int width = Integer.parseInt(type.substring(5,type.length()-1));
        if (width <= 0) throw invalid("positive bit width",type);
        return width;
    }
    static String bits(int width) { return width == 1 ? "Bit" : "Bits<" + width + ">"; }

    static Dimension dimension(String type) {
        return switch (type) {
            case "Duration" -> GAME;
            case "WallDuration" -> WALL;
            case "Length" -> LENGTH;
            case "Angle" -> ANGLE;
            case "Frequency" -> FREQUENCY;
            case "ItemCount" -> COUNT;
            default -> {
                if (!type.startsWith("Quantity<") || !type.endsWith(">")) yield null;
                String[] fields = type.substring(9,type.length()-1).split(",");
                if (fields.length != 5) throw invalid("quantity dimensions",type);
                yield new Dimension(Integer.parseInt(fields[0]),Integer.parseInt(fields[1]),
                        Integer.parseInt(fields[2]),Integer.parseInt(fields[3]),Integer.parseInt(fields[4]));
            }
        };
    }

    /** Collect concrete operands first. An all-literal group waits for its enclosing target. */
    static String common(List<String> types) {
        String concrete=null;
        boolean integerLiteral=false, decimalLiteral=false;
        for (String type:types) {
            String t=base(type);
            if (t.equals("IntLiteral")) integerLiteral=true;
            else if (t.equals("FloatLiteral")) decimalLiteral=true;
            else concrete=concrete==null ? t : common(concrete,t);
        }
        if (concrete==null) {
            if (decimalLiteral) return "FloatLiteral";
            if (integerLiteral) return "IntLiteral";
            throw invalid("common type",types);
        }
        if (integerLiteral) concrete=common(concrete,"IntLiteral");
        return decimalLiteral ? common(concrete,"FloatLiteral") : concrete;
    }

    static String common(String a, String b) {
        a = base(a);
        b = base(b);
        int left = bitWidth(a), right = bitWidth(b);
        if (a.equals(b)) return a;
        if (a.equals("IntLiteral") && (right > 0 || integral(b))) return b;
        if (b.equals("IntLiteral") && (left > 0 || integral(a))) return a;
        if (!numeric(a) || !numeric(b)) throw invalid("common type",a,b);
        if (floating(a) || floating(b)) {
            if (a.equals("Float") || b.equals("Float")) return "Float";
            if (a.equals("Float32") || b.equals("Float32")) return "Float32";
            return "Float";
        }
        if (a.equals("BigInt") || b.equals("BigInt")) return "BigInt";
        boolean unsignedA = a.startsWith("U"), unsignedB = b.startsWith("U");
        if (unsignedA == unsignedB) return width(a) >= width(b) ? a : b;
        int required = Math.max(width(a) + (unsignedA ? 1 : 0), width(b) + (unsignedB ? 1 : 0));
        if (required <= 16) return "Int16";
        if (required <= 32) return "Int32";
        if (required <= 64) return "Int";
        return "BigInt";
    }

    static String binary(String op, String a, String b) {
        a = base(a);
        b = base(b);
        boolean shift = op.equals("<<") || op.equals(">>");
        if (shift && (bitWidth(a) > 0 || integral(a)) && integral(b)) return a;
        if (a.equals("Bool") && b.equals("Bool")) {
            return switch (op) {
                case "&","|","^","&&","||","==","!=" -> "Bool";
                default -> throw invalid(op,a,b);
            };
        }
        int left = bitWidth(a), right = bitWidth(b);
        if (left > 0 || right > 0) {
            if (a.equals("IntLiteral")) left = right;
            if (b.equals("IntLiteral")) right = left;
            if (left == 0 || right == 0) throw invalid(op,a,b);
            int max = Math.max(left,right);
            if (left == right && comparison(op)) return "Bool";
            return switch (op) {
                case "+", "addWide" -> bits(Math.addExact(max,1));
                case "*" -> bits(Math.addExact(left,right));
                case "addWrap", "addSaturate" -> bits(max);
                case "addCarry" -> "(" + bits(max) + ",Bit)";
                case "&", "|", "^" -> {
                    if (left != right) throw invalid("same bit width required for " + op,a,b);
                    yield bits(left);
                }
                default -> throw invalid(op,a,b);
            };
        }
        Dimension x = dimension(a), y = dimension(b);
        if (x != null || y != null) {
            if (op.equals("*") || op.equals("/")) {
                if (x == null && numeric(a)) x = SCALAR;
                if (y == null && numeric(b)) y = SCALAR;
                if (x == null || y == null) throw invalid(op,a,b);
                return x.combine(y,op.equals("*") ? 1 : -1).type();
            }
            if (x == null || !x.equals(y)) throw invalid("Incompatible dimensions",a,b);
            if (comparison(op)) return "Bool";
            return switch (op) {
                case "+", "-", "%", "min", "max" -> a;
                case "div" -> "Int";
                default -> throw invalid(op,a,b);
            };
        }
        if (!numeric(a) || !numeric(b)) throw invalid(op,a,b);
        if (comparison(op)) return "Bool";
        if (op.equals("**") && integral(a)) {
            if (!integral(b)) throw invalid("integer exponent",b);
            return a;
        }
        String joined = common(a,b);
        if (joined.equals("FloatLiteral")) joined = "Float";
        return switch (op) {
            case "/", "**", "+", "-", "*", "min", "max" -> op.equals("/") && integral(joined) ? "Float" : joined;
            case "div", "%", "floorDiv", "ceilDiv", "floorMod", "&", "|", "^" -> {
                if (!integral(joined)) throw invalid(op,a,b);
                yield joined;
            }
            default -> throw invalid(op,a,b);
        };
    }

    /** Bounds describe the declared domain, never an inferred bound on an expression. */
    private record Bounds(BigInteger lo, BigInteger hi) {}

    private static Bounds bounds(String type) {
        if (type.equals("Power")) return new Bounds(ZERO,BigInteger.valueOf(15));
        if (type.equals("PositiveInt")) return new Bounds(ONE,BigInteger.valueOf(Long.MAX_VALUE));
        String base = base(type);
        int width = width(base);
        boolean unsigned = base.startsWith("U");
        BigInteger top = width == 0 ? null : ONE.shiftLeft(unsigned ? width : width-1);
        BigInteger lo = top == null ? null : unsigned ? ZERO : top.negate();
        BigInteger hi = top == null ? null : top.subtract(ONE);
        int start = type.indexOf('[');
        if (start >= 0 && type.endsWith("]")) {
            String range = type.substring(start+1,type.length()-1);
            int split = range.indexOf("..");
            if (split < 0) throw invalid("range",range);
            String low = range.substring(0,split), high = range.substring(split+2);
            if (!low.isEmpty()) {
                BigInteger bound = new BigInteger(low);
                lo = lo == null ? bound : lo.max(bound);
            }
            if (!high.isEmpty()) {
                if (!high.startsWith("=") && !high.startsWith("<")) throw invalid("range",range);
                BigInteger bound = new BigInteger(high.substring(1));
                if (high.startsWith("<")) bound = bound.subtract(ONE);
                hi = hi == null ? bound : hi.min(bound);
            }
        }
        return new Bounds(lo,hi);
    }

    static boolean lossless(String from, String to) {
        String a = base(from), b = base(to);
        if (a.equals(b)) return true;
        if (a.equals("IntLiteral")) return numeric(b) || bitWidth(b) > 0;
        if (a.equals("FloatLiteral")) return floating(b);
        if (floating(a)) return a.equals("Float32") && b.equals("Float");
        if (!integral(a) || !numeric(b)) return false;
        if (b.equals("BigInt")) return true;
        if (b.endsWith("Literal")) return false;
        Bounds source;
        try {
            source = bounds(from);
        } catch (NumberFormatException unresolved) {
            source = bounds(a);
        }
        if (source.lo == null || source.hi == null) return false;
        if (floating(b)) {
            BigInteger limit = ONE.shiftLeft(b.equals("Float32") ? 24 : 53);
            if (source.lo.abs().max(source.hi.abs()).compareTo(limit) <= 0) return true;
            if (!source.lo.equals(source.hi)) return false;
            double rounded = b.equals("Float32") ? source.lo.floatValue() : source.lo.doubleValue();
            return Double.isFinite(rounded) && new java.math.BigDecimal(rounded).toBigIntegerExact().equals(source.lo);
        }
        Bounds target = bounds(b);
        return target.lo.compareTo(source.lo) <= 0 && target.hi.compareTo(source.hi) >= 0;
    }
}
