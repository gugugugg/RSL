package dev.rsl.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;

import java.math.BigInteger;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.Spliterator;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;

import static dev.rsl.core.Numbers.*;

/** Shared collection operations preserve first-insertion order independently of equality. */
public final class Aggregates {
    private Aggregates() {}

    public interface Typed { String type(); }

    /** A tuple is a single element or key. A range describes a sequence of indices. */
    public static final class Sequence extends AbstractList<Object> implements Typed {
        private final String type;
        private final List<?> items;
        public Sequence(String type,List<?> items) {
            this.type = type;
            this.items = List.copyOf(items);
        }
        @Override public String type() { return type; }
        @Override public Object get(int index) { return items.get(index); }
        @Override public int size() { return items.size(); }
    }
    private static boolean tupleValue(Object v) {
        return v instanceof Typed t && TypeText.base(t.type()).equals("Tuple");
    }
    public static List<Object> tuple(List<?> items) { return new Sequence("Tuple",items); }
    public interface RangeValue extends Iterable<Object>, Typed {
        Progression progression();
        @Override default String type() { return progression().type(); }
        @Override default Iterator<Object> iterator() { return progression().iterator(); }
    }

    /** An exact finite range. Integer grid coordinates and whole game ticks are checked by their consumers. */
    public static final class Progression extends AbstractList<Object> implements RangeValue {
        private final BigInteger first, last, stride, scale, length;
        private final boolean inclusive, time;

        private Progression(Object lo,Object hi,boolean inclusive,Object stepOrNull) {
            this.inclusive=inclusive;
            time=isTime(lo);
            if (time!=isTime(hi) || stepOrNull!=null && time!=isTime(stepOrNull))
                throw invalid("range units",lo,hi,stepOrNull);
            Object step=stepOrNull!=null ? stepOrNull : time ? duration(1) : 1L;
            if (time) {
                var a=(Quantity)lo;
                var b=(Quantity)hi;
                var s=(Quantity)step;
                scale=lcm(lcm(a.denominator(),b.denominator()),s.denominator());
                first=units(a);
                last=units(b);
                stride=units(s);
            } else {
                scale=BigInteger.ONE;
                first=whole(bind(lo));
                last=whole(bind(hi));
                stride=whole(bind(step));
            }
            int direction=last.compareTo(first);
            if (stride.signum()==0 || direction!=0 && stride.signum()!=direction)
                throw new IllegalArgumentException("Range step must be nonzero and point toward the end"+
                        (stride.signum()==0 ? "（步长不能为零）" : direction<0 ? "（降序范围需指定负步长）" : "（升序范围需指定正步长）"));
            BigInteger span=last.subtract(first).abs(), width=stride.abs();
            length=inclusive ? span.divide(width).add(BigInteger.ONE)
                    : span.add(width).subtract(BigInteger.ONE).divide(width);
        }
        private static BigInteger lcm(BigInteger a,BigInteger b) { return a.divide(a.gcd(b)).multiply(b); }
        private BigInteger units(Quantity t) { return t.numerator().multiply(scale.divide(t.denominator())); }
        private Object value(BigInteger n) {
            if (time) return new Quantity(n,scale,GAME);
            return n.bitLength()<=63 ? n.longValue() : n;
        }
        public Object start() { return value(first); }
        public Object end() { return value(last); }
        public Object step() { return value(stride); }
        public boolean inclusive() { return inclusive; }
        public boolean time() { return time; }
        public BigInteger length() { return length; }
        @Override public Progression progression() { return this; }
        @Override public String type() { return time ? "Range<Duration>" : "Range<Int>"; }
        @Override public int size() { return length.bitLength()>31 ? Integer.MAX_VALUE : length.intValue(); }
        @Override public Object get(int index) {
            Objects.checkIndex(index,size());
            return element(BigInteger.valueOf(index));
        }
        private Object element(BigInteger index) {
            if (index.signum()<0 || index.compareTo(length)>=0)
                throw new IndexOutOfBoundsException("范围下标 "+index+" 超出长度 "+length);
            return value(first.add(stride.multiply(index)));
        }
        @Override public Iterator<Object> iterator() {
            return new Iterator<>() {
                BigInteger current=first;
                @Override public boolean hasNext() {
                    int order=current.compareTo(last);
                    return order==0 ? inclusive : order!=stride.signum();
                }
                @Override public Object next() {
                    if (!hasNext()) throw new NoSuchElementException();
                    Object result=value(current);
                    current=current.add(stride);
                    return result;
                }
            };
        }
    }
    public static Progression range(Object lo,Object hi,boolean inclusive,Object stepOrNull) {
        return new Progression(lo,hi,inclusive,stepOrNull);
    }

    public interface Tagged {
        String tag();
        List<Object> items();
    }
    private record Variant(String tag, List<Object> items) implements Tagged {}

    @FunctionalInterface
    public interface Conversion {
        Object convert(Object value, String type, boolean explicit);
    }

    public static void requireOrdered(Object value) {
        if (value instanceof Map<?,?> m && m.size()>1 && !m.entrySet().spliterator().hasCharacteristics(Spliterator.ORDERED)
                || value instanceof Set<?> s && s.size()>1 && !s.spliterator().hasCharacteristics(Spliterator.ORDERED))
            throw new IllegalArgumentException("外部集合必须先按确定的键排序再传入");
    }

    /** Both callers resolve the length and provide their own conversion for nominal element types. */
    public static Object convert(Object value, String type, boolean explicit, Conversion nested) {
        String name = TypeText.base(type);
        List<String> types = TypeText.args(type);
        int arity = switch (name) {
            case "Array", "Map" -> 2;
            case "List", "Set" -> 1;
            case "Range" -> type.equals("Range") ? 0 : 1;
            case "Tuple" -> types.size();
            default -> throw new UnsupportedOperationException(type);
        };
        if (types.size() != arity) throw invalid("type argument count",type);
        requireOrdered(value);
        if (name.equals("Range")) {
            if (!(value instanceof Typed t) || !TypeText.base(t.type()).equals("Range")
                    || !types.isEmpty() && !TypeText.args(t.type()).equals(types))
                throw invalid(type,value);
            return value;
        }
        if (name.equals("Set")) {
            if (!(value instanceof Set<?> set)) throw invalid(type,value);
            var items = new LinkedHashSet<>();
            for (Object item : set) items.add(nested.convert(item,types.getFirst(),explicit));
            return Collections.unmodifiableSet(items);
        }
        if (name.equals("Map")) {
            if (!(value instanceof Map<?,?> map)) throw invalid(type,value);
            var items = new LinkedHashMap<>();
            for (var entry : map.entrySet()) {
                Object key = nested.convert(entry.getKey(),types.getFirst(),explicit);
                if (items.putIfAbsent(key,nested.convert(entry.getValue(),types.getLast(),explicit)) != null)
                    throw invalid("duplicate map key",key);
            }
            return Collections.unmodifiableMap(items);
        }
        if (!(value instanceof List<?> list)) throw invalid(type,value);
        int required = switch (name) {
            case "Array" -> Integer.parseInt(types.get(1));
            case "Tuple" -> types.size();
            default -> list.size();
        };
        if (list.size() != required) throw invalid(type + " length",list.size());
        var items = new ArrayList<>();
        for (int i=0; i<list.size(); i++)
            items.add(nested.convert(list.get(i),types.get(name.equals("Tuple") ? i : 0),explicit));
        return new Sequence(type,items);
    }

    /** Integer host representations can differ between a range, a literal, and a bound key. */
    public static Object mapKey(Map<?,?> map, Object key) {
        if (map.containsKey(key)) return key;
        for (Object candidate : map.keySet()) if (equal(candidate,key)) return candidate;
        return key;
    }
    public static boolean equal(Object a, Object b) {
        if (Objects.equals(a,b)) return true;
        if (a instanceof Number && b instanceof Number || a instanceof Bits || b instanceof Bits ||
                a instanceof Quantity || b instanceof Quantity)
            return bool(Numbers.binary("==",a,b));
        if (a instanceof List<?> x && b instanceof List<?> y) {
            if (x.size() != y.size()) return false;
            for (int i=0; i<x.size(); i++) if (!equal(x.get(i),y.get(i))) return false;
            return true;
        }
        if (a instanceof Tagged x && b instanceof Tagged y)
            return x.tag().equals(y.tag()) && equal(x.items(),y.items());
        if (a instanceof Set<?> x && b instanceof Set<?> y) {
            if (x.size() != y.size()) return false;
            for (Object item : x) if (!contains(y,item)) return false;
            return true;
        }
        if (a instanceof Map<?,?> x && b instanceof Map<?,?> y) {
            if (x.size() != y.size()) return false;
            for (var entry : x.entrySet()) {
                Object key = mapKey(y,entry.getKey());
                if (!y.containsKey(key) || !equal(entry.getValue(),y.get(key))) return false;
            }
            return true;
        }
        return false;
    }
    static boolean contains(Iterable<?> items, Object key) {
        if (items instanceof Set<?> set && set.contains(key)) return true;
        for (Object value : items) if (equal(value,key)) return true;
        return false;
    }

    public static Object binary(String op, Object a, Object b) {
        if (op.equals("+") && a instanceof List<?> x && b instanceof List<?> y) {
            List<Object> items = new ArrayList<>(x);
            items.addAll(y);
            return List.copyOf(items);
        }
        if ((op.equals("==") || op.equals("!=")) &&
                (a instanceof List<?> && b instanceof List<?> || a instanceof Set<?> && b instanceof Set<?> ||
                 a instanceof Map<?,?> && b instanceof Map<?,?> || a instanceof Tagged && b instanceof Tagged ||
                 a.getClass() == b.getClass() &&
                 !(a instanceof Number || a instanceof Bits || a instanceof Quantity)))
            return op.equals("==") == equal(a,b);
        if (a instanceof Set<?> x && b instanceof Set<?> y) {
            requireOrdered(x);
            requireOrdered(y);
            var result = new LinkedHashSet<Object>();
            switch (op) {
                case "|", "+" -> {
                    result.addAll(x);
                    for (Object item : y) if (!contains(x,item)) result.add(item);
                }
                case "&" -> { for (Object item : x) if (contains(y,item)) result.add(item); }
                case "-" -> { for (Object item : x) if (!contains(y,item)) result.add(item); }
                case "^" -> {
                    for (Object item : x) if (!contains(y,item)) result.add(item);
                    for (Object item : y) if (!contains(x,item)) result.add(item);
                }
                default -> throw invalid(op,a,b);
            }
            return Collections.unmodifiableSet(result);
        }
        if (a instanceof Map<?,?> x && b instanceof Map<?,?> y) {
            requireOrdered(x);
            requireOrdered(y);
            var result = new LinkedHashMap<Object,Object>();
            switch (op) {
                case "|" -> {
                    result.putAll(x);
                    for (var entry : y.entrySet())
                        result.put(mapKey(result,entry.getKey()),entry.getValue());
                }
                case "&", "-" -> {
                    for (var entry : x.entrySet())
                        if (y.containsKey(mapKey(y,entry.getKey())) == op.equals("&"))
                            result.put(entry.getKey(),entry.getValue());
                }
                default -> throw invalid(op,a,b);
            }
            return Collections.unmodifiableMap(result);
        }
        return Numbers.binary(op,a,b);
    }

    /** Each index in the path addresses the preceding result. Untyped list indices denote explicit slices. */
    public static Object index(Object target, List<?> indices) {
        for (Object key : indices) {
            boolean slice = key instanceof Typed t ? TypeText.base(t.type()).equals("Range") : key instanceof List<?>;
            target = at(target,key,slice);
        }
        return target;
    }

    public static Object at(Object target, Object key, boolean slice) {
        if (slice && key instanceof Typed t && t.type().equals("Range<Duration>"))
            throw invalid("切片必须使用整数范围",key);
        if (target instanceof RangeValue range) {
            Progression p=range.progression();
            if (!slice) return p.element(whole(key));
            if (!(key instanceof Iterable<?> indices)) throw invalid("expected integer range",key);
            var result=new ArrayList<>();
            for (Object index:indices) result.add(p.element(whole(index)));
            return List.copyOf(result);
        }
        if (!slice && target instanceof Map<?,?> map) {
            Object actual = mapKey(map,key);
            if (!map.containsKey(actual)) throw new IllegalArgumentException("Missing key " + key);
            return map.get(actual);
        }
        if (target instanceof Bits bits) {
            if (slice) {
                if (!(key instanceof Iterable<?> indices)) throw invalid("expected integer range",key);
                return bits.slice(indices);
            }
            int i = integer(key);
            return bits.slice(i,Math.addExact(i,1));
        }
        if (target instanceof String text) {
            int[] points = text.codePoints().toArray();
            if (!slice) return new CharValue(points[integer(key)]);
            if (!(key instanceof Iterable<?> indices)) throw invalid("expected integer range",key);
            var result = new StringBuilder();
            for (Object index : indices) result.appendCodePoint(points[integer(index)]);
            return result.toString();
        }
        List<?> list = target instanceof List<?> items ? items : snapshot(target);
        if (!slice) return list.get(integer(key));
        if (!(key instanceof Iterable<?> indices)) throw invalid("expected integer range",key);
        var result = new ArrayList<>();
        for (Object index : indices) result.add(list.get(integer(index)));
        return List.copyOf(result);
    }

    public static Set<?> orderedSet(Iterable<?> items) {
        requireOrdered(items);
        var set = new LinkedHashSet<>();
        if (!(items instanceof java.util.Collection<?>)) items.forEach(set::add);
        else for (Object item : items) if (!contains(set,item)) set.add(item);
        return Collections.unmodifiableSet(set);
    }

    public static Object builtin(String name, List<Object> args) {
        int count = switch (name) {
            case "len", "keys", "values", "size", "count" -> 1;
            case "array", "union", "difference", "intersection", "contains", "map", "filter",
                 "append", "remove" -> 2;
            case "insert" -> !args.isEmpty() && args.getFirst() instanceof Set<?> ? 2 : 3;
            case "slice", "fold", "put" -> 3;
            case "list", "List", "set", "Set", "Map" -> args.size();
            default -> -1;
        };
        if (count < 0) {
            Object result = Numbers.builtin(name,args);
            return name.equals("addCarry") ? tuple((List<?>)result) : result;
        }
        require(name,args,count);
        switch (name) {
            case "list", "List" -> { return List.copyOf(args); }
            case "set", "Set" -> {
                return orderedSet(args.size() == 1 && args.getFirst() instanceof Iterable<?> items &&
                        !tupleValue(items) ? items : args);
            }
            case "Map" -> {
                var map = new LinkedHashMap<>();
                for (Object arg : args) {
                    if (!(arg instanceof List<?> pair) || pair.size() != 2) throw invalid("expected key,value pair",arg);
                    Object key = mapKey(map,pair.getFirst());
                    if (map.putIfAbsent(key,pair.getLast()) != null) throw invalid("duplicate map key",key);
                }
                return Collections.unmodifiableMap(map);
            }
        }
        Object a = args.getFirst();
        switch (name) {
            case "len", "size", "count" -> {
                if (a instanceof RangeValue r) return r.progression().length().longValueExact();
                if (a instanceof Map<?,?> map) return (long)map.size();
                if (a instanceof Set<?> set) return (long)set.size();
                if (a instanceof Iterable<?> && !(a instanceof List<?>)) return (long)snapshot(a).size();
                return Numbers.builtin(name,args);
            }
            case "keys", "values" -> {
                if (!(a instanceof Map<?,?> map)) throw invalid(name,a);
                requireOrdered(map);
                return name.equals("keys") ? List.copyOf(map.keySet()) : List.copyOf(map.values());
            }
        }
        Object b = args.get(1);
        return switch (name) {
            case "array" -> {
                int n = integer(a);
                if (n < 0) throw invalid("array size",n);
                yield List.copyOf(Collections.nCopies(n,b));
            }
            case "union" -> binary("|",a,b);
            case "difference" -> binary("-",a,b);
            case "intersection" -> binary("&",a,b);
            case "contains" -> {
                if (a instanceof Map<?,?> map) yield map.containsKey(mapKey(map,b));
                if (a instanceof Iterable<?> items) yield contains(items,b);
                throw invalid(name,a);
            }
            case "slice" -> {
                if (a instanceof RangeValue r) {
                    BigInteger lo=whole(b), hi=whole(args.getLast());
                    if (lo.signum()<0 || hi.compareTo(lo)<0 || hi.compareTo(r.progression().length())>0)
                        throw invalid("slice",lo,hi);
                    yield at(r,range(lo,hi,false,null),true);
                }
                if (a instanceof Bits || a instanceof List<?>) yield Numbers.builtin(name,args);
                yield Numbers.builtin(name,List.of(snapshot(a),b,args.getLast()));
            }
            case "map", "filter", "fold" -> transform(name,args);
            case "append", "insert", "remove", "put" -> change(name,args);
            default -> throw new UnsupportedOperationException(name);
        };
    }

    private static void require(String name, List<Object> args, int count) {
        if (count != args.size()) throw invalid(name + " expects " + count + " arguments",args);
    }

    private static Object change(String name, List<Object> args) {
        Object original = args.getFirst(), key = args.get(1);
        requireOrdered(original);
        if (original instanceof Map<?,?> map) {
            var copy = new LinkedHashMap<Object,Object>(map);
            Object actual = mapKey(map,key);
            if (name.equals("put")) copy.put(actual,args.getLast());
            else if (name.equals("remove")) copy.remove(actual);
            else throw invalid(name,original);
            return Collections.unmodifiableMap(copy);
        }
        if (original instanceof Set<?> set) {
            var copy = new LinkedHashSet<Object>(set);
            if (name.equals("insert")) {
                if (!contains(set,key)) copy.add(key);
            } else if (name.equals("remove")) copy.removeIf(item -> equal(item,key));
            else throw invalid(name,original);
            return Collections.unmodifiableSet(copy);
        }
        if (original instanceof List<?> list) {
            var copy = new ArrayList<Object>(list);
            switch (name) {
                case "append" -> copy.add(key);
                case "insert" -> copy.add(integer(key),args.getLast());
                case "remove" -> copy.remove(integer(key));
                default -> throw invalid(name,original);
            }
            return List.copyOf(copy);
        }
        throw invalid(name,original);
    }

    private static List<?> snapshot(Object value) {
        requireOrdered(value);
        if (value instanceof RangeValue r) return r.progression();
        if (value instanceof Map<?,?> map) return List.copyOf(map.keySet());
        if (value instanceof List<?> list) return List.copyOf(list);
        if (value instanceof Set<?> set) return List.copyOf(set);
        if (value instanceof Iterable<?> range) {
            var items = new ArrayList<>();
            range.forEach(items::add);
            return items;
        }
        throw invalid("expected ordered collection",value);
    }

    @SuppressWarnings("unchecked")
    private static Object transform(String name, List<Object> args) {
        var items = snapshot(args.getFirst());
        Object fn = args.getLast();
        if (name.equals("fold") && fn instanceof BiFunction<?,?,?> f) {
            Object result = bind(args.get(1));
            String type = typeOf(result);
            for (Object item : items) {
                Object next = ((BiFunction<Object,Object,Object>)f).apply(result,bind(item));
                result = type == null ? next : check(next,type);
            }
            return result;
        }
        List<Object> result = new ArrayList<>();
        if (name.equals("map") && fn instanceof Function<?,?> f) {
            for (Object item : items) result.add(((Function<Object,Object>)f).apply(bind(item)));
        } else if (name.equals("filter") && fn instanceof Predicate<?> p) {
            for (Object item : items) {
                Object value = bind(item);
                if (((Predicate<Object>)p).test(value)) result.add(value);
            }
        } else throw invalid(name + " callback",fn);
        return List.copyOf(result);
    }

    /** Entries are pairs so non-string keys and insertion order survive the JSON round trip. */
    public static JsonElement encode(Object value) {
        requireOrdered(value);
        if (value instanceof RangeValue r) {
            var bounds=r.progression();
            return Json.obj("type","Range","rangeType",r.type(),"start",encode(bounds.start()),
                    "end",encode(bounds.end()),"inclusive",bounds.inclusive(),"step",encode(bounds.step()));
        }
        if (value instanceof Tagged variant)
            return Json.obj("type","Variant","tag",variant.tag(),"items",encode(variant.items()));
        if (value instanceof Map<?,?> map) {
            var entries = new JsonArray();
            for (var entry : map.entrySet()) entries.add(encode(List.of(entry.getKey(),entry.getValue())));
            return Json.obj("type","Map","entries",entries);
        }
        if (value instanceof Iterable<?> items) {
            var contents = new JsonArray();
            for (Object item : items) contents.add(encode(item));
            if (value instanceof Set<?>) return Json.obj("type","Set","items",contents);
            if (tupleValue(value)) return Json.obj("type","Tuple","items",contents);
            if (value instanceof Typed t && TypeText.base(t.type()).equals("Range"))
                return Json.obj("type","Range","rangeType",t.type(),"items",contents);
            return contents;
        }
        return Numbers.encode(value);
    }
    private static List<Object> decodeItems(JsonArray array) {
        var values = new ArrayList<>();
        for (var item : array) values.add(decode(item));
        return List.copyOf(values);
    }
    public static Object decode(JsonElement element) {
        if (element.isJsonArray()) return decodeItems(element.getAsJsonArray());
        if (element.isJsonObject()) {
            var object = element.getAsJsonObject();
            switch (object.get("type").getAsString()) {
                case "Map" -> { return builtin("Map",decodeItems(object.getAsJsonArray("entries"))); }
                case "Set" -> { return orderedSet(decodeItems(object.getAsJsonArray("items"))); }
                case "Tuple" -> { return tuple(decodeItems(object.getAsJsonArray("items"))); }
                case "Range" -> {
                    if (object.has("start")) return range(decode(object.get("start")),decode(object.get("end")),
                            object.get("inclusive").getAsBoolean(),decode(object.get("step")));
                    return new Sequence(object.get("rangeType").getAsString(),decodeItems(object.getAsJsonArray("items")));
                }
                case "Variant" -> {
                    return new Variant(object.get("tag").getAsString(),decodeItems(object.getAsJsonArray("items")));
                }
            }
        }
        return Numbers.decode(element);
    }
}
