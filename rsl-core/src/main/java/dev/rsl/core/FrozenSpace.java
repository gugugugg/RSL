package dev.rsl.core;

import dev.rsl.space.Region;
import java.util.List;
import static dev.rsl.core.Numbers.*;

/** Spatial values in a frozen pure expression use local coordinates and never access the world. */
final class FrozenSpace {
    private FrozenSpace() {}
    private record Vector(Pos offset) {}
    private record Point(double x,double y,double z) {}

    static boolean type(String name) {
        return switch (name) {
            case "Pos","Size","Point","Vec","Dir","Region","Cell" -> true;
            default -> false;
        };
    }
    static boolean coordinate(Object v) { return v instanceof Pos || v instanceof Vector || v instanceof Point; }

    private static Pos pos(Object value) {
        if (value instanceof Pos p) return p;
        if (value instanceof List<?> xyz && xyz.size()==3)
            return new Pos(integer(xyz.get(0)),integer(xyz.get(1)),integer(xyz.get(2)));
        throw invalid("expected Pos or (x,y,z)",value);
    }
    private static double number(Object value) {
        if (value instanceof Number n) return finite(n.doubleValue());
        throw invalid("expected number",value);
    }
    private static Region region(Object value) {
        if (value instanceof Region r) return r;
        throw invalid("expected Region",value);
    }
    static Object convert(Object value,String type) {
        return switch (type) {
            case "Pos" -> pos(value);
            case "Size" -> {
                Pos p=pos(value);
                if (p.x()<=0 || p.y()<=0 || p.z()<=0) throw invalid("Size must be positive",p);
                yield p;
            }
            case "Point" -> {
                if (value instanceof Point p) yield p;
                if (!(value instanceof List<?> xyz) || xyz.size()!=3) throw invalid("expected Point",value);
                yield new Point(number(xyz.get(0)),number(xyz.get(1)),number(xyz.get(2)));
            }
            case "Vec" -> {
                if (value instanceof Vector v) yield v;
                if (!(value instanceof List<?>)) throw invalid("expected Vec",value);
                yield new Vector(pos(value));
            }
            case "Dir" -> {
                if (!(value instanceof String s)) throw invalid(type,value);
                yield Pos.dir(s).axis();
            }
            case "Region" -> region(value);
            case "Cell" -> {
                if (!(value instanceof Region r) || r.size()!=1) throw invalid(type,value);
                yield r;
            }
            default -> throw invalid(type,value);
        };
    }
    static Object component(Object target,String name) {
        if (target instanceof Point p) return axis(name,p.x,p.y,p.z);
        Pos p=target instanceof Vector v?v.offset:pos(target);
        return axis(name,p.x(),p.y(),p.z());
    }
    private static Object axis(String key,Object x,Object y,Object z) {
        return switch(key) {
            case "x" -> x;
            case "y" -> y;
            case "z" -> z;
            default -> throw invalid("unknown coordinate",key);
        };
    }
    private static Pos scale(Pos v,int n) {
        return new Pos(Math.multiplyExact(v.x(),n),Math.multiplyExact(v.y(),n),Math.multiplyExact(v.z(),n));
    }
    static Object binary(String op,Object x,Object y) {
        if (x instanceof Region a && y instanceof Region b) return switch(op) {
            case "|","+" -> a.union(b);
            case "&" -> a.intersect(b);
            case "-" -> a.subtract(b);
            default -> throw invalid(op,x,y);
        };
        if (x instanceof Pos a && y instanceof Pos b && op.equals("-"))
            return new Vector(new Pos(Math.subtractExact(a.x(),b.x()),Math.subtractExact(a.y(),b.y()),
                    Math.subtractExact(a.z(),b.z())));
        if ((x instanceof Pos || x instanceof Vector) && y instanceof Vector b && (op.equals("+") || op.equals("-"))) {
            Pos a=x instanceof Vector v?v.offset:(Pos)x, delta=op.equals("+")?b.offset:scale(b.offset,-1);
            var result=new Pos(Math.addExact(a.x(),delta.x()),Math.addExact(a.y(),delta.y()),Math.addExact(a.z(),delta.z()));
            return x instanceof Vector ? new Vector(result) : result;
        }
        if (op.equals("*") && (x instanceof Vector || y instanceof Vector)) {
            Vector v=x instanceof Vector vector?vector:(Vector)y;
            return new Vector(scale(v.offset,integer(x instanceof Vector?y:x)));
        }
        return Aggregates.binary(op,x,y);
    }
    static Object builtin(String name,List<Object> args) {
        if (name.equals("Pos") || name.equals("Size") || name.equals("Vec") || name.equals("Point"))
            return convert(args,name);
        if (name.equals("box")) return Region.box(pos(args.getFirst()),pos(args.getLast()));
        if (!args.isEmpty() && args.getFirst() instanceof Region r) {
            Object other=args.getLast();
            return switch(name) {
                case "size","length","count","len" -> r.size();
                case "contains" -> r.contains(pos(other));
                case "union" -> r.union(region(other));
                case "intersect","intersection" -> r.intersect(region(other));
                case "subtract","difference" -> r.subtract(region(other));
                case "inflate" -> r.inflate(integer(other));
                case "translate" -> r.translate(other instanceof Vector v?v.offset:pos(other));
                default -> Aggregates.builtin(name,args);
            };
        }
        return Aggregates.builtin(name,args);
    }
}
