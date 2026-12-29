package dev.rsl.lang;

import dev.rsl.core.Aggregates.Sequence;
import dev.rsl.core.Aggregates.Typed;
import dev.rsl.core.Pos;
import dev.rsl.core.TypeText;
import dev.rsl.lang.Ast.Decl;
import dev.rsl.lang.Values.Variant;
import dev.rsl.space.Region;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Spliterator;
import java.util.function.Function;

import static dev.rsl.core.TypeText.*;

/** Retain the concrete type even for an empty collection, tuple or a collection of handles. */
final class ValueShapes {
    private ValueShapes() {}

    private static final class Dictionary extends AbstractMap<Object,Object> implements Typed {
        final String type;
        final Map<Object,Object> items;
        Dictionary(String type, Map<?,?> items) {
            this.type=type;
            this.items=Collections.unmodifiableMap(new LinkedHashMap<>(items));
        }
        public String type() { return type; }
        @Override public Set<Entry<Object,Object>> entrySet() { return items.entrySet(); }
        @Override public boolean containsKey(Object key) { return items.containsKey(key); }
        @Override public Object get(Object key) { return items.get(key); }
    }

    private static final class Members extends AbstractSet<Object> implements Typed {
        final String type;
        final Set<Object> items;
        Members(String type, Set<?> items) {
            this.type=type;
            this.items=Collections.unmodifiableSet(new LinkedHashSet<>(items));
        }
        public String type() { return type; }
        @Override public Iterator<Object> iterator() { return items.iterator(); }
        @Override public Spliterator<Object> spliterator() { return items.spliterator(); }
        @Override public int size() { return items.size(); }
        @Override public boolean contains(Object item) { return items.contains(item); }
    }

    static Object typed(Object value, String type) {
        return switch (value) {
            case List<?> list -> new Sequence(type,list);
            case Map<?,?> map -> new Dictionary(type,map);
            case Set<?> set -> new Members(type,set);
            default -> value;
        };
    }

    static List<?> tuple(List<?> items) {
        return new Sequence(compose("Tuple",items.stream().map(ValueShapes::of).toList()),items);
    }

    static String of(Object value) {
        String number = Values.typeOf(value);
        if (number!=null) return number;
        return switch (value) {
            case Typed t -> t.type();
            case JsonInput input -> input.shape();
            case Boolean ignored -> "Bool";
            case String ignored -> "String";
            case Values.CharValue ignored -> "Char";
            case Eval.Struct r -> r.type();
            case Eval.Choice c -> c.type();
            case Eval.Handle h -> (h.readonly() && !h.type().startsWith("readonly ") ? "readonly " : "")+h.type();
            case Eval.ReadOnly ref -> "readonly "+of(ref.declaration());
            case Decl d -> Character.toUpperCase(d.kind().charAt(0))+d.kind().substring(1);
            case Pos ignored -> "Pos";
            case Eval.Vec ignored -> "Vec";
            case Eval.Point ignored -> "Point";
            case Region ignored -> "Region";
            case List<?> list -> "Array<"+elements(list)+","+list.size()+">";
            case Set<?> set -> "Set<"+elements(set)+">";
            case Map<?,?> map -> "Map<"+elements(map.keySet())+","+elements(map.values())+">";
            case Variant v when v.type()!=null -> v.type();
            case Variant v -> switch (v.tag()) {
                case "None" -> "Optional<?>";
                case "Some" -> "Optional<"+of(v.items().getFirst())+">";
                case "Ok" -> "Result<"+of(v.items().getFirst())+",?>";
                case "Err" -> "Result<?,"+of(v.items().getFirst())+">";
                default -> throw Values.invalid("未知变体标签",v.tag());
            };
            default -> throw Values.invalid("不能推断类型",value);
        };
    }

    static String elements(Iterable<?> items) {
        var types=new LinkedHashSet<String>();
        for (Object item:items) types.add(of(item));
        return common(types);
    }

    static String common(String a, String b) { return common(List.of(a,b)); }

    private static String common(Collection<String> types) {
        var concrete=types.stream().filter(t -> !t.equals("?")).map(TypeText::writable).distinct().toList();
        if (concrete.isEmpty()) return "?";
        var first=concrete.getFirst();
        String kind=base(first), merged;
        if (concrete.size()==1) merged=first;
        else if (Set.of("Optional","Result","Array","List","Map","Set","Tuple").contains(kind)) {
            var positions=new ArrayList<List<String>>();
            for (String item:concrete) {
                var parts=args(item);
                if (!base(item).equals(kind) || !positions.isEmpty() && parts.size()!=positions.size())
                    throw Values.invalid("不兼容的类型",first,item);
                if (positions.isEmpty()) for (int i=0;i<parts.size();i++) positions.add(new ArrayList<>());
                for (int i=0;i<parts.size();i++) positions.get(i).add(parts.get(i));
            }
            if (kind.equals("Array") && positions.get(1).stream().distinct().count()!=1)
                throw Values.invalid("数组长度不同",concrete.toArray());
            merged=compose(kind,positions.stream().map(ValueShapes::common).toList());
        } else if (concrete.stream().anyMatch(t -> t.startsWith("$")))
            throw Values.invalid("具名类型不兼容",concrete.toArray());
        else merged=Values.commonType(concrete);
        return types.stream().anyMatch(t -> t.startsWith("readonly ")) ? "readonly "+merged : merged;
    }

    static boolean complete(String type) {
        return !type.contains("?") && !type.contains("IntLiteral") && !type.contains("FloatLiteral");
    }

    static String defaults(String type) {
        if (type.contains("?")) throw Values.invalid("缺少完整的目标类型，请提供类型标注",type);
        return substitute(type,key -> switch (key) {
            case "IntLiteral" -> "Int";
            case "FloatLiteral" -> "Float";
            default -> null;
        });
    }

    static Object readonly(Object value, Function<Region,Region> region) {
        return switch (value) {
            case Eval.Handle handle -> handle.asReadonly();
            case Decl d -> new Eval.ReadOnly(d);
            case Region area -> region.apply(area);
            case Eval.Struct r -> {
                var fields = new LinkedHashMap<String,Object>();
                r.fields().forEach((k,v) -> fields.put(k,readonly(v,region)));
                yield new Eval.Struct(r.type(),fields);
            }
            case Variant v -> new Variant(v.tag(),v.items().stream().map(item -> readonly(item,region)).toList(),v.type());
            case List<?> list -> typed(list.stream().map(item -> readonly(item,region)).toList(),of(list));
            case Map<?,?> map -> {
                var copy = new LinkedHashMap<>();
                map.forEach((k,v) -> copy.put(readonly(k,region),readonly(v,region)));
                yield typed(copy,of(map));
            }
            case Set<?> set -> {
                var copy = new LinkedHashSet<>();
                for (Object item : set) copy.add(readonly(item,region));
                yield typed(copy,of(set));
            }
            default -> value;
        };
    }
}
