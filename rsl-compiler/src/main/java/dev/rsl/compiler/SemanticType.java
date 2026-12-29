package dev.rsl.compiler;

import dev.rsl.lang.Ast.Decl;
import dev.rsl.lang.Ast.Node;
import dev.rsl.lang.Ast.Param;
import dev.rsl.lang.ModuleScope;
import dev.rsl.lang.Parser;
import dev.rsl.lang.Values;
import dev.rsl.logic.PortContracts;
import java.util.*;
import java.util.regex.Pattern;

import static dev.rsl.compiler.Sources.error;

/**
 * Symbolic types during checking. Only total integer operations can prove a concrete length.
 * A nominal declaration is the one selected by the file's locked module scope.
 */
final class SemanticType {
    enum Stage { CONSTANT, VALUE, LINE, OBSERVED }
    static final SemanticType HOLE = type("?");
    static final SemanticType BOOL = type("Bool");
    static final SemanticType INT = type("Int");
    static final SemanticType TIME = type("Duration");
    static final SemanticType BIT = type("Bit");
    static final SemanticType STRING = type("String");
    static final SemanticType POS = type("Pos");
    static final SemanticType REGION = type("Region");
    static final SemanticType CELL = type("Cell");
    static final SemanticType DIR = type("Dir");
    static final SemanticType RESOURCE = type("Resource");
    static final SemanticType EDGE_RESULT = type("Result", type("Optional", type("Edge")), type("EvidenceGap"));

    final String name;
    final List<SemanticType> args;
    final Decl decl;
    final String range;
    final boolean readonly;
    final Stage stage;
    // A computed value depends on its inputs even when it carries none of their handle permissions.
    private record Views(Map<String,SemanticType> fields, Set<String> params, Set<Param> inputs) {
        static final Views EMPTY=new Views(Map.of(),Set.of(),Set.of());
    }
    private final Views views;

    private SemanticType(String name, List<SemanticType> args, Decl decl, String range, boolean readonly, Stage stage, Views views) {
        this.name=name;
        this.args=args;
        this.decl=decl;
        this.range=range;
        this.readonly=readonly;
        this.stage=stage;
        this.views=views;
    }

    static SemanticType type(String name, SemanticType... args) {
        return named(name, null, List.of(args));
    }

    static SemanticType named(String name, Decl decl, List<SemanticType> args) {
        return new SemanticType(name, List.copyOf(args), decl, "", false, Stage.CONSTANT, Views.EMPTY);
    }

    static SemanticType length(String expr) { return type("#"+expr); }
    static SemanticType bits(String width) { return "1".equals(width) ? BIT : type("Bits", length(width)); }
    boolean is(String n) { return name.equals(n); }
    boolean oneOf(String... choices) {
        for (String choice:choices) if (is(choice)) return true;
        return false;
    }
    boolean line() { return stage==Stage.LINE; }
    boolean dynamic() { return line() || stage==Stage.OBSERVED; }
    boolean port() { return oneOf("input","output","inout"); }
    boolean bits() { return oneOf("Bit","Bits"); }
    boolean length() { return name.startsWith("#"); }
    boolean variable() { return name.startsWith("$"); }
    boolean literal() { return oneOf("IntLiteral","FloatLiteral"); }
    boolean containsLiteral() { return literal() || args.stream().anyMatch(SemanticType::containsLiteral); }
    boolean integer() { return name.matches("(U?Int(8|16|32|64)?|BigInt|IntLiteral|PositiveInt|Power)"); }
    boolean number() { return integer() || oneOf("Float","Float32","Float64","FloatLiteral"); }
    boolean quantity() { return oneOf("Duration","WallDuration","Angle","Length","Frequency","ItemCount") || name.startsWith("Quantity<"); }
    boolean incomplete() { return is("?") || args.stream().anyMatch(SemanticType::incomplete); }
    boolean concreteLength() { return length() && name.substring(1).matches("[0-9]+"); }
    String width() { return is("Bit") ? "1" : arg(0).name.substring(1); }
    SemanticType arg(int i) { return args.get(i); }
    SemanticType checkedShape(Node site) {
        if (oneOf("Bits","Bus","Array")) {
            SemanticType size=arg(is("Array")?1:0);
            if (size.name.matches("#-[0-9]+") || !is("Array") && size.is("#0"))
                throw error(site,"WIDTH",is("Array")?"数组长度不能为负":"位宽必须为正");
        }
        for (SemanticType item:args) if (!item.args.isEmpty()) item.checkedShape(site);
        return this;
    }
    SemanticType stage(Stage next) {
        if (stage==next) return this;
        return new SemanticType(name,args,decl,range,readonly,next,views);
    }
    SemanticType depend(SemanticType other) {
        SemanticType t=stage.ordinal() < other.stage.ordinal() ? stage(other.stage) : this;
        if (other.views.inputs.isEmpty() || t.views.inputs.containsAll(other.views.inputs)) return t;
        var inputs=new LinkedHashSet<>(t.views.inputs);
        inputs.addAll(other.views.inputs);
        return t.withViews(new Views(t.views.fields,t.views.params,Collections.unmodifiableSet(inputs)));
    }
    SemanticType inherit(SemanticType other) {
        SemanticType t=depend(other).readonly(other.readonly);
        if (other.views.params.isEmpty() || t.views.params.containsAll(other.views.params)) return t;
        var sources=new LinkedHashSet<>(t.views.params);
        sources.addAll(other.views.params);
        return t.withViews(new Views(t.views.fields,Set.copyOf(sources),t.views.inputs));
    }
    SemanticType readonly(boolean read) {
        return read && !readonly ? new SemanticType(name,args,decl,range,true,stage,views) : this;
    }
    SemanticType restricted(String bounds) {
        return bounds.equals(range) ? this : new SemanticType(name,args,decl,bounds,readonly,stage,views);
    }
    SemanticType withArgs(List<SemanticType> types) {
        if (is("Bits") && types.size()==1 && types.getFirst().is("#1"))
            return BIT.stage(stage).readonly(readonly).withViews(views);
        return new SemanticType(name,List.copyOf(types),decl,range,readonly,stage,views);
    }
    private SemanticType withViews(Views view) {
        return new SemanticType(name,args,decl,range,readonly,stage,view);
    }
    Set<Param> inputs() { return views.inputs; }
    SemanticType parameter(Param p) { return withViews(new Views(views.fields,Set.of(p.name()),Set.of(p))); }
    SemanticType fields(Map<String,SemanticType> fields) { return withViews(new Views(Map.copyOf(fields),views.params,views.inputs)); }
    SemanticType field(String name, SemanticType declared) { return declared.viewOf(views.fields.get(name)); }
    SemanticType withField(String key, SemanticType value) {
        var fields=new LinkedHashMap<>(views.fields);
        fields.merge(key,value,SemanticType::viewOf);
        return fields(fields).depend(value);
    }
    // A known index keeps its own view. An unknown index may reach any updated slot.
    SemanticType indexed(String key) {
        SemanticType item=arg(is("Map")?1:0);
        for (var updated:views.fields.entrySet()) {
            if (key==null || updated.getKey().equals("*") || updated.getKey().equals(key))
                item=item.viewOf(updated.getValue());
        }
        return item;
    }

    // An annotation fixes the shape of a value but cannot grant rights to a copied handle.
    SemanticType viewOf(SemanticType source) {
        if (source==null || source==this) return this;
        SemanticType t=inherit(source);
        if (!source.views.fields.isEmpty() && source.decl==decl) {
            var fields=new LinkedHashMap<>(views.fields);
            source.views.fields.forEach((key,value) -> fields.merge(key,value,SemanticType::viewOf));
            t=t.fields(fields);
        }
        if (!args.isEmpty() && (is(source.name) || is("List") && source.is("Array")) &&
                oneOf("Tuple","Array","Map","Set","List","Optional","Result")) {
            var items=new ArrayList<>(args);
            for (int i=0;i<Math.min(args.size(),source.args.size());i++) items.set(i,arg(i).viewOf(source.arg(i)));
            t=t.withArgs(items);
        }
        return t;
    }
    SemanticType returned(Map<String,SemanticType> actuals) {
        SemanticType t=this;
        if (!views.fields.isEmpty()) {
            var fields=new LinkedHashMap<String,SemanticType>();
            views.fields.forEach((key,value) -> fields.put(key,value.returned(actuals)));
            t=t.fields(fields);
        }
        if (!args.isEmpty()) t=t.withArgs(args.stream().map(arg -> arg.returned(actuals)).toList());
        if (views.params.isEmpty() && views.inputs.isEmpty()) return t;
        t=t.withViews(new Views(t.views.fields,Set.of(),Set.of()));
        for (String name:views.params) t=t.viewOf(actuals.get(name));
        for (Param p:views.inputs) {
            var actual=actuals.get(p.name());
            if (actual!=null) t=t.depend(actual);
        }
        return t;
    }
    SemanticType materialize() {
        if (is("IntLiteral")) return INT.stage(stage).withViews(views);
        if (is("FloatLiteral")) return type("Float").stage(stage).withViews(views);
        if (args.isEmpty()) return this;
        return withArgs(args.stream().map(SemanticType::materialize).toList());
    }

    SemanticType payload() {
        SemanticType t = port() ? arg(0) : this;
        return switch(t.name) {
            case "Signal" -> t.arg(0);
            case "Clock","Pulse" -> BOOL;
            case "Bus" -> bits(t.width());
            default -> t;
        };
    }
    SemanticType element(Node site) {
        return switch (name) {
            case "Array","List","Set" -> indexed(null).inherit(this);
            case "Map","Range" -> arg(0).inherit(this);
            case "Region" -> POS.inherit(this);
            default -> throw error(site,"ITERABLE","需要可遍历的有限集合，得到 "+this);
        };
    }

    // Type and value parameters have distinct namespaces inside type arguments.
    private static final Pattern IDENT = Pattern.compile("[A-Za-z_][A-Za-z_0-9]*");
    private static String substitute(String source, Map<String,SemanticType> bindings) {
        return IDENT.matcher(source).replaceAll(m -> {
            SemanticType t=bindings.get(m.group());
            return t!=null && t.length() ? t.name.substring(1) : m.group();
        });
    }
    SemanticType specialize(Map<String,SemanticType> bindings) {
        if (bindings.isEmpty()) return this;
        if (variable()) {
            SemanticType t=bindings.get(name.substring(1));
            if (t!=null) return t.inherit(this);
        }
        if (length()) {
            String shape=substitute(name.substring(1),bindings);
            if (shape.startsWith("(") && !shape.equals(name.substring(1)) && !shape.contains("?")) {
                Integer value=PortContracts.staticInteger(Parser.parseExpression("<type>",shape));
                if (value!=null) return length(value.toString());
            }
            return length(shape);
        }
        SemanticType t=args.isEmpty() ? this : withArgs(args.stream().map(a -> a.specialize(bindings)).toList());
        return range.isEmpty() ? t : t.restricted(substitute(range,bindings));
    }

    boolean same(SemanticType other) {
        if (bits() && other.bits() && (!width().matches("[0-9]+") || !other.width().matches("[0-9]+"))) return true;
        if (length() && other.length()) return !(concreteLength() && other.concreteLength()) || name.equals(other.name);
        if (!is(other.name) || decl!=other.decl || args.size()!=other.args.size()) return false;
        for (int i=0;i<args.size();i++) if (!arg(i).same(other.arg(i))) return false;
        return true;
    }

    record Candidate(Node site,SemanticType type) {}

    static SemanticType merge(Node site, SemanticType left, SemanticType right) {
        return mergeAll(List.of(new Candidate(site,left),new Candidate(site,right)));
    }

    /** A hole denotes an absent variant argument. Merge each position before checking conversions. */
    static SemanticType mergeAll(List<Candidate> candidates) {
        var items=candidates.stream().filter(c -> !c.type.is("?")).toList();
        if (items.isEmpty()) return HOLE;
        SemanticType first=items.getFirst().type;
        if (items.size()==1) return first;
        SemanticType result;
        if (items.stream().allMatch(c -> c.type.number())) {
            String common=Values.commonType(items.stream().map(c -> c.type.numeric()).toList());
            result=items.stream().allMatch(c -> c.type.is(first.name) && c.type.range.equals(first.range))
                    ? first : type(common);
            for (var c:items) requireNumeric(c.site,c.type,result);
        } else if (first.oneOf("Tuple","Array","List","Map","Set","Optional","Result")) {
            for (var c:items) if (!c.type.is(first.name) || c.type.decl!=first.decl || c.type.args.size()!=first.args.size())
                throw incompatible(c.site,first,c.type);
            var merged=new ArrayList<SemanticType>();
            for (int i=0;i<first.args.size();i++) {
                int position=i;
                merged.add(mergeAll(items.stream().map(c -> new Candidate(c.site,c.type.arg(position))).toList()));
            }
            result=first.withArgs(merged);
        } else {
            result=items.stream().map(Candidate::type).filter(t -> !t.literal()).findFirst().orElse(first);
            if (result.bits() || result.length()) {
                for (var c:items) if (c.type.concreteLength() || c.type.bits() && c.type.width().matches("[0-9]+")) {
                    result=c.type;
                    break;
                }
            }
            for (var c:items) if (!(result.bits() && c.type.is("IntLiteral")) && !result.same(c.type))
                throw incompatible(c.site,result,c.type);
        }
        for (var c:items) result=result.viewOf(c.type);
        return result;
    }

    private static IllegalArgumentException incompatible(Node site,SemanticType left,SemanticType right) {
        return error(site,"INCOMPATIBLE_TYPES",left+" 与 "+right+" 无公共类型");
    }

    String numeric() { return name+range; }

    static void requireNumeric(Node site, SemanticType source, SemanticType target) {
        if (source.is(target.name) || source.literal() && (!source.is("FloatLiteral") || !target.integer())) return;
        if (source.stage==Stage.CONSTANT && source.integer() && target.number()) return;
        if (!Values.lossless(source.numeric(),target.numeric())) throw mismatch(site,source,target);
    }
    static void require(Node site, SemanticType source, SemanticType target) {
        if (target==null || source.is("?") || target.is("?")) return;
        if (source.same(target)) return;
        if (source.number() && target.number()) {
            requireNumeric(site,source,target);
            return;
        }
        if (source.is("IntLiteral") && target.bits()) return;
        if (source.is("Resource") && target.oneOf("Block","Dimension","Item","Entity","Biome","Fluid")) return;
        if (source.oneOf("Cell","Region") && target.is("Region")) return;
        if (source.is("Tuple") && target.oneOf("Size","Pos","Point","Vec") && source.args.size()==3) {
            for (SemanticType item:source.args) {
                if (target.is("Point") ? !item.number() : !item.integer()) throw mismatch(site,source,target);
            }
            return;
        }
        if (source.oneOf("Tuple","Array","Map","Set","List","Optional","Result") &&
                (source.is(target.name) || source.is("Array") && target.is("List")) &&
                source.args.size()>=target.args.size()) {
            for (int i=0;i<target.args.size();i++) require(site,source.arg(i),target.arg(i));
            if (source.args.size()==target.args.size() || target.is("List")) return;
        }
        if (target.oneOf("Structure","Redstone","Machine","Component") && source.is(target.name)) {
            if (target.decl==null || source.decl!=null && target.is("Component")) return;
        }
        throw mismatch(site,source,target);
    }

    static IllegalArgumentException mismatch(Node site, SemanticType source, SemanticType target) {
        return error(site,"TYPE_MISMATCH","需要 "+target+"，得到 "+source);
    }

    /** Only send Eval spelling it can resolve in this particular caller's scope. */
    String spelling(Map<String,Decl> visible, Set<String> parameters, boolean dynamicArray) {
        if (is("?") || literal() || length() && !concreteLength() || line() || port()) return null;
        if (variable()) {
            String parameter=name.substring(1);
            return parameters.contains(parameter)?format(parameter,List.of()):null;
        }
        if (decl==null && !length() && !number() && !quantity() && !bits()
                && !oneOf("Bool","String","Char","Tuple","Array","List","Set","Map","Optional","Result",
                           "Range","Pos","Point","Size","Vec","Dir","Region")) return null;
        if (decl!=null && !decl.kind().equals("record") && !decl.kind().equals("enum")) return null;
        String base=name;
        if (decl!=null) {
            base=null;
            for (var item:visible.entrySet()) if (item.getValue()==decl) { base=item.getKey(); break; }
            if (base==null) return null;
        } else if (length()) return name.substring(1);
        var items=new ArrayList<String>();
        for (SemanticType arg:args) {
            String value=arg.spelling(visible,parameters,false);
            if (value==null && oneOf("Array","List","Set","Map") &&
                    arg.oneOf("Instance","Resource","Block","Item","Dimension","Biome","Fluid"))
                value=arg.signature(visible);
            // Eval fills in the count of the array just computed, including a zero-length result.
            if (value==null && dynamicArray && is("Array") && arg.length()) value="?";
            if (value==null) return null;
            items.add(value);
        }
        return format(base,items);
    }

    /** Cross-module call metadata uses locked nominal names, independent of the caller's aliases. */
    String signature(Map<String,Decl> visible) { return signature(visible,Set.of()); }
    String signature(Map<String,Decl> visible,Set<String> outer) {
        if ((variable() || length()) && outer.contains(name.substring(1))) return name.substring(1);
        if (is("?") || variable() || literal() || is("Function")) return null;
        if (length()) return name.substring(1).matches("[0-9]+(?:\\.[0-9]+)?(?:gt|rt|s|min|h)?") ? name.substring(1) : null;
        if (!range.isEmpty() && !range.replaceAll("gt|rt|min|s|h","").matches("\\[[-+.0-9=<]+]")) return null;
        if (port()) return arg(0).signature(visible,outer);
        List<String> items=args.stream().map(t -> t.signature(visible,outer)).toList();
        if (items.contains(null)) return null;
        if (decl==null) return format(name,items);
        String identity=ModuleScope.identity(visible,decl);
        if (is("Instance") || is("Component")) {
            String target=identity+(items.isEmpty()?"":"<"+String.join(",",items)+">");
            return format(name,List.of(target));
        }
        return format(identity,items);
    }

    private String format(String base, List<String> items) {
        String body=String.join(",",items);
        if (is("Tuple")) base="("+body+")";
        else if (!items.isEmpty()) base+="<"+body+">";
        return (readonly?"readonly ":"")+base+range;
    }

    @Override public String toString() {
        if (length() || variable()) return name.substring(1);
        List<String> items=args.stream().map(Object::toString).toList();
        if (decl==null) return format(name,items);
        String label=decl.name()+(items.isEmpty()?"":"<"+String.join(",",items)+">");
        if (!name.equals(decl.name())) label=name+"<"+label+">";
        return (readonly?"readonly ":"")+label+" ("+decl.span().location()+")";
    }
}
