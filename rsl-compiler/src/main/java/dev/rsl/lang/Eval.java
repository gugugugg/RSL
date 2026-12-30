package dev.rsl.lang;

import dev.rsl.core.Aggregates;
import dev.rsl.core.Pos;
import dev.rsl.core.Semantics;
import dev.rsl.core.TypeText;
import dev.rsl.space.Region;
import dev.rsl.lang.Ast.*;
import dev.rsl.core.Numbers.Bits;
import dev.rsl.lang.Values.Variant;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;

import static dev.rsl.lang.Values.*;

/** Evaluates pure RSL expressions against an already resolved module scope. */
public final class Eval {
    public record Range(Aggregates.Progression progression) implements Aggregates.RangeValue {
        public Range(int lo, int hi, boolean inclusive, int step) { this(lo,hi,inclusive,step,false); }
        public Range(int lo, int hi, boolean inclusive, int step, boolean time) {
            this(Aggregates.range(time?duration(lo):lo,time?duration(hi):hi,inclusive,time?duration(step):step));
        }
        public boolean time() { return progression.time(); }
        public boolean inclusive() { return progression.inclusive(); }
        // These projections are used only for spatial indices, signal lanes and observation windows.
        public int lo() { return endpoint(progression.start()); }
        public int hi() { return endpoint(progression.end()); }
        public int step() { return endpoint(progression.step()); }
        public List<Integer> values() { return Region.range(lo(),hi(),inclusive(),step()); }
        @Override public String toString() {
            return progression.start()+(inclusive()?"..=":"..<")+progression.end()+" step "+progression.step();
        }
    }
    public record Point(double x, double y, double z) {}
    public record Vec(int x, int y, int z) {
        Pos offset() { return new Pos(x,y,z); }
    }
    public record Struct(String type, Map<String,Object> fields) {
        public Struct { fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields)); }
    }
    public record Choice(String type, String name) {}
    /** A definition passed through a read-only parameter keeps that access on subsequent calls. */
    public record ReadOnly(Decl declaration) {}
    public interface Handle {
        Decl declaration();
        String type();
        boolean readonly();
        Handle asReadonly();
    }
    @FunctionalInterface public interface Constructor {
        Object create(Decl decl, Call call, Map<String,Object> scope, boolean readonly);
    }
    @FunctionalInterface public interface Projection {
        Object read(Expr expression, Map<String,Object> scope);
    }
    @FunctionalInterface public interface RegionObserver {
        void derived(Region result, Region receiver, Object other);
    }
    private record TypeRef(String name) {
        TypeRef { name=argument(name); }
        // Generic arguments compare by their concrete type. A physical signal keeps its port layout.
        private static String argument(String type) {
            if (type.startsWith("readonly ")) return "readonly "+argument(TypeText.writable(type));
            if (type.equals("Bits<1>")) return "Bit";
            List<String> args=typeArgs(type);
            if (args.isEmpty() || base(type).equals("Signal")) return type;
            return TypeText.compose(base(type),args.stream().map(TypeRef::argument).toList());
        }
        @Override public String toString() { return name; }
    }

    private final Map<String,Decl> visible;
    private final String file;
    private final Function<Decl,Map<String,Decl>> scopeFor;
    private final ArrayDeque<Decl> active;
    @FunctionalInterface public interface ReadObserver {
        void read(Expr expression, Map<String,Object> scope, Object result);
        default void bind(Map<String,Object> scope, String name, Expr expression) {}
        default void write(Map<String,Object> scope, Assign assignment) {}
        default void copy(Map<String,Object> from, Map<String,Object> to, String name) {}
        default void leave(Map<String,Object> scope) {}
        default void result(Call call, Map<String,Object> scope, Expr returned) {}
        default void loop(Map<String,Object> scope, For loop, int ordinal) {}
        default void iteration(Call call, String operation, int index) {}
        default void yielded(Expr body, Object result) {}
        default void element(Call call, int index, Expr expression) {}
    }

    private record Hooks(Constructor constructor, Projection projection, RegionObserver regions,
                         Function<Region,Region> readonly, ReadObserver reads) {}
    private final Hooks hooks;

    public Eval(Map<String,Decl> visible, String file) {
        this(visible,file,null);
    }

    public Eval(Map<String,Decl> visible, String file, Function<Decl,Map<String,Decl>> scopeFor) {
        this(visible,file,scopeFor,new ArrayDeque<>(),new Hooks(null,null,null,Function.identity(),null));
    }

    private Eval(Map<String,Decl> visible, String file, Function<Decl,Map<String,Decl>> scopeFor,
                 ArrayDeque<Decl> active, Hooks hooks) {
        this.visible = visible;
        this.file = file;
        this.scopeFor = scopeFor;
        this.active = active;
        this.hooks = hooks;
    }

    private Eval with(Hooks hooks) { return new Eval(visible,file,scopeFor,active,hooks); }

    public Eval constructors(Constructor factory) {
        return with(new Hooks(factory,hooks.projection,hooks.regions,hooks.readonly,hooks.reads));
    }
    public Eval projections(Projection reader) {
        return with(new Hooks(hooks.constructor,reader,hooks.regions,hooks.readonly,hooks.reads));
    }
    /** Check actual parameter values before folding, then expose the logic-only built-in in this scope. */
    public Eval forLogic(Block block, Map<String,Object> arguments, Projection readWord) {
        if (visible instanceof ModuleScope scope) scope.checkLogic(block,arguments);
        if (visible.containsKey("readWord")) return this;
        return projections((expr,vars) -> {
            if (expr instanceof Call c && c.callee() instanceof Name n && n.name().equals("readWord")
                    && !vars.containsKey(n.name())) return readWord.read(c,vars);
            return hooks.projection==null ? null : hooks.projection.read(expr,vars);
        });
    }
    public Eval regionDerived(RegionObserver observer) {
        return with(new Hooks(hooks.constructor,hooks.projection,observer,hooks.readonly,hooks.reads));
    }
    public Eval readonlyRegions(Function<Region,Region> protect) {
        return with(new Hooks(hooks.constructor,hooks.projection,hooks.regions,protect,hooks.reads));
    }
    public Eval reads(ReadObserver observer) {
        return with(new Hooks(hooks.constructor,hooks.projection,hooks.regions,hooks.readonly,observer));
    }
    private Eval pure() {
        if (hooks.constructor==null && hooks.projection==null) return this;
        return with(new Hooks(null,null,hooks.regions,hooks.readonly,hooks.reads));
    }

    // Evaluate actual arguments at the call site, defaults and bodies at the definition site.
    private Eval owner(Decl decl) {
        if (scopeFor==null || decl.span().file().equals(file)) return this;
        return new Eval(scopeFor.apply(decl),decl.span().file(),scopeFor,active,hooks);
    }

    public static Pos pos(Object value) {
        if (value instanceof Pos p) return p;
        if (value instanceof List<?> xyz && xyz.size() == 3)
            return new Pos(integer(xyz.get(0)),integer(xyz.get(1)),integer(xyz.get(2)));
        throw invalid("expected Pos or (x,y,z)",value);
    }

    private static Pos size(Object value) {
        Pos p = pos(value);
        if (p.x() <= 0 || p.y() <= 0 || p.z() <= 0) throw invalid("Size must be positive",p);
        return p;
    }

    private static Vec vector(Object value) {
        if (value instanceof Vec v) return v;
        if (!(value instanceof List<?>)) throw invalid("expected Vec",value);
        Pos p = pos(value);
        return new Vec(p.x(),p.y(),p.z());
    }

    private static Point point(Object value) {
        if (value instanceof Point p) return p;
        if (value instanceof List<?> xyz && xyz.size() == 3)
            return new Point(number(xyz.get(0)),number(xyz.get(1)),number(xyz.get(2)));
        throw invalid("expected Point",value);
    }

    private static double number(Object value) {
        if (value instanceof Number n) return finite(n.doubleValue());
        throw invalid("expected number",value);
    }

    public Object eval(Expr e, Map<String,Object> vars) {
        Object result=evaluate(e,vars);
        if (hooks.reads!=null) hooks.reads.read(e,vars,result);
        return result;
    }

    private Object evaluate(Expr e, Map<String,Object> vars) {
        try {
            if (hooks.projection!=null && (e instanceof Member || e instanceof Index || e instanceof Call)) {
                Object value = hooks.projection.read(e,vars);
                if (value!=null) return value;
            }
            Object result = switch (e) {
                case Name n -> name(n.name(),vars);
                case Literal l -> literal(l);
                case Tuple t -> ValueShapes.tuple(items(t.items(),vars));
                case ArrayLiteral a -> sequence(items(a.items(),vars),true);
                case Unary u -> unary(u.op(),eval(u.value(),vars));
                case Binary b -> operation(b,vars);
                case Conditional c -> eval(bool(eval(c.condition(),vars)) ? c.ifTrue() : c.ifFalse(),vars);
                case Cast c -> convert(eval(c.value(),vars),resolveType(c.type(),vars),true);
                case Member m -> member(m,vars);
                case Index i -> index(i,vars);
                case Call c -> call(c,vars);
                case Match m -> match(m,vars);
                case Generic g -> throw invalid("missing generic arguments or call",g.types());
                case Lambda l -> throw invalid("lambda 只能在逐项构造和集合变换中使用",l.names());
            };
            if (e instanceof Conditional || e instanceof Match || e instanceof ArrayLiteral ||
                    e instanceof Call && (result instanceof List<?> || result instanceof Set<?> || result instanceof Map<?,?>)) {
                String merged = ModuleScope.type(visible,e);
                // A nonempty array carries the constructed implementation, which may refine a public interface.
                if (result instanceof List<?> items && !items.isEmpty() && items.getFirst() instanceof Handle) return result;
                if (merged!=null && result instanceof List<?> items && base(merged).equals("Array") &&
                        merged.endsWith(",?>")) {
                    // The array constructor already evaluated its length, including the zero case.
                    merged=merged.substring(0,merged.length()-2)+items.size()+">";
                }
                if (merged!=null && ValueShapes.complete(merged)) return check(result,merged,vars);
            }
            return result;
        } catch (SyntaxError err) {
            throw err;
        } catch (IllegalArgumentException | UnsupportedOperationException | ArithmeticException | IndexOutOfBoundsException err) {
            var error=new SyntaxError(e.span(),err.getMessage());
            error.initCause(err);
            throw error;
        }
    }

    private List<Object> items(List<Expr> exprs, Map<String,Object> vars) {
        return exprs.stream().map(item -> eval(item,vars)).toList();
    }

    private Object sequence(List<?> items, boolean fixed) {
        String element = ValueShapes.elements(items);
        String type = fixed ? "Array<"+element+","+items.size()+">" : "List<"+element+">";
        return ValueShapes.complete(element) ? convert(items,type,false) : ValueShapes.typed(items,type);
    }

    private Object name(String name, Map<String,Object> vars) {
        if (vars.containsKey(name)) return vars.get(name);
        if (visible.containsKey(name)) return visible.get(name);
        return switch (name) {
            case "None" -> new Variant("None", List.of());
            case "loaded", "native", "auto", "pre", "post", "rising", "falling", "strict", "sameOnly", "replace",
                 "survival", "creative", "adventure", "spectator", "emptySlot", "keepExisting",
                 "identity", "combinational" -> name;
            default -> throw new IllegalArgumentException("Unknown name " + name);
        };
    }

    private static int endpoint(Object value) { return isTime(value) ? ticks(value) : integer(value); }

    private Range range(Binary bounds, Expr stride, Map<String,Object> vars) {
        Object a=eval(bounds.left(),vars), b=eval(bounds.right(),vars);
        return new Range(Aggregates.range(a,b,bounds.op().equals("..="),stride==null ? null : eval(stride,vars)));
    }

    private Object operation(Binary expr, Map<String,Object> vars) {
        String op = expr.op();
        if (op.equals("step") && expr.left() instanceof Binary bounds)
            return range(bounds,expr.right(),vars);
        if ((op.equals("..<") || op.equals("..=")) && expr.right()!=null)
            return range(expr,null,vars);
        Object a = eval(expr.left(),vars);
        if (op.equals("&&") && !bool(a)) return false;
        if (op.equals("||") && bool(a)) return true;
        if (expr.right() == null) throw invalid("open range only allowed in types",op);
        Object b = eval(expr.right(),vars);
        if (a instanceof Region x && b instanceof Region y) {
            Region result = switch (op) {
                case "|", "+" -> x.union(y);
                case "&" -> x.intersect(y);
                case "-" -> x.subtract(y);
                default -> throw invalid(op, x, y);
            };
            return derived(result,x,y);
        }
        if (a instanceof Pos x && b instanceof Pos y && op.equals("-"))
            return new Vec(Math.subtractExact(x.x(),y.x()),Math.subtractExact(x.y(),y.y()),Math.subtractExact(x.z(),y.z()));
        if (a instanceof Pos x && b instanceof Vec v && (op.equals("+") || op.equals("-"))) {
            int sign = op.equals("+") ? 1 : -1;
            return new Pos(Math.addExact(x.x(),Math.multiplyExact(sign,v.x)),
                    Math.addExact(x.y(),Math.multiplyExact(sign,v.y)),
                    Math.addExact(x.z(),Math.multiplyExact(sign,v.z)));
        }
        if (a instanceof Vec x && b instanceof Vec y && (op.equals("+") || op.equals("-"))) {
            int sign = op.equals("+") ? 1 : -1;
            return new Vec(Math.addExact(x.x,Math.multiplyExact(sign,y.x)),
                    Math.addExact(x.y,Math.multiplyExact(sign,y.y)),
                    Math.addExact(x.z,Math.multiplyExact(sign,y.z)));
        }
        if (a instanceof Vec || b instanceof Vec) {
            if (op.equals("*")) {
                Vec v = a instanceof Vec vec ? vec : (Vec)b;
                int factor = integer(a instanceof Vec ? b : a);
                return new Vec(Math.multiplyExact(v.x,factor),Math.multiplyExact(v.y,factor),Math.multiplyExact(v.z,factor));
            }
        }
        if ((op.equals("==") || op.equals("!=")) && (a instanceof Variant || a instanceof List<?> ||
                a instanceof Set<?> || a instanceof Map<?,?> || a instanceof Struct || a instanceof Choice)) {
            String type=ValueShapes.defaults(ValueShapes.common(typeOf(a),typeOf(b)));
            a=check(a,type);
            b=check(b,type);
        }
        Object result=binary(op,a,b);
        if (result instanceof Set<?> || result instanceof Map<?,?>) {
            String merged=ValueShapes.common(typeOf(a),typeOf(b));
            return ValueShapes.complete(merged) ? convert(result,merged,false) : ValueShapes.typed(result,merged);
        }
        return result;
    }

    private Region derived(Region result, Region receiver, Object other) {
        if (hooks.regions!=null) hooks.regions.derived(result,receiver,other);
        return result;
    }

    private static String path(Expr expr) {
        if (expr instanceof Name n) return n.name();
        if (expr instanceof Member m) {
            String root = path(m.target());
            if (!root.isEmpty()) return root+"."+m.name();
        }
        return "";
    }

    private Object member(Member expr, Map<String,Object> vars) {
        String path = path(expr);
        if (vars.containsKey(path)) return vars.get(path);
        boolean shadowed = vars.containsKey(root(path));
        if (!shadowed && visible.containsKey(path)) return visible.get(path);
        String key = expr.name();
        if (!shadowed && expr.target() instanceof Name n) {
            if (n.name().equals("mc")) return "minecraft:"+key;
            if (n.name().equals("unit") || n.name().equals("wall")) return Values.unit(path);
        }
        Object base = eval(expr.target(),vars);
        if (base instanceof Decl d && d.kind().equals("enum")) {
            if (d.params().stream().noneMatch(p -> p.name().equals(key))) throw invalid("unknown variant "+d.name(),key);
            return new Choice(ModuleScope.identity(visible,d),key);
        }
        if (base instanceof Struct r && r.fields.containsKey(key)) return r.fields.get(key);
        if (base instanceof Map<?,?> map && map.containsKey(key)) return map.get(key);
        if (base instanceof Pos p) return component(key,p.x(),p.y(),p.z());
        if (base instanceof Point p) return component(key,p.x,p.y,p.z);
        if (base instanceof Vec p) return component(key,p.x,p.y,p.z);
        if (key.equals("size") || key.equals("count") || key.equals("length")) {
            if (base instanceof Range r) return r.progression().length().longValueExact();
            if (base instanceof Region r) return r.size();
            return builtin("len",List.of(base));
        }
        throw invalid("Unknown member "+key,base);
    }

    private static String root(String path) {
        int dot=path.indexOf('.');
        return dot<0 ? path : path.substring(0,dot);
    }

    private static Object component(String key, Object x, Object y, Object z) {
        return switch (key) {
            case "x" -> x;
            case "y" -> y;
            case "z" -> z;
            default -> throw invalid("unknown coordinate",key);
        };
    }

    private Object index(Index expr, Map<String,Object> vars) {
        Object target = eval(expr.target(),vars);
        for (Expr sub : expr.indices()) target = at(target,eval(sub,vars),sub.span());
        return target;
    }

    private Object at(Object target, Object key, Span site) {
        try {
            if (key instanceof Range r) {
                if (target instanceof Bits && (r.time() || r.progression().isEmpty()))
                    throw invalid("位组切片必须是非空整数范围",r);
                if (r.time()) throw invalid("切片必须使用整数范围",r);
            }
            Object result=Aggregates.at(target,key,key instanceof Range);
            return key instanceof Range && result instanceof List<?> items ? slice(target,items) : result;
        } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
            var error=new SyntaxError(site,e.getMessage());
            error.initCause(e);
            throw error;
        }
    }

    private Struct physicalValue(Call call,String name,Map<String,Object> vars) {
        var fields=new LinkedHashMap<String,Object>();
        var state=new LinkedHashMap<String,String>();
        var data=new LinkedHashMap<String,Object>();
        if(name.equals("repeater")) {
            var values=new LinkedHashMap<String,Object>();
            for(var arg:call.args()) {
                String key=arg.name()==null?(values.isEmpty()?"output":"delay"):arg.name();
                if(values.putIfAbsent(key,eval(arg.value(),vars))!=null)throw new SyntaxError(arg.span(),"ARGUMENT "+key);
            }
            int gt=ticks(values.get("delay"));
            if(gt<2 || gt>8 || gt%2!=0)throw new SyntaxError(call.span(),"DELAY 中继器需要 1rt 到 4rt 整档延时");
            String facing=switch(String.valueOf(values.get("output"))) {
                case "+X" -> "west"; case "-X" -> "east"; case "+Z" -> "north"; case "-Z" -> "south";
                default -> throw new SyntaxError(call.span(),"ORIENTATION 中继器输出必须水平");
            };
            fields.put("id","minecraft:repeater");
            state.put("facing",facing);
            state.put("delay",String.valueOf(gt/2));
        } else {
            if(call.args().isEmpty())throw new SyntaxError(call.span(),"RESOURCE 缺少资源名");
            Object base=eval(call.args().getFirst().value(),vars);
            if(base instanceof Struct block) {
                fields.put("id",block.fields().get("id"));
                if(block.fields().get("state") instanceof Map<?,?> values)
                    values.forEach((k,v)->state.put(k.toString(),v.toString()));
            } else fields.put("id",base);
            for(var arg:call.args().subList(1,call.args().size())) {
                String key=arg.name();
                if(key==null)throw new SyntaxError(arg.span(),"PROPERTY 属性需要名称");
                Object value=eval(arg.value(),vars);
                if(key.equals("state") && value instanceof Map<?,?> values) {
                    for(var e:values.entrySet())if(state.putIfAbsent(e.getKey().toString(),String.valueOf(e.getValue()))!=null)
                        throw new SyntaxError(arg.span(),"PROPERTY 重复属性 "+e.getKey());
                } else if(name.equals("blockEntity")) {
                    if(key.equals("nbt") && value instanceof Map<?,?> values)values.forEach((k,v)->data.put(k.toString(),v));
                    else if(data.putIfAbsent(key,value)!=null)throw new SyntaxError(arg.span(),"PROPERTY 重复配置 "+key);
                } else if(state.putIfAbsent(key,String.valueOf(value))!=null)
                    throw new SyntaxError(arg.span(),"PROPERTY 重复属性 "+key);
            }
        }
        fields.put("state",Collections.unmodifiableMap(state));
        if(name.equals("blockEntity"))fields.put("nbt",Collections.unmodifiableMap(data));
        return new Struct(switch(name) {
            case "fluid" -> "Fluid"; case "blockEntity" -> "BlockEntity"; default -> "BlockState";
        },fields);
    }

    private Object slice(Object source,List<?> result) {
        var args=typeArgs(typeOf(source));
        if (args.isEmpty()) return sequence(result,false);
        return ValueShapes.typed(result,"List<"+args.getFirst()+">");
    }

    private Object call(Call call, Map<String,Object> vars) {
        Expr callee = call.callee();
        List<String> types = List.of();
        if (callee instanceof Generic generic) {
            types=generic.types();
            callee=generic.target();
        }
        String name = path(callee);
        boolean local = vars.containsKey(root(name));
        Object user = vars.containsKey(name) ? vars.get(name) : local ? null : visible.get(name);
        if (!(callee instanceof Name || callee instanceof Member)) user=eval(callee,vars);
        if (user!=null) {
            boolean readonly=user instanceof ReadOnly;
            Decl decl=readonly ? ((ReadOnly)user).declaration() : user instanceof Decl d ? d : null;
            if (decl==null) throw invalid("不可调用的值",name);
            if (hooks.constructor!=null && BODY_KINDS.contains(decl.kind()))
                return hooks.constructor.create(decl,call,vars,readonly);
            List<Object> generics=callArguments(decl,call,types,vars);
            Map<String,Actual> actuals=arrange(decl,call.args(),vars);
            Eval source=owner(decl);
            return (decl.kind().equals("fn") ? source.pure() : source).invoke(decl,actuals,generics,call.span(),call);
        }

        List<Object> args = new ArrayList<>();
        String builtinName = local ? null : ModuleScope.builtin(visible,name);
        if (builtinName!=null) name=builtinName;
        else if (callee instanceof Member member) {
            Object receiver=eval(member.target(),vars);
            if (receiver instanceof Struct s && s.fields.containsKey(member.name())) {
                Object field=s.fields.get(member.name());
                Decl d=field instanceof ReadOnly ro ? ro.declaration() : field instanceof Decl body ? body : null;
                if (d!=null && hooks.constructor!=null && BODY_KINDS.contains(d.kind()))
                    return hooks.constructor.create(d,call,vars,field instanceof ReadOnly);
                throw invalid("不可调用的字段",member.name());
            }
            args.add(receiver);
            name=member.name();
        }
        if (name.equals("array") && args.isEmpty()) {
            if (!types.isEmpty()) throw invalid("unexpected type arguments for array",types);
            return array(call,vars);
        }
        if (args.isEmpty() && Set.of("block","blockState","blockEntity","repeater","fluid").contains(name))
            return physicalValue(call,name,vars);
        if (name.equals("stack") && args.isEmpty()) {
            if (call.args().size()<2)throw new SyntaxError(call.span(),"SLOT stack 需要物品和数量");
            var fields=new LinkedHashMap<String,Object>();
            fields.put("id",eval(call.args().getFirst().value(),vars));
            var count=call.args().get(1);
            if(count.name()!=null && !count.name().equals("count"))
                throw new SyntaxError(count.span(),"SLOT 第二个实参应为 count");
            fields.put("count",integer(eval(count.value(),vars)));
            var components=new LinkedHashMap<String,Object>();
            for(var arg:call.args().subList(2,call.args().size())) {
                if(arg.name()==null)throw new SyntaxError(arg.span(),"COMPONENT 物品组件需要名称");
                String key=arg.name().contains(":")?arg.name():"minecraft:"+arg.name();
                if(components.containsKey(key))throw new SyntaxError(arg.span(),"COMPONENT 重复组件 "+key);
                components.put(key,eval(arg.value(),vars));
            }
            fields.put("components",Collections.unmodifiableMap(components));
            return new Struct("ItemStack",fields);
        }
        if (Set.of("Pos","Size","Point","Vec").contains(name)) args.addAll(coordinates(call.args(),vars));
        else for (Arg arg : call.args()) {
            if (arg.name()!=null) throw new SyntaxError(arg.span(),"Unexpected named argument "+arg.name()+" for "+name);
            args.add(arg.value() instanceof Lambda l ? l : eval(arg.value(),vars));
        }
        if (name.equals("tryAs") && types.size()==1 && args.size()==1) {
            String target=resolveType(types.getFirst(),vars);
            String result="Result<"+target+",String>";
            try { return new Variant("Ok",List.of(convert(args.getFirst(),target,true)),result); }
            catch (IllegalArgumentException e) { return new Variant("Err",List.of(e.getMessage()),result); }
        }
        if (args.size()==1 && (types.size()==1 && name.equals("Bits") ||
                types.isEmpty() && name.matches("U?Int(8|16|32|64)?|BigInt|Float(32|64)?")))
            return convert(args.getFirst(),resolveType(TypeText.compose(name,types),vars),true);
        if (!types.isEmpty() && Set.of("List","Map","Set").contains(name))
            return check(builtin(name,args),TypeText.compose(name,types),vars);
        if (!types.isEmpty()) throw invalid("unexpected type arguments for "+name,types);
        if (args.size()==2 && args.getFirst() instanceof Region r) {
            Object other = args.getLast();
            if (name.equals("contains")) return r.contains(pos(other));
            Region result = switch (name) {
                case "union" -> r.union(region(other));
                case "intersect", "intersection" -> r.intersect(region(other));
                case "subtract", "difference" -> r.subtract(region(other));
                case "inflate" -> r.inflate(integer(other));
                case "translate" -> r.translate(other instanceof Vec v ? v.offset() : pos(other));
                default -> throw invalid("unknown region method",name);
            };
            return derived(result,r,other);
        }
        if (name.equals("box")) {
            if (args.size()!=2) throw invalid("box expects two corners",args);
            return Region.box(pos(args.getFirst()),pos(args.getLast()));
        }
        if (name.equals("at") && args.size()==2) return at(args.getFirst(),args.getLast(),call.span());
        if (Set.of("map","filter","fold").contains(name) && !args.isEmpty()) {
            Object callback=args.getLast();
            int count=name.equals("fold") ? 2 : 1;
            if (callback instanceof Lambda l) validateLambda(l,count);
            else if (!(callback instanceof Decl f && f.kind().equals("fn"))) throw invalid("需要纯函数或 lambda",name);
            List<String> shapes=callbackShapes(call,callback,args,vars);
            String operation=name;
            int[] index={0};
            Object function=switch (name) {
                case "map" -> (Function<Object,Object>)v -> apply(callback,List.of(v),shapes,vars,call,operation,index[0]++);
                case "filter" -> (Predicate<Object>)v -> bool(apply(callback,List.of(v),shapes,vars,call,operation,index[0]++));
                default -> (BiFunction<Object,Object,Object>)(a,b) -> apply(callback,List.of(a,b),shapes,vars,call,operation,index[0]++);
            };
            args.set(args.size()-1,function);
        }
        if (args.stream().anyMatch(Lambda.class::isInstance)) throw invalid("该操作不接受 lambda",name);
        return switch (name) {
            case "Pos" -> pos(args);
            case "Size" -> size(args);
            case "Point" -> point(args);
            case "Vec" -> vector(args);
            case "list","List" -> sequence(args,false);
            case "slice" -> {
                Object sliced=builtin(name,args);
                yield sliced instanceof List<?> items ? slice(args.getFirst(),items) : sliced;
            }
            case "union","intersection","difference" -> {
                Object combined=builtin(name,args);
                String merged=ValueShapes.common(typeOf(args.getFirst()),typeOf(args.getLast()));
                yield ValueShapes.complete(merged) ? convert(combined,merged,false) : ValueShapes.typed(combined,merged);
            }
            case "filter","keys" -> slice(args.getFirst(),(List<?>)builtin(name,args));
            case "values" -> {
                List<?> items=(List<?>)builtin(name,args);
                String element=typeArgs(typeOf(args.getFirst())).getLast();
                yield ValueShapes.typed(items,"List<"+element+">");
            }
            case "map" -> sequence((List<?>)builtin(name,args),false);
            case "addCarry" -> ValueShapes.tuple((List<?>)builtin(name,args));
            case "append","insert","remove","put" -> {
                Object changed=builtin(name,args);
                String original=typeOf(args.getFirst());
                if (base(original).equals("Array")) throw invalid("Array 长度固定",name);
                if (ValueShapes.complete(original)) yield check(changed,original);
                yield changed instanceof List<?> list ? sequence(list,false) : changed;
            }
            default -> builtin(name,args);
        };
    }

    private Object array(Call call, Map<String,Object> vars) {
        if (call.args().size()!=2 || call.args().stream().anyMatch(a -> a.name()!=null))
            throw new SyntaxError(call.span(),"array 需要长度与逐项构造式");
        int length=integer(eval(call.args().getFirst().value(),vars));
        if (length<0) throw invalid("array size",length);
        Expr element=call.args().getLast().value();
        if (element instanceof Lambda l) validateLambda(l,1);
        var result=new ArrayList<>();
        for (long i=0;i<length;i++) {
            if (element instanceof Lambda l) result.add(apply(l,List.of(i),List.of(),vars,call,"array",(int)i));
            else {
                result.add(eval(element,vars));
                if (hooks.reads!=null) hooks.reads.element(call,(int)i,element);
            }
        }
        return sequence(result,true);
    }

    private static void validateLambda(Lambda l, int count) {
        if (l.names().size()!=count || new LinkedHashSet<>(l.names()).size()!=count)
            throw new SyntaxError(l.span(),"此处 lambda 需要 "+count+" 个不同的参数");
    }

    private List<String> callbackShapes(Call call,Object callback,List<Object> args,Map<String,Object> vars) {
        if (!(callback instanceof Decl f) || f.generics().isEmpty()) return List.of();
        var signature=ModuleScope.call(visible,call);
        var types=signature==null ? List.<String>of() : signature.params();
        String source=types.isEmpty() || types.getFirst()==null ? typeOf(args.getFirst()) : resolveType(types.getFirst(),vars);
        var parts=typeArgs(source);
        var shapes=new ArrayList<String>();
        if (args.size()==3) { // fold passes the accumulator before the item
            shapes.add(types.size()>1 && types.get(1)!=null ? resolveType(types.get(1),vars) : null);
        }
        shapes.add(parts.isEmpty() || !ValueShapes.complete(parts.getFirst()) ? null : parts.getFirst());
        return shapes;
    }

    private Object apply(Object callback, List<Object> args, List<String> shapes, Map<String,Object> vars,
                         Call call, String operation, int index) {
        if (hooks.reads!=null) hooks.reads.iteration(call,operation,index);
        if (callback instanceof Decl f) return pure().invoke(f,args,shapes,call.span());
        Lambda l=(Lambda)callback;
        var scope=new LinkedHashMap<>(vars);
        if (hooks.reads!=null) for (String name:vars.keySet()) hooks.reads.copy(vars,scope,name);
        for (int i=0;i<args.size();i++) {
            String name=l.names().get(i);
            scope.put(name,args.get(i));
            if (hooks.reads!=null) hooks.reads.bind(scope,name,null);
        }
        try {
            Object result=eval(l.body(),scope);
            if (hooks.reads!=null) hooks.reads.yielded(l.body(),result);
            return result;
        } finally {
            if (hooks.reads!=null) hooks.reads.leave(scope);
        }
    }

    private static Region region(Object value) {
        if (value instanceof Region r) return r;
        throw invalid("expected Region",value);
    }

    private List<Object> coordinates(List<Arg> args, Map<String,Object> vars) {
        String[] keys = {"x","y","z"};
        var xyz = new LinkedHashMap<String,Object>();
        if (args.size()!=3) throw invalid("expected three coordinates",args.size());
        for (int i=0; i<3; i++) {
            Arg arg = args.get(i);
            String key = arg.name() == null ? keys[i] : arg.name();
            if (!List.of(keys).contains(key) || xyz.putIfAbsent(key,eval(arg.value(),vars)) != null)
                throw new SyntaxError(arg.span(),"Invalid or duplicate coordinate "+key);
        }
        return List.of(xyz.get("x"),xyz.get("y"),xyz.get("z"));
    }

    private static final Set<String> BODY_KINDS=Set.of("component","machine","structure","redstone","environment");

    public Map<String,Object> bind(Decl decl, List<Arg> args, Map<String,Object> caller) {
        return bind(decl,args,caller,List.of());
    }

    public Map<String,Object> bind(Decl decl, List<Arg> args, Map<String,Object> caller, List<String> typeArgs) {
        return bind(decl,args,caller,typeArgs,decl.span(),null);
    }

    public Map<String,Object> bind(Decl decl, List<Arg> args, Map<String,Object> caller, List<String> typeArgs,
                                   Span site, Map<String,Span> origins) {
        List<Object> types=explicit(decl,typeArgs,caller,site);
        Map<String,Actual> actuals=arrange(decl,args,caller);
        return owner(decl).bindValues(decl,actuals,types,site,origins);
    }

    private record Actual(Object value, Span span,String declaredType,Expr expression) {}
    private Map<String,Actual> arrange(Decl decl, List<Arg> args, Map<String,Object> caller) {
        var result = new LinkedHashMap<String,Actual>();
        boolean named=false;
        for (int i=0;i<args.size();i++) {
            Arg arg = args.get(i);
            if (arg.name()!=null) named=true;
            else if (named) throw new SyntaxError(arg.span(),"位置实参必须排在具名实参之前");
            if (arg.name()==null && i>=decl.params().size()) throw new SyntaxError(arg.span(),"Too many arguments to "+decl.name());
            String name = arg.name()==null ? decl.params().get(i).name() : arg.name();
            if (decl.params().stream().noneMatch(p -> p.name().equals(name)))
                throw new SyntaxError(arg.span(),"Unknown parameter "+decl.name()+"."+name);
            if (result.containsKey(name)) throw new SyntaxError(arg.span(),"Duplicate argument "+decl.name()+"."+name);
            result.put(name,new Actual(eval(arg.value(),caller),arg.value().span(),null,arg.value()));
        }
        return result;
    }

    private List<Object> callArguments(Decl decl, Call call, List<String> types, Map<String,Object> caller) {
        if (!types.isEmpty()) return explicit(decl,types,caller,call.span());
        var checked=ModuleScope.call(visible,call);
        if (checked==null || checked.types().size()!=decl.generics().size()) return List.of();
        // A host String can carry a Dir or a resource, and a Long may have a declared subrange.
        // Keep those source types. Length slots still come from the evaluated argument shapes.
        var arguments=new ArrayList<>();
        for (int i=0;i<checked.types().size();i++) {
            String type=checked.types().get(i);
            arguments.add(type!=null && decl.generics().get(i).type()==null ?
                    new TypeRef(resolveType(type,caller)) : null);
        }
        return arguments;
    }

    private List<Object> explicit(Decl decl, List<String> types, Map<String,Object> caller, Span site) {
        if (types.isEmpty()) return List.of();
        if (types.size()!=decl.generics().size()) throw new SyntaxError(site,
                decl.name()+" 要求完整的 "+decl.generics().size()+" 个泛型实参，得到 "+types.size()+" 个");
        var values=new LinkedHashMap<String,Object>();
        Eval source=owner(decl);
        for (int i=0;i<types.size();i++) {
            String arg=types.get(i);
            Param parameter=decl.generics().get(i);
            try {
                Object value=parameter.type()==null ? new TypeRef(resolveType(arg,caller)) :
                        source.check(constant(arg,caller),parameter.type(),values);
                if (values.putIfAbsent(parameter.name(),value)!=null) throw invalid("重复的泛型形参",parameter.name());
            } catch (IllegalArgumentException | UnsupportedOperationException ex) {
                throw new SyntaxError(site,"泛型参数 "+parameter.name()+" 不符合约束，"+ex.getMessage());
            }
        }
        return List.copyOf(values.values());
    }

    private Map<String,Object> bindValues(Decl decl, Map<String,Actual> args, List<Object> types, Span site,
                                          Map<String,Span> origins) {
        var result=generics(decl,args,types,site);
        for (Param p : decl.params()) {
            Actual actual = args.get(p.name());
            if (actual == null && p.defaultValue()==null) throw new SyntaxError(site,"Missing argument "+decl.name()+"."+p.name());
            Object value = actual == null ? eval(p.defaultValue(),result) : actual.value;
            Span source=actual==null ? p.defaultValue().span() : actual.span;
            value=checkedSlot(value,p.type(),result,actual==null?p.defaultValue():actual.expression,source,
                    decl.name()+"."+p.name()+" expected "+p.type());
            if (result.putIfAbsent(p.name(),value)!=null) throw new SyntaxError(p.span(),"Duplicate parameter "+p.name());
            if (hooks.reads!=null && (decl.kind().equals("fn") || decl.kind().equals("record")))
                hooks.reads.bind(result,p.name(),actual==null?p.defaultValue():actual.expression);
            if (origins!=null) origins.put(p.name(),source);
        }
        return result;
    }

    private LinkedHashMap<String,Object> generics(Decl decl, Map<String,Actual> args, List<Object> types, Span site) {
        var result=new LinkedHashMap<String,Object>();
        if (decl.generics().isEmpty()) return result;
        var inferred=new LinkedHashMap<String,Object>();
        if (types.isEmpty() || types.stream().anyMatch(java.util.Objects::isNull)) {
            var known=new LinkedHashMap<String,String>();
            for (int i=0;i<types.size();i++) if (types.get(i)!=null)
                known.put(decl.generics().get(i).name(),spelling(types.get(i)));
            var deferred=new LinkedHashMap<String,Object>();
            for (Param p : decl.params()) {
                Actual actual=args.get(p.name());
                if (actual==null || p.type()==null) continue;
                String shape=actual.declaredType!=null ? actual.declaredType : typeOf(actual.value);
                String formal=known.isEmpty() ? p.type() : TypeText.substitute(p.type(),known::get);
                infer(decl,formal,shape,inferred,actual.span,new LinkedHashSet<>());
                if ((base(shape).equals("Array") || base(shape).equals("List")) &&
                        !ValueShapes.complete(shape) && !shape.contains("?"))
                    infer(decl,formal,ValueShapes.defaults(shape),deferred,actual.span,new LinkedHashSet<>());
            }
            deferred.forEach(inferred::putIfAbsent);
        }
        for (int i=0;i<decl.generics().size();i++) {
            Param g=decl.generics().get(i);
            boolean implicit=types.isEmpty() || types.get(i)==null;
            Object value=implicit ? inferred.get(g.name()) : types.get(i);
            if (value==null) throw new SyntaxError(site,"无法从直接位置确定 "+decl.name()+"."+g.name()+"，请给出完整泛型实参");
            try {
                if (implicit && g.type()!=null) value=check(value,g.type(),result);
            } catch (IllegalArgumentException | UnsupportedOperationException ex) {
                throw new SyntaxError(site,"泛型参数 "+g.name()+" 不符合约束，"+ex.getMessage());
            }
            if (result.putIfAbsent(g.name(),value)!=null) throw new SyntaxError(g.span(),"Duplicate parameter "+g.name());
        }
        return result;
    }

    private void infer(Decl decl, String formal, String actual, Map<String,Object> found, Span site, Set<Decl> aliases) {
        formal=TypeText.writable(formal);
        for (Param g : decl.generics()) {
            if (!g.name().equals(formal)) continue;
            if (!ValueShapes.complete(actual)) return;
            Object candidate=g.type()==null ? new TypeRef(actual) : Values.bind(constant(actual,Map.of()));
            Object previous=found.putIfAbsent(g.name(),candidate);
            if (previous!=null && !previous.equals(candidate))
                throw new SyntaxError(site,"泛型参数 "+g.name()+" 同时匹配 "+spelling(previous)+" 与 "+spelling(candidate));
            return;
        }
        Decl d=ModuleScope.declaration(visible,base(formal));
        var parameters=typeArgs(formal);
        if (d!=null && d.kind().equals("type")) {
            if (!aliases.add(d)) throw new SyntaxError(site,"类型别名成环 "+d.name());
            if (parameters.size()!=d.generics().size()) throw new SyntaxError(site,"类型实参数量不符 "+d.name());
            var names=new LinkedHashMap<String,String>();
            for (int i=0;i<parameters.size();i++) names.put(d.generics().get(i).name(),parameters.get(i));
            owner(d).infer(decl,TypeText.substitute(d.returnType(),names::get),actual,found,site,aliases);
            aliases.remove(d);
            return;
        }
        String expected=d==null ? base(formal) : ModuleScope.identity(visible,d);
        if (expected.equals("Bits") && actual.equals("Bit")) actual="Bits<1>";
        if (!(expected.equals(base(actual)) || expected.equals("List") && base(actual).equals("Array"))) return;
        List<String> concrete=typeArgs(actual);
        for (int i=0;i<Math.min(parameters.size(),concrete.size());i++)
            infer(decl,parameters.get(i),concrete.get(i),found,site,aliases);
    }

    public static String typeOf(Object value) { return ValueShapes.of(value); }

    private Object invoke(Decl decl, List<Object> args, List<String> shapes, Span site) {
        if (args.size()>decl.params().size()) throw new SyntaxError(site,"Too many arguments for "+decl.name());
        var entries = new LinkedHashMap<String,Actual>();
        for (int i=0;i<args.size();i++) entries.put(decl.params().get(i).name(),
                new Actual(args.get(i),site,shapes.isEmpty()?null:shapes.get(i),null));
        return owner(decl).invoke(decl,entries,List.of(),site,null);
    }

    private Object invoke(Decl decl, Map<String,Actual> args, List<Object> types, Span site, Call call) {
        if (!decl.kind().equals("fn") && !decl.kind().equals("record"))
            throw new SyntaxError(site,"Expected a pure function or record, got "+decl.kind()+" "+decl.name());
        if (active.contains(decl))
            throw new SyntaxError(site,"Recursive call: "+String.join(" -> ",active.stream().map(Decl::name).toList())+" -> "+decl.name());
        active.addLast(decl);
        Map<String,Object> locals=null;
        try {
            locals = bindValues(decl,args,types,site,null);
            if (decl.kind().equals("record")) {
                var fields = new LinkedHashMap<String,Object>();
                for (Param param : decl.params()) fields.put(param.name(),locals.get(param.name()));
                if (hooks.reads!=null && call!=null) hooks.reads.result(call,locals,null);
                return new Struct(concreteName(decl,locals),fields);
            }
            String resultType = resolveType(decl.returnType(),locals);
            var value = execute(decl.body(),locals,new LinkedHashMap<>(),resultType,new LinkedHashSet<>(locals.keySet()))
                    .orElseThrow(() -> new SyntaxError(decl.span(),"Missing return in "+decl.name()));
            if (hooks.reads!=null) {
                if (call!=null) hooks.reads.result(call,locals,value.expression);
                else hooks.reads.yielded(value.expression,value.value);
            }
            return value.value;
        } finally {
            if (hooks.reads!=null && locals!=null) hooks.reads.leave(locals);
            active.removeLast();
        }
    }

    private record Returned(Expr expression,Object value) {}

    private Optional<Returned> execute(List<Stmt> statements, Map<String,Object> vars, Map<String,String> mutable,
                                     String type, Set<String> locals) {
        for (Stmt stmt : statements) {
            try {
                switch (stmt) {
                    case Return r -> { return Optional.of(new Returned(r.value(),convert(eval(r.value(),vars),type,false))); }
                    case Binding b when Set.of("let","const","var").contains(b.kind()) -> {
                        if (!locals.add(b.name())) throw invalid("duplicate binding",b.name());
                        String assigned = b.type()==null ? null : resolveType(b.type(),vars);
                        Object value = eval(b.value(),vars);
                        value=assigned==null ? defaultValue(value) : convert(value,assigned,false);
                        vars.put(b.name(),value);
                        if (hooks.reads!=null) hooks.reads.bind(vars,b.name(),b.value());
                        mutable.remove(b.name());
                        if (b.kind().equals("var")) mutable.put(b.name(),assigned==null ? typeOf(value) : assigned);
                    }
                    case Assign a -> {
                        assign(a,vars,mutable);
                        if (hooks.reads!=null) hooks.reads.write(vars,a);
                    }
                    case If i -> {
                        var branch = bool(eval(i.condition(),vars)) ? i.thenBody() : i.elseBody();
                        var result = nested(branch,vars,mutable,type,null,null,0);
                        if (result.isPresent()) return result;
                    }
                    case For loop -> {
                        Object seq = eval(loop.iterable(),vars);
                        if (seq instanceof Map<?,?> map) seq = map.keySet();
                        if (!(seq instanceof Iterable<?> items)) throw invalid("expected a finite collection",seq);
                        int ordinal=0;
                        for (Object item : items) {
                            var result = nested(loop.body(),vars,mutable,type,loop,item,ordinal++);
                            if (result.isPresent()) return result;
                        }
                    }
                    case Block b when b.kind().equals("generate") -> {
                        var result = nested(b.body(),vars,mutable,type,null,null,0);
                        if (result.isPresent()) return result;
                    }
                    default -> throw new SyntaxError(stmt.span(),"Only pure operations are allowed in a function");
                }
            } catch (SyntaxError err) {
                throw err;
            } catch (IllegalArgumentException | UnsupportedOperationException err) {
                throw new SyntaxError(stmt.span(),err.getMessage());
            }
        }
        return Optional.empty();
    }

    private Optional<Returned> nested(List<Stmt> body, Map<String,Object> parent, Map<String,String> mutable,
                                    String type, For loop, Object item, int ordinal) {
        var scope = new LinkedHashMap<>(parent);
        var writable = new LinkedHashMap<>(mutable);
        var locals = new LinkedHashSet<String>();
        if (loop!=null) {
            scope.put(loop.name(),item);
            writable.remove(loop.name());
            locals.add(loop.name());
            if (hooks.reads!=null) hooks.reads.loop(scope,loop,ordinal);
        }
        if (hooks.reads!=null) for (var name:parent.keySet())
            if (loop==null || !name.equals(loop.name())) hooks.reads.copy(parent,scope,name);
        try {
            for (Stmt stmt : body) {
                if (stmt instanceof Binding b && mutable.containsKey(b.name()) && !locals.contains(b.name()))
                    copyBinding(scope,parent,b.name());
                var result = execute(List.of(stmt),scope,writable,type,locals);
                if (result.isPresent()) return result;
            }
            for (String key : mutable.keySet()) if (!locals.contains(key)) copyBinding(scope,parent,key);
            return Optional.empty();
        } finally {
            if (hooks.reads!=null) hooks.reads.leave(scope);
        }
    }

    private void copyBinding(Map<String,Object> from,Map<String,Object> to,String name) {
        to.put(name,from.get(name));
        if (hooks.reads!=null) hooks.reads.copy(from,to,name);
    }

    public static String substitute(String type, Map<String,Object> vars) {
        return TypeText.substitute(type,key -> {
            Object value=vars.get(key);
            if (value instanceof TypeRef || value instanceof Number || value instanceof Values.Quantity ||
                    value instanceof Boolean) return spelling(value);
            return null;
        });
    }

    public static String base(String type) { return TypeText.base(type); }
    public static List<String> typeArgs(String type) { return TypeText.args(type); }

    /** Keep generic type arguments distinct from ordinary string values in stage archives. */
    public static boolean isTypeReference(Object value) { return value instanceof TypeRef; }
    public static Object typeReference(String name) { return new TypeRef(name); }

    public static String spelling(Object value) {
        if (value instanceof TypeRef ref) return ref.name();
        if (value instanceof Values.Quantity q) {
            String amount=q.numerator().toString();
            String unit=switch (typeOf(q)) {
                case "Duration" -> "gt";
                case "WallDuration" -> "*wall.s";
                case "Length" -> "*unit.block";
                case "Angle" -> "*unit.deg";
                case "Frequency" -> "*unit.hz";
                case "ItemCount" -> "*unit.item";
                default -> throw invalid("不能用作类型实参的量纲",q);
            };
            if (unit.equals("*unit.hz")) amount=q.numerator().multiply(BigInteger.valueOf(20)).toString();
            String text=amount+unit;
            return q.denominator().equals(BigInteger.ONE) ? text : "("+text+"/"+q.denominator()+")";
        }
        return value.toString();
    }

    private Object constant(String expression, Map<String,Object> vars) {
        if (vars.containsKey(expression)) return vars.get(expression);
        return pure().eval(Parser.parseExpression(file,expression),vars);
    }

    private String concreteName(Decl decl, Map<String,Object> locals) {
        List<String> args=decl.generics().stream().map(g -> spelling(locals.get(g.name()))).toList();
        return TypeText.compose(ModuleScope.identity(visible,decl),args);
    }

    private static int rangeStart(String type) {
        if (!type.endsWith("]")) return -1;
        int depth=0;
        for (int i=type.length()-1;i>=0;i--) {
            if (type.charAt(i)==']') depth++;
            else if (type.charAt(i)=='[' && --depth==0) return i;
        }
        throw invalid("缺少范围起点",type);
    }

    public String resolveType(String type, Map<String,Object> vars) {
        if (type.startsWith("readonly ")) return "readonly "+TypeText.writable(resolveType(type.substring(9),vars));
        if (vars.get(type) instanceof TypeRef t) return t.name;
        int range=rangeStart(type);
        if (range>=0) {
            String bound=type.substring(range+1,type.length()-1);
            int split=bound.indexOf("..");
            if (split<0) throw invalid("expected range",bound);
            String lo=spelling(constant(bound.substring(0,split),vars));
            String hi=bound.substring(split+2);
            if (!hi.isEmpty()) hi=hi.charAt(0)+spelling(constant(hi.substring(1),vars));
            return resolveType(type.substring(0,range),vars)+"["+lo+".."+hi+"]";
        }
        String name=base(type);
        List<String> arguments=typeArgs(type);
        Decl d=ModuleScope.declaration(visible,name);
        if (d!=null) {
            if (d.kind().equals("type")) {
                if (active.contains(d)) throw new SyntaxError(d.span(),"类型别名成环 "+
                        String.join(" -> ",active.stream().map(Decl::name).toList())+" -> "+d.name());
                List<Object> types=explicit(d,arguments,vars,d.span());
                active.addLast(d);
                try {
                    Eval source=owner(d);
                    Map<String,Object> locals=source.generics(d,Map.of(),types,d.span());
                    return source.resolveType(d.returnType(),locals);
                } finally { active.removeLast(); }
            }
            if (d.kind().equals("record") || d.kind().equals("enum")) {
                List<Object> types=explicit(d,arguments,vars,d.span());
                return concreteName(d,owner(d).generics(d,Map.of(),types,d.span()));
            }
            if (!BODY_KINDS.contains(d.kind())) throw invalid("不是类型",name);
            var bound=publicArguments(d,arguments,vars);
            return TypeText.compose(ModuleScope.identity(visible,d),bound.values().stream().map(Eval::spelling).toList());
        }
        if (arguments.isEmpty()) return switch (name) {
            case "Int64" -> "Int";
            case "Float64" -> "Float";
            case "Power" -> "Int[0..=15]";
            case "PositiveInt" -> "Int[1..]";
            default -> name;
        };
        var resolved=new ArrayList<String>();
        for (int i=0;i<arguments.size();i++) {
            String arg=arguments.get(i);
            boolean number=name.equals("Bits") || name.equals("Bus") || name.equals("Array") && i==1;
            if (number) resolved.add(spelling(constant(arg,vars)));
            else resolved.add(resolveType(arg,vars));
        }
        return TypeText.compose(name,resolved);
    }

    private Map<String,Object> publicArguments(Decl d, List<String> arguments, Map<String,Object> caller) {
        if (arguments.isEmpty()) return Map.of();
        List<String> names=PublicParameters.of(d,scopeFor);
        if (names.size()!=arguments.size()) throw invalid("公开类型参数数量不符",d.name(),names,arguments);
        var bound=new LinkedHashMap<String,Object>();
        for (int i=0;i<names.size();i++) {
            String name=names.get(i), arg=arguments.get(i);
            boolean type=d.generics().stream().anyMatch(p -> p.name().equals(name) && p.type()==null);
            bound.put(name,type ? new TypeRef(resolveType(arg,caller)) : Values.bind(constant(arg,caller)));
        }
        return bound;
    }

    public Object check(Object value, String type) { return check(value,type,Map.of()); }
    public Object check(Object value, String type, Map<String,Object> vars) {
        return convert(value,resolveType(type,vars),false);
    }

    private Object defaultValue(Object value) {
        if (value instanceof List<?> || value instanceof Map<?,?> || value instanceof Set<?> || value instanceof Variant)
            return convert(value,ValueShapes.defaults(typeOf(value)),false);
        return Values.bind(value);
    }

    public Object binding(Binding binding, Map<String,Object> vars) {
        Object value=eval(binding.value(),vars);
        return checkedSlot(value,binding.type(),vars,binding.value(),binding.value().span(),binding.name());
    }

    /** A symbolic word width may only become known here. Locate the failing item without re-evaluating it. */
    private Object checkedSlot(Object value,String type,Map<String,Object> vars,Expr expression,Span source,String label) {
        String resolved=null;
        try {
            if (type==null) return defaultValue(value);
            resolved=resolveType(type,vars);
            return convert(value,resolved,false);
        } catch (IllegalArgumentException | UnsupportedOperationException e) {
            if (Semantics.isV4() && resolved!=null && base(resolved).equals("Array")
                    && expression instanceof ArrayLiteral literal && value instanceof List<?> rows) {
                var args=typeArgs(resolved);
                if (args.size()==2 && Set.of("Bit","Bits").contains(base(args.getFirst()))) {
                    if (!args.getLast().equals(String.valueOf(rows.size())))
                        throw new SyntaxError(source,"WORD_LENGTH "+label+" 需要 "+resolved+"，实际 "+rows.size()+" 字");
                    for (int i=0;i<rows.size();i++) {
                        try { convert(rows.get(i),args.getFirst(),false); }
                        catch (IllegalArgumentException invalid) {
                            throw new SyntaxError(literal.items().get(i).span(),"WORD_INIT "+label+" 第 "+i+
                                    " 号字需要 "+args.getFirst()+"，"+invalid.getMessage());
                        }
                    }
                }
            }
            throw new SyntaxError(source,label+": "+e.getMessage());
        }
    }

    public void assign(Assign assignment, Map<String,Object> vars, Map<String,String> mutable) {
        ValuePath.assign(this,assignment,vars,mutable);
    }

    public String fieldType(Struct record, String field) {
        Decl d=ModuleScope.declaration(visible,base(record.type()));
        if (d==null || !d.kind().equals("record")) throw invalid("不能解析记录",record.type());
        Eval source=owner(d);
        Param p=d.params().stream().filter(f -> f.name().equals(field)).findFirst()
                .orElseThrow(() -> invalid("记录没有该字段",d.name(),field));
        var types=explicit(d,typeArgs(record.type()),Map.of(),p.span());
        var locals=source.generics(d,Map.of(),types,p.span());
        locals.putAll(record.fields());
        return source.resolveType(p.type(),locals);
    }

    Struct inputRecord(Decl declaration,String type,Map<String,Object> supplied) {
        var arguments=explicit(declaration,typeArgs(type),Map.of(),declaration.span());
        Eval source=owner(declaration);
        var locals=source.generics(declaration,Map.of(),arguments,declaration.span());
        var fields=new LinkedHashMap<String,Object>();
        for (Param p:declaration.params()) {
            String field=declaration.name()+"."+p.name();
            if (!supplied.containsKey(p.name())) throw new IllegalArgumentException("缺少记录字段 "+field);
            try {
                Object value=source.check(supplied.get(p.name()),p.type(),locals);
                fields.put(p.name(),value);
                locals.put(p.name(),value);
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException(field+" "+ex.getMessage(),ex);
            }
        }
        for (String key:supplied.keySet()) if (!fields.containsKey(key))
            throw new IllegalArgumentException("未知记录字段 "+declaration.name()+"."+key);
        return new Struct(type,fields);
    }

    private Object convert(Object value, String type, boolean explicit) {
        if (type.startsWith("readonly ")) return ValueShapes.readonly(convert(value,type.substring(9),explicit),hooks.readonly);
        int range=rangeStart(type);
        if (range>=0) {
            Object result=convert(value,type.substring(0,range),explicit);
            return checkedRange(result,type.substring(range+1,type.length()-1),s -> constant(s,Map.of()));
        }
        String name=base(type);
        Decl declared=ModuleScope.declaration(visible,name);
        if (value instanceof JsonInput input) value=input.materialize(this,type,declared);
        Aggregates.requireOrdered(value);
        if (declared!=null) {
            if (declared.kind().equals("record") && value instanceof Struct r && r.type.equals(type)) return r;
            if (declared.kind().equals("enum") && value instanceof Choice c && c.type.equals(type)) return c;
            throw invalid(type,value);
        }
        return switch (name) {
            case "Pos" -> pos(value);
            case "Size" -> size(value);
            case "Vec" -> vector(value);
            case "Point" -> point(value);
            case "Dir" -> {
                if (!(value instanceof String s)) throw invalid(type,value);
                yield Pos.dir(s).axis();
            }
            case "Region" -> region(value);
            case "Cell" -> {
                if (!(value instanceof Region area) || area.size()!=1) throw invalid(type,value);
                yield area;
            }
            case "ItemStack" -> {
                if (!(value instanceof Struct stack) || !stack.type().equals("ItemStack"))throw invalid(type,value);
                yield value;
            }
            case "Fluid","BlockEntity","BlockState" -> {
                if(value instanceof Struct typed && typed.type().equals(type))yield typed;
                if(type.equals("Fluid") && value instanceof String resource && resource.contains(":"))yield value;
                throw invalid(type,value);
            }
            case "Resource","Block","Dimension","Item","Entity","Biome" -> {
                if (!(value instanceof String resource) || !resource.contains(":")) throw invalid(type,value);
                yield resource;
            }
            case "Policy","Chunks","Auto","SamplePhase","EdgeKind","Mode","ContractProperty" -> {
                if (!(value instanceof String token)) throw invalid(type,value);
                yield token;
            }
            case "Range" -> {
                if (!(value instanceof Range) || !typeArgs(type).isEmpty() && !typeOf(value).equals(type))
                    throw invalid(type,value);
                yield value;
            }
            case "Quantity" -> {
                if (!(value instanceof Quantity) || !type.equals(typeOf(value))) throw invalid(type,value);
                yield value;
            }
            case "Instance" -> {
                if (!(value instanceof Handle h) || typeArgs(type).size()!=1)
                    throw invalid("需要已构造的 "+type,value instanceof Decl d ? d.name() :
                            value instanceof ReadOnly r ? r.declaration().name() : value);
                String expected=typeArgs(type).getFirst();
                String got=typeArgs(h.type()).getFirst();
                if (ModuleScope.declaration(visible,base(expected))!=h.declaration() ||
                        !typeArgs(expected).equals(typeArgs(got))) throw invalid("句柄类型不匹配 "+type,h.type());
                yield h;
            }
            case "Component", "Structure", "Redstone", "Machine", "Environment" -> {
                Decl d = value instanceof ReadOnly ref ? ref.declaration() : value instanceof Decl body ? body : null;
                if (d==null || !d.kind().equalsIgnoreCase(name))
                    throw invalid("需要体定义 "+type,d==null ? value : d.name());
                if (name.equals("Component") && !typeArgs(type).isEmpty()) contract(d,type);
                yield value;
            }
            default -> {
                try {
                    yield ValueTypes.convert(value,type,explicit,this::convert);
                } catch (UnsupportedOperationException unknown) {
                    throw new IllegalArgumentException("Unknown type or unresolved constant "+unknown.getMessage());
                }
            }
        };
    }

    private record PublicPort(Port port, boolean readonly) {}
    private static Map<String,PublicPort> ports(Decl body) {
        var ports=new LinkedHashMap<String,PublicPort>();
        for (Stmt statement : body.body()) {
            boolean readonly=statement instanceof Block b && b.kind().equals("readonly");
            if (readonly) statement=((Block)statement).body().getFirst();
            if (statement instanceof Port p) ports.put(p.name(),new PublicPort(p,readonly));
        }
        return ports;
    }

    private void contract(Decl actual, String type) {
        if (typeArgs(type).size()!=1) throw invalid("需要一个元件接口",type);
        String contract=typeArgs(type).getFirst();
        Decl api=ModuleScope.declaration(visible,base(contract));
        if (api==null || !api.kind().equals("component")) throw invalid("Unknown component interface",contract);
        if (actual==api) return;
        var arguments=publicArguments(api,typeArgs(contract),Map.of());
        var provided=ports(actual);
        for (PublicPort entry : ports(api).values()) {
            Port required=entry.port();
            PublicPort offered=provided.get(required.name());
            // The source checker resolves exposed child ports. Their physical contacts belong to expansion.
            if (offered==null && actual.body().stream().anyMatch(stmt ->
                    stmt instanceof Expose e && required.name().equals(e.alias()))) continue;
            if (offered==null || !offered.port().direction().equals(required.direction()) ||
                    offered.readonly() && !entry.readonly() && !required.direction().equals("output") ||
                    !owner(api).portType(api,required,arguments).equals(owner(actual).portType(actual,offered.port(),arguments)))
                throw invalid("缺少兼容端口 "+api.name()+"."+required.name(),actual.name());
            Port port=offered.port();
            if (required.face() instanceof Literal face && (!(port.face() instanceof Literal other) ||
                    !face.text().equals(other.text())))
                throw invalid("端口接触面不符 "+api.name()+"."+required.name(),actual.name());
            Pos fixed=owner(api).fixedContact(required.at(),arguments);
            if (fixed!=null && !fixed.equals(owner(actual).fixedContact(port.at(),arguments)))
                throw invalid("端口位置不符 "+api.name()+"."+required.name(),actual.name());
        }
    }

    /** Compare fixed local contacts without constructing either body or evaluating its defaults. */
    private Pos fixedContact(Expr at, Map<String,Object> arguments) {
        if (at instanceof Index index && path(index.target()).equals("self"))
            at=index.indices().size()==1 ? index.indices().getFirst() : new Tuple(index.indices(),index.span());
        if (at instanceof Call call && path(call.callee()).equals("self.at") && call.args().size()==1)
            at=call.args().getFirst().value();
        List<Expr> coords;
        if (at instanceof Tuple tuple) coords=tuple.items();
        else if (at instanceof Call call && path(call.callee()).equals("Pos"))
            coords=call.args().stream().map(Arg::value).toList();
        else return null;
        if (coords.size()!=3 || !coords.stream().allMatch(c -> fixedCoordinate(c,arguments))) return null;
        return pos(pure().eval(at,arguments));
    }

    private static boolean fixedCoordinate(Expr e, Map<String,Object> arguments) {
        return switch (e) {
            case Literal l -> l.kind().equals("int");
            case Name n -> arguments.containsKey(n.name());
            case Unary u -> fixedCoordinate(u.value(),arguments);
            case Binary b -> !Set.of("..=","..<","step").contains(b.op()) && b.right()!=null &&
                    fixedCoordinate(b.left(),arguments) && fixedCoordinate(b.right(),arguments);
            default -> false;
        };
    }

    private String portType(Decl body, Port port, Map<String,Object> arguments) {
        // Unspecialized component definitions still carry symbolic widths. Do not run their defaults here.
        var open=new LinkedHashSet<>(PublicParameters.of(body,scopeFor));
        open.removeAll(arguments.keySet());
        if (!open.isEmpty() && Lexer.lex(port.span().file(),port.type()).stream().anyMatch(t -> open.contains(t.text())))
            return substitute(port.type(),arguments);
        String type=resolveType(port.type(),arguments);
        return type.equals("Signal<Bits<1>>") ? "Signal<Bit>" : type;
    }

    private Object match(Match expr, Map<String,Object> vars) {
        Object subject = eval(expr.subject(),vars);
        Set<String> expected = new LinkedHashSet<>();
        String tag;
        List<Object> fields = List.of();
        if (subject instanceof Variant v) {
            tag = v.tag();
            fields = v.items();
            if (tag.equals("Some") || tag.equals("None")) expected.addAll(List.of("Some","None"));
            else expected.addAll(List.of("Ok","Err"));
        } else if (subject instanceof Choice c) {
            tag = c.name;
            Decl d=ModuleScope.declaration(visible,c.type);
            if (d==null || !d.kind().equals("enum")) throw invalid("unknown enum",c.type);
            for (Param p : d.params()) expected.add(p.name());
        } else if (subject instanceof Boolean b) {
            tag = b.toString();
            expected.addAll(List.of("true","false"));
        } else throw invalid("match expects Bool, enum, Optional or Result",subject);

        Arm selected = null;
        var scope = new LinkedHashMap<>(vars);
        if (hooks.reads!=null) for (String name:vars.keySet()) hooks.reads.copy(vars,scope,name);
        for (Arm arm : expr.arms()) {
            Expr pattern = arm.pattern();
            List<Arg> bindings = pattern instanceof Call c ? c.args() : List.of();
            if (pattern instanceof Call c) pattern = c.callee();
            String key = switch (pattern) {
                case Member m -> {
                    if (!(subject instanceof Choice choice) || !member(m,vars).equals(new Choice(choice.type,m.name())))
                        throw new SyntaxError(m.span(),"Wrong enum in pattern");
                    yield m.name();
                }
                case Name n -> n.name();
                case Literal l when l.kind().equals("bool") -> l.text();
                default -> throw new SyntaxError(pattern.span(),"Expected a variant pattern");
            };
            if (!expected.remove(key))
                throw new SyntaxError(arm.span(),"Unexpected or duplicate pattern "+key);
            int arity = subject instanceof Variant && !key.equals("None") ? 1 : 0;
            if (bindings.size()!=arity) throw new SyntaxError(arm.span(),"Expected "+arity+" pattern arguments");
            if (arity==1 && !(bindings.getFirst().value() instanceof Name))
                throw new SyntaxError(arm.span(),"Expected a payload variable or _");
            if (key.equals(tag)) {
                selected = arm;
                if (arity==1 && bindings.getFirst().value() instanceof Name name && !name.name().equals("_")) {
                    scope.put(name.name(),fields.getFirst());
                    if (hooks.reads!=null) hooks.reads.bind(scope,name.name(),expr.subject());
                }
            }
        }
        if (!expected.isEmpty()) throw new SyntaxError(expr.span(),"Missing patterns "+expected);
        if (selected==null) throw invalid("no pattern for",subject);
        try { return eval(selected.value(),scope); }
        finally { if (hooks.reads!=null) hooks.reads.leave(scope); }
    }
}
