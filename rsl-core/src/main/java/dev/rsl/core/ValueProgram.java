package dev.rsl.core;

import com.google.gson.*;
import java.util.*;
import static dev.rsl.core.Numbers.*;

/** Pure, typed part of a frozen test expression. Observations are supplied by the current run. */
public abstract class ValueProgram {
    /** Optional observer of this evaluation, including resolved selectors. It never
     * supplies a value or executes an expression. Live waits normally have none. */
    public interface Observer {
        int mark();
        void read(JsonObject query,int gt,String phase,Object value,RuntimeException problem);
        void comparison(JsonObject expression,int leftStart,int rightStart,Object left,Object right,Object result);
        void branch(JsonObject expression,String chosen,String skipped);
        void sample(String port,int gt,String phase,Integer value);
        void probe(String part,Pos pos,JsonObject row);
        void eventWindow(int fromGt,int afterSeq,boolean complete);
        void event(JsonObject event);
    }
    protected Observer observer;
    public final void observeWith(Observer observer) { this.observer=observer; }

    public record Tag(String tag,List<Object> items) implements Aggregates.Tagged {
        public Tag { items=List.copyOf(items); }
        public Tag(String name,Object... items) { this(name,List.of(items)); }
    }
    public record Choice(String type,String tag) {}
    public record Fields(String type,Map<String,Object> fields) {
        public Fields {
            if (!(fields instanceof Members)) fields=Collections.unmodifiableMap(new LinkedHashMap<>(fields));
        }
        private Fields(String type,Map<String,Object> fields,Map<String,String> declared) {
            this(type,new Members(fields,declared));
        }
        private Map<String,String> declared() { return fields instanceof Members m ? m.declared : Map.of(); }
    }
    /** Declared field types constrain later updates but are not part of record equality. */
    private static final class Members extends AbstractMap<String,Object> {
        final Map<String,Object> values;
        final Map<String,String> declared;
        Members(Map<String,Object> values,Map<String,String> declared) {
            this.values=Collections.unmodifiableMap(new LinkedHashMap<>(values));
            this.declared=Map.copyOf(declared);
        }
        @Override public Set<Entry<String,Object>> entrySet() { return values.entrySet(); }
        @Override public Object get(Object key) { return values.get(key); }
    }

    public final Object evaluate(JsonObject expression,int gt,String phase) {
        return eval(expression,Map.of(),gt,phase);
    }

    protected abstract Object observation(JsonObject expr,int gt,String phase);

    protected Object operate(String op,Object x,Object y) {
        if (op.equals("..=")||op.equals("..<")||op.equals("..")) {
            return Aggregates.range(x,y,op.equals("..="),null);
        }
        return FrozenSpace.binary(op,x,y);
    }

    private static String text(JsonObject obj,String key) {
        var v=obj.get(key);
        return v==null || v.isJsonNull()?null:v.getAsString();
    }

    private static Object typed(Object v,String type,boolean explicit) {
        if (type==null || type.equals("IntLiteral") || type.equals("FloatLiteral")) return v;
        type=TypeText.writable(type);
        String name=TypeText.base(type);
        if (name.equals("Optional") || name.equals("Result")) {
            if (!(v instanceof Aggregates.Tagged tag)) throw invalid(type,v);
            var parts=TypeText.args(type);
            if (name.equals("Optional")) {
                if (tag.tag().equals("None") && tag.items().isEmpty()) return v;
                if (!tag.tag().equals("Some")) throw invalid(type,v);
            } else if (!tag.tag().equals("Ok") && !tag.tag().equals("Err")) throw invalid(type,v);
            if (tag.items().size()!=1) throw invalid(type,v);
            String param=tag.tag().equals("Err")?parts.getLast():parts.getFirst();
            var item=typed(tag.items().getFirst(),param,explicit);
            return item==tag.items().getFirst()?v:new Tag(tag.tag(),item);
        }
        if (Set.of("Array","List","Set","Map","Tuple","Range").contains(name)) {
            if (type.endsWith(",?>") && v instanceof List<?> items)
                type=type.substring(0,type.length()-2)+items.size()+">";
            return Aggregates.convert(v,type,explicit,ValueProgram::typed);
        }
        if (v instanceof Choice c && c.type().equals(type) || v instanceof Fields f && f.type().equals(type)) return v;
        if (name.startsWith("$")) throw invalid(type,v);
        if (FrozenSpace.type(name)) return FrozenSpace.convert(v,name);
        if (Set.of("Resource","Block","Item","Dimension","Entity","Biome","Fluid").contains(name)) {
            if (v instanceof String resource && resource.contains(":")) return resource;
            throw invalid(type,v);
        }
        if (Set.of("Policy","Chunks","Auto","SamplePhase","EdgeKind","Mode","ContractProperty","EvidenceGap").contains(name)) {
            if (v instanceof String token) return token;
            throw invalid(type,v);
        }
        if (name.equals("Quantity")) {
            if (type.equals(Numbers.typeOf(v))) return v;
            throw invalid(type,v);
        }
        return explicit?Numbers.cast(v,type):Numbers.check(v,type);
    }

    private List<Object> items(JsonArray array,Map<String,Object> scope,int t,String phase) {
        var values=new ArrayList<>();
        for (var e:array) values.add(eval(e.getAsJsonObject(),scope,t,phase));
        return values;
    }

    private Object eval(JsonObject e,Map<String,Object> scope,int t,String phase) {
        // A preview may represent a world read without physical coordinates.
        // Resolve that placeholder only if evaluation actually needs this branch.
        if(e.has("nativeOnly") && e.get("nativeOnly").getAsBoolean())return observed(e,t,phase);
        String op=text(e,"op");
        return switch(op) {
            case "const" -> Aggregates.decode(e.get("value"));
            case "local" -> {
                String name=text(e,"name");
                if(!scope.containsKey(name))throw new IllegalArgumentException("UNBOUND "+name);
                yield scope.get(name);
            }
            case "slot","value","held","ordered","rise","fall","singleRise","atEvent","logistics","firstRise","firstFall","blockAt","stateAt","quantity","entityCount","loaded","blockTicking","entityTicking","history","lastChange" ->
                    observed(request(e,scope,t,phase),t,phase);
            case "evaluationError" -> throw new IllegalArgumentException(text(e,"message"));
            case "update" -> update(eval(e.getAsJsonObject("target"),scope,t,phase),text(e,"type"),
                    e.getAsJsonArray("path"),0,e.getAsJsonObject("value"),scope,t,phase);
            case "bind" -> Numbers.bind(eval(e.getAsJsonObject("arg"),scope,t,phase));
            case "!" -> !bool(eval(e.getAsJsonObject("arg"),scope,t,phase));
            case "unary" -> unary(text(e,"operator"),eval(e.getAsJsonObject("arg"),scope,t,phase));
            case "cast","coerce" -> typed(eval(e.getAsJsonObject("arg"),scope,t,phase),text(e,"type"),op.equals("cast"));
            case "tryAs" -> {
                Object arg=eval(e.getAsJsonObject("arg"),scope,t,phase);
                try { yield new Tag("Ok",typed(arg,text(e,"type"),true)); }
                catch (IllegalArgumentException | ArithmeticException | UnsupportedOperationException ex) {
                    yield new Tag("Err",ex.getMessage());
                }
            }
            case "step" -> {
                var bounds=e.getAsJsonObject("left");
                var start=eval(bounds.getAsJsonObject("left"),scope,t,phase);
                var end=eval(bounds.getAsJsonObject("right"),scope,t,phase);
                var step=eval(e.getAsJsonObject("right"),scope,t,phase);
                yield Aggregates.range(start,end,"..=".equals(text(bounds,"op")),step);
            }
            case "select" -> {
                boolean test=bool(eval(e.getAsJsonObject("condition"),scope,t,phase));
                if(observer!=null)observer.branch(e,test?"then":"else",test?"else":"then");
                yield typed(eval(e.getAsJsonObject(test?"then":"else"),scope,t,phase),text(e,"type"),false);
            }
            case "match" -> match(e,scope,t,phase);
            case "variant" -> new Tag(text(e,"tag"),items(e.getAsJsonArray("args"),scope,t,phase));
            case "choice" -> new Choice(text(e,"type"),text(e,"tag"));
            case "region" -> Json.GSON.fromJson(e.get("value"),dev.rsl.space.Region.class);
            case "record" -> {
                var fields=new LinkedHashMap<String,Object>();
                for (var field:e.getAsJsonObject("fields").entrySet())
                    fields.put(field.getKey(),eval(field.getValue().getAsJsonObject(),scope,t,phase));
                var types=new LinkedHashMap<String,String>();
                if (e.has("fieldTypes")) e.getAsJsonObject("fieldTypes").entrySet()
                        .forEach(field -> types.put(field.getKey(),field.getValue().getAsString()));
                yield new Fields(text(e,"type"),fields,types);
            }
            case "field" -> {
                var target=eval(e.getAsJsonObject("target"),scope,t,phase);
                String k=text(e,"name");
                if (target instanceof Fields f && f.fields().containsKey(k)) yield f.fields().get(k);
                if (target instanceof Map<?,?> m && m.containsKey(k)) yield m.get(k);
                if (Set.of("length","size","count").contains(k)) yield FrozenSpace.builtin("len",List.of(target));
                if (FrozenSpace.coordinate(target)) yield FrozenSpace.component(target,k);
                throw new IllegalArgumentException("FIELD "+k);
            }
            case "iterate" -> iterate(e,scope,t,phase);
            case "set" -> Aggregates.orderedSet(items(e.getAsJsonArray("items"),scope,t,phase));
            case "tuple" -> Aggregates.tuple(items(e.getAsJsonArray("items"),scope,t,phase));
            case "list" -> typed(items(e.getAsJsonArray("items"),scope,t,phase),text(e,"type"),false);
            case "index" -> {
                Object v=eval(e.getAsJsonObject("target"),scope,t,phase);
                var indices=items(e.getAsJsonArray("indices"),scope,t,phase);
                yield Aggregates.index(v,indices);
            }
            case "call","construct" -> invoke(e,scope,t,phase);
            case "builtin" -> {
                var args=items(e.getAsJsonArray("args"),scope,t,phase);
                if (e.has("axes")) {
                    var order=e.getAsJsonArray("axes");
                    var values=new Object[3];
                    for (int i=0;i<args.size();i++) values[order.get(i).getAsInt()]=args.get(i);
                    args=List.of(values);
                }
                yield FrozenSpace.builtin(text(e,"name"),args);
            }
            case "reentry" -> throw new IllegalArgumentException("RECURSION "+text(e,"path"));
            default -> {
                if (!e.has("left") || !e.has("right")) throw new IllegalArgumentException("ASSERTION_OPERATOR "+op);
                int left=observer==null?0:observer.mark();
                Object x=eval(e.getAsJsonObject("left"),scope,t,phase);
                if (op.equals("&&") && !bool(x) || op.equals("||") && bool(x)) {
                    if(observer!=null)observer.branch(e,"left","right");
                    yield op.equals("||");
                }
                int right=observer==null?0:observer.mark();
                Object y=eval(e.getAsJsonObject("right"),scope,t,phase);
                if(observer==null || !Set.of("==","!=","<",">","<=",">=").contains(op))yield operate(op,x,y);
                Object result=null;
                try { yield result=operate(op,x,y); }
                finally { observer.comparison(e,left,right,x,y,result); }
            }
        };
    }

    private Object observed(JsonObject query,int gt,String phase) {
        if(observer==null)return observation(query,gt,phase);
        Object value;
        try { value=observation(query,gt,phase); }
        catch(RuntimeException problem) {
            observer.read(query,gt,phase,null,problem);
            throw problem;
        }
        observer.read(query,gt,phase,value,null);
        return value;
    }

    /** Selection, history bounds and expected values are evaluated only after a query is reached. */
    private JsonObject request(JsonObject expr,Map<String,Object> scope,int t,String phase) {
        if ("atEvent".equals(text(expr,"op"))) {
            var resolved=expr.deepCopy();
            for (String k:List.of("event","signal")) resolved.add(k,request(expr.getAsJsonObject(k),scope,t,phase));
            return resolved;
        }
        if (!expr.has("index") && !expr.has("window") && !expr.has("events") && !expr.has("expectedExpr"))
            return expr;
        var resolved=expr.deepCopy();
        if (expr.has("index")) {
            var index=eval(resolved.remove("index").getAsJsonObject(),scope,t,phase);
            if (index instanceof Aggregates.RangeValue range) {
                var lanes=new JsonArray();
                for (var lane:range) lanes.add(integer(lane));
                if (lanes.isEmpty()) throw new IllegalArgumentException("EMPTY_SLICE");
                resolved.add("lanes",lanes);
            } else resolved.addProperty("port",text(expr,"port")+"["+integer(index)+"]");
        }
        if (expr.has("expectedExpr")) resolved.add("expected",
                Aggregates.encode(eval(resolved.remove("expectedExpr").getAsJsonObject(),scope,t,phase)));
        if (expr.has("window")) {
            var bounds=eval(resolved.remove("window").getAsJsonObject(),scope,t,phase);
            if (!(bounds instanceof Aggregates.RangeValue r) || !r.progression().time())
                throw new IllegalArgumentException("WINDOW 需要时间范围");
            resolved.add("range",Aggregates.encode(bounds));
        }
        if (expr.has("events")) {
            var events=new JsonArray();
            for (var event:expr.getAsJsonArray("events")) events.add(request(event.getAsJsonObject(),scope,t,phase));
            resolved.add("events",events);
        }
        return resolved;
    }

    private Object iterate(JsonObject e,Map<String,Object> scope,int t,String phase) {
        var args=items(e.getAsJsonArray("args"),scope,t,phase);
        var names=e.getAsJsonArray("names");
        String op=text(e,"name");
        java.util.function.Function<List<Object>,Object> apply=values->{
            var local=new LinkedHashMap<>(scope);
            for (int i=0;i<names.size();i++) local.put(names.get(i).getAsString(),values.get(i));
            return eval(e.getAsJsonObject("body"),local,t,phase);
        };
        if (op.equals("array")) {
            int size=integer(args.getFirst());
            if (size<0)throw new IllegalArgumentException("array size "+size);
            var result=new ArrayList<>();
            for (long i=0;i<size;i++)result.add(apply.apply(List.of(i)));
            return List.copyOf(result);
        }
        Object callback=switch (op) {
            case "fold" -> (java.util.function.BiFunction<Object,Object,Object>)(a,b)->apply.apply(List.of(a,b));
            case "filter" -> (java.util.function.Predicate<Object>)v->bool(apply.apply(List.of(v)));
            case "map" -> (java.util.function.Function<Object,Object>)v->apply.apply(List.of(v));
            default -> throw new IllegalArgumentException("UNKNOWN_CALLBACK "+op);
        };
        args.add(callback);
        return Aggregates.builtin(op,args);
    }

    private Object match(JsonObject e,Map<String,Object> scope,int t,String phase) {
        var subject=eval(e.getAsJsonObject("subject"),scope,t,phase);
        String label=switch(subject) {
            case Aggregates.Tagged v -> v.tag();
            case Choice choice -> choice.tag();
            default -> subject.toString();
        };
        for (var arm:e.getAsJsonArray("arms")) {
            var a=arm.getAsJsonObject();
            String tag=text(a,"tag");
            if (!tag.equals(label)) continue;
            if(observer!=null)observer.branch(e,tag,null);
            var local=new LinkedHashMap<>(scope);
            int i=0;
            if (subject instanceof Aggregates.Tagged v) for (var key:a.getAsJsonArray("names")) {
                if (!key.getAsString().equals("_")) local.put(key.getAsString(),v.items().get(i));
                i++;
            }
            return typed(eval(a.getAsJsonObject("value"),local,t,phase),text(e,"type"),false);
        }
        throw new IllegalArgumentException("MISSING_ARM "+label);
    }

    private Object invoke(JsonObject e,Map<String,Object> caller,int t,String phase) {
        var args=new LinkedHashMap<String,Object>();
        for (var item:e.getAsJsonArray("args")) {
            var a=item.getAsJsonObject();
            args.put(text(a,"name"),eval(a.getAsJsonObject("value"),caller,t,phase));
        }
        var scope=new LinkedHashMap<String,Object>();
        var types=new LinkedHashMap<String,String>();
        for (var formal:e.getAsJsonArray("params")) {
            var p=formal.getAsJsonObject();
            String name=text(p,"name");
            Object value=args.containsKey(name)?args.get(name):eval(p.getAsJsonObject("default"),scope,t,phase);
            scope.put(name,typed(value,text(p,"type"),false));
            if (text(p,"type")!=null) types.put(name,text(p,"type"));
        }
        if (text(e,"op").equals("construct")) return new Fields(text(e,"result"),scope,types);
        Object result=execute(e.getAsJsonArray("body"),scope,types,t,phase);
        if (result==null)throw new IllegalArgumentException("MISSING_RETURN "+text(e,"name"));
        return typed(result,text(e,"result"),false);
    }

    private static String valueType(Object value) {
        if (value instanceof Fields f) return f.type();
        if (value instanceof Choice c) return c.type();
        if (value instanceof Aggregates.Typed v && !v.type().equals("Tuple")) return v.type();
        return Numbers.typeOf(value);
    }

    /** Rebuild just the changed path. The original argument and other copies keep their values. */
    private Object update(Object current,String type,JsonArray path,int depth,JsonObject rhs,
                          Map<String,Object> scope,int t,String phase) {
        if (type==null) type=valueType(current);
        if (depth==path.size()) return typed(eval(rhs,scope,t,phase),type,false);
        if (type!=null && type.startsWith("readonly ")) throw new IllegalArgumentException("只读路径不能写入");
        var step=path.get(depth).getAsJsonObject();
        String field=text(step,"field");
        if (field!=null && current instanceof Fields record) {
            if (!record.fields().containsKey(field)) throw new IllegalArgumentException("FIELD "+field);
            var fields=new LinkedHashMap<>(record.fields());
            fields.put(field,update(fields.get(field),record.declared().get(field),path,depth+1,rhs,scope,t,phase));
            return new Fields(record.type(),fields,record.declared());
        }
        Object index=field!=null?field:eval(step.getAsJsonObject("index"),scope,t,phase);
        List<String> args=type==null?List.of():TypeText.args(type);
        if (current instanceof List<?> list && field==null && !(current instanceof Aggregates.RangeValue)) {
            int i=integer(index);
            Object previous=list.get(i);
            String member=args.isEmpty()?null:args.get(TypeText.base(type).equals("Tuple")?i:0);
            var copy=new ArrayList<Object>(list);
            copy.set(i,update(previous,member,path,depth+1,rhs,scope,t,phase));
            if (type!=null) return new Aggregates.Sequence(type,copy);
            return current instanceof Aggregates.Typed ? Aggregates.tuple(copy) : List.copyOf(copy);
        }
        if (current instanceof Map<?,?> map) {
            Object key=Aggregates.mapKey(map,args.isEmpty()?index:typed(index,args.getFirst(),false));
            if (!map.containsKey(key) && depth+1<path.size()) throw new IllegalArgumentException("Missing key "+key);
            var copy=new LinkedHashMap<Object,Object>(map);
            copy.put(key,update(map.get(key),args.isEmpty()?null:args.getLast(),path,depth+1,rhs,scope,t,phase));
            return Collections.unmodifiableMap(copy);
        }
        throw new IllegalArgumentException("不能经此路径修改 "+type);
    }

    private Object execute(JsonArray statements,Map<String,Object> scope,Map<String,String> types,int t,String phase) {
        for (var statement:statements) {
            var s=statement.getAsJsonObject();
            String op=text(s,"op"), k=text(s,"name");
            switch(op) {
                case "return" -> { return eval(s.getAsJsonObject("value"),scope,t,phase); }
                case "bind","assign" -> {
                    var rhs=s.getAsJsonObject("value");
                    if (s.has("path")) {
                        scope.put(k,update(scope.get(k),types.get(k),s.getAsJsonArray("path"),0,rhs,scope,t,phase));
                        break;
                    }
                    Object value=eval(rhs,scope,t,phase);
                    if (op.equals("bind")) {
                        String type=text(s,"type");
                        if (type==null && value instanceof Map<?,?> && "local".equals(text(rhs,"op")))
                            type=types.get(text(rhs,"name"));
                        if (type==null) { value=Numbers.bind(value); type=valueType(value); }
                        types.put(k,type);
                    }
                    scope.put(k,typed(value,types.get(k),false));
                }
                case "if" -> {
                    boolean test=bool(eval(s.getAsJsonObject("condition"),scope,t,phase));
                    if(observer!=null)observer.branch(s,test?"then":"else",test?"else":"then");
                    var result=block(s.getAsJsonArray(test?"then":"else"),scope,types,t,phase,null,null);
                    if(result!=null)return result;
                }
                case "for" -> {
                    Object data=eval(s.getAsJsonObject("items"),scope,t,phase);
                    if (data instanceof Map<?,?> map) data=map.keySet();
                    if (!(data instanceof Iterable<?> seq)) throw new IllegalArgumentException("LOOP "+k);
                    for (var v:seq) {
                        var result=block(s.getAsJsonArray("body"),scope,types,t,phase,k,v);
                        if(result!=null)return result;
                    }
                }
                default -> throw new IllegalArgumentException("STATEMENT "+op);
            }
        }
        return null;
    }

    private Object block(JsonArray statements,Map<String,Object> outer,Map<String,String> types,
                         int t,String phase,String local,Object value) {
        var scope=new LinkedHashMap<>(outer);
        var declared=new HashSet<String>();
        if (local!=null) { scope.put(local,value); declared.add(local); }
        var nestedTypes=new LinkedHashMap<>(types);
        for (var s:statements) {
            var statement=s.getAsJsonObject();
            if ("bind".equals(text(statement,"op"))) declared.add(text(statement,"name"));
            var one=new JsonArray();
            one.add(statement);
            Object outcome=execute(one,scope,nestedTypes,t,phase);
            if (outcome!=null) return outcome;
            for (String k:outer.keySet()) if(!declared.contains(k)) outer.put(k,scope.get(k));
        }
        return null;
    }
}
