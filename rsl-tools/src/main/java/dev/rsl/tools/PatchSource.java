package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.lang.Parser;
import dev.rsl.lang.Ast.*;
import java.util.*;
import java.util.regex.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** Change call sites only. Resolve array identities from the recorded construction, never from row order. */
final class PatchSource {
    private static final Pattern ARRAY=Pattern.compile("(.+)\\[([0-9]+)]$");
    private static final Pattern CONSTANT=Pattern.compile("[+-]?[0-9]+(?:\\.[0-9]+)?(?:rt|gt|s|blocks?)?|true|false|[+-][XYZ]");
    private final Map<String,String> units;
    private final Map<String,Program> programs=new HashMap<>();
    private final Map<String,JsonObject> transforms=new HashMap<>();
    private final Map<String,JsonObject> instances;
    private final Map<Span,List<Replacement>> groups=new LinkedHashMap<>();
    private final JsonArray changes=new JsonArray();
    private final JsonArray sources=new JsonArray();
    final Set<String> unresolved=new LinkedHashSet<>();

    PatchSource(Blueprint candidate,Map<String,String> sources) {
        units=sources;
        instances=instances(candidate);
        for (var element:rows(candidate,"transforms")) {
            var row=element.getAsJsonObject();
            if (row.has("instance")) transforms.putIfAbsent(require(row,"instance"),row);
        }
    }
    private static JsonArray rows(Blueprint bp,String table) {
        var trace=bp.metadata().getAsJsonObject("traceData");
        if (trace==null || !trace.has(table)) throw new IllegalArgumentException("MISSING_ORIGINS "+table);
        return trace.getAsJsonArray(table);
    }
    static Map<String,JsonObject> instances(Blueprint bp) {
        var map=new TreeMap<String,JsonObject>();
        for (var e:rows(bp,"instances")) {
            var row=e.getAsJsonObject();
            String path=str(row,"path","");
            var old=map.putIfAbsent(path,row);
            if (old!=null && !Objects.equals(old.get("definition"),row.get("definition")))
                map.put(path+"@"+str(row,"definition",""),row);
        }
        return map;
    }
    private Program unit(String file) {
        var text=units.get(file);
        if (text==null) throw new IllegalArgumentException("MISSING_SOURCE "+file);
        return programs.computeIfAbsent(file,k->Parser.parse(file,text));
    }
    private static boolean contains(Span scope,Span at) {
        return scope.file().equals(at.file()) && scope.start()<=at.start() && scope.end()>=at.end();
    }
    private static Span span(JsonElement e) { return Json.GSON.fromJson(e,Span.class); }
    private static boolean same(Span a,Span b) { return contains(a,b) && contains(b,a); }

    private record Site(Place place,Map<String,Binding> scope) {}
    private static Site site(List<Stmt> body,Span target,Map<String,Binding> outer) {
        var bindings=new HashMap<>(outer);
        for (Stmt statement:body) {
            if (statement instanceof Binding b) bindings.put(b.name(),b);
            if (!contains(statement.span(),target)) continue;
            switch(statement) {
                case Place p -> { if (same(p.span(),target)) return new Site(p,bindings); }
                case For f -> { return site(f.body(),target,bindings); }
                case Part p -> { return site(p.body(),target,bindings); }
                case Block b -> { return site(b.body(),target,bindings); }
                case If c -> {
                    var found=site(c.thenBody(),target,bindings);
                    return found==null?site(c.elseBody(),target,bindings):found;
                }
                default -> { }
            }
        }
        return null;
    }
    private static String name(Expr e) {
        return switch(e) {
            case Name n -> n.name();
            case Member m -> m.name();
            case Generic g -> name(g.target());
            default -> "";
        };
    }
    private record Replacement(Call call,String field,String value,Span argument,Integer index,String lambda) {}
    record Output(Map<String,String> edits,JsonArray changes,JsonArray definitions) {}

    void add(JsonObject item) {
        String path=require(item,"path");
        int last=path.lastIndexOf('.');
        if (last<1) throw new IllegalArgumentException("OUT_OF_SCOPE "+path+" 仅可改实例实参");
        String owner=path.substring(0,last),field=path.substring(last+1),value=require(item,"value");
        if (!CONSTANT.matcher(value).matches()) throw new IllegalArgumentException("PATCH_LITERAL "+path);
        var instance=instances.get(owner);
        var transform=transforms.get(owner);
        if (instance==null || transform==null || !instance.has("origins") || !instance.getAsJsonObject("origins").has(field))
            throw new IllegalArgumentException("OUT_OF_SCOPE "+path);
        var origin=instance.getAsJsonObject("origins").getAsJsonObject(field);
        var original=span(origin);
        String old=original.text(units.get(original.file()));
        if (!str(item,"before",old).equals(old)) throw new IllegalArgumentException("STALE_REVISION "+path+" "+original.location());
        changes.add(obj("path",path,"before",old,"after",value,"source",origin,"instance",owner,
                "effectiveBefore",instance.getAsJsonObject("parameters").get(field)));
        Span placed=span(transform.get("source"));
        if (!placed.file().startsWith("src/")) { unresolved.add(path+" requires package edit");return; }
        var declaration=unit(placed.file()).declarations().stream().filter(d->contains(d.span(),placed)).findFirst().orElse(null);
        var point=declaration==null?null:site(declaration.body(),placed,Map.of());
        if (point==null) { unresolved.add(path+" construction site");return; }
        var definition=span(instance.get("definitionSpan"));
        var target=unit(definition.file()).declarations().stream().filter(d->same(d.span(),definition)).findFirst().orElse(null);
        if (target==null) { unresolved.add(path+" constructor definition");return; }
        Expr construction=point.place.instance();
        if (construction instanceof Name n && point.scope.containsKey(n.name())) construction=point.scope.get(n.name()).value();
        Integer index=null;
        String lambda=null;
        if (construction instanceof Index indexed && indexed.target() instanceof Name n && point.scope.containsKey(n.name())) {
            var matcher=ARRAY.matcher(owner);
            Expr sequence=point.scope.get(n.name()).value();
            if (!matcher.matches() || !(sequence instanceof Call array) || !name(array.callee()).equals("array") || array.args().size()!=2) {
                unresolved.add(path+" indexed value");return;
            }
            index=Integer.parseInt(matcher.group(2));
            construction=array.args().getLast().value();
            if (construction instanceof Lambda fn) {
                if (fn.names().size()!=1) { unresolved.add(path+" index arity");return; }
                lambda=fn.names().getFirst();
                construction=fn.body();
            }
        }
        var expression=construction.span();
        while (construction instanceof Conditional branch) {
            if (contains(branch.ifTrue().span(),original)) construction=branch.ifTrue();
            else if (contains(branch.ifFalse().span(),original)) construction=branch.ifFalse();
            else if (index!=null && branch.condition() instanceof Binary b && b.op().equals("==")
                    && b.left() instanceof Name id && id.name().equals(lambda) && b.right() instanceof Literal literal
                    && literal.text().matches("[0-9]+")) {
                construction=Integer.parseInt(literal.text())==index?branch.ifTrue():branch.ifFalse();
            } else { unresolved.add(path+" active branch");return; }
        }
        if (!(construction instanceof Call call) || !name(call.callee()).equals(target.name())) {
            unresolved.add(path+" indirect constructor");return;
        }
        Span argument=null;
        for (int i=0;i<call.args().size();i++) {
            var arg=call.args().get(i);
            String parameter=arg.name()!=null?arg.name():target.params().get(i).name();
            if (parameter.equals(field)) argument=arg.value().span();
        }
        if (argument!=null && !CONSTANT.matcher(argument.text(units.get(argument.file()))).matches()
                && !contains(argument,original)) { unresolved.add(path+" forwarded expression");return; }
        if (target.params().stream().noneMatch(p->p.name().equals(field))) { unresolved.add(path+" field");return; }
        groups.computeIfAbsent(expression,k->new ArrayList<>()).add(new Replacement(call,field,value,argument,index,lambda));
    }

    private static String editedCall(String text,List<Replacement> edits) {
        Call call=edits.getFirst().call;
        String patched=call.span().text(text);
        var added=new ArrayList<String>();
        for (var change:edits.stream().sorted(Comparator.comparingInt((Replacement r)->r.argument==null?-1:r.argument.start()).reversed()).toList()) {
            if (!same(change.call.span(),call.span())) throw new IllegalArgumentException("OUT_OF_SCOPE overlapping constructors");
            if (change.argument==null) { added.add(change.field+" = "+change.value);continue; }
            int start=change.argument.start()-call.span().start(),end=change.argument.end()-call.span().start();
            patched=patched.substring(0,start)+change.value+patched.substring(end);
        }
        if (!added.isEmpty()) {
            int end=patched.lastIndexOf(')');
            String left=patched.substring(0,end);
            patched=left+(call.args().isEmpty() || left.stripTrailing().endsWith(",")?"":", ")+String.join(", ",added)+patched.substring(end);
        }
        return patched;
    }

    Output finish(Map<String,String> previous) {
        var ordered=groups.keySet().stream().sorted(Comparator.comparing(Span::file)
                .thenComparing(Comparator.comparingInt(Span::start).reversed())).toList();
        var revised=new TreeMap<>(previous);
        Span prior=null;
        for (var range:ordered) {
            if (prior!=null && prior.file().equals(range.file()) && prior.start()<range.end())
                throw new IllegalArgumentException("OUT_OF_SCOPE overlapping edits");
            prior=range;
            var edits=groups.get(range);
            var first=edits.getFirst();
            String original=units.get(range.file());
            String before=range.text(original),after;
            if (first.index==null) after=editedCall(original,edits);
            else {
                var indexed=new TreeMap<Integer,List<Replacement>>();
                for (var edit:edits) indexed.computeIfAbsent(edit.index,k->new ArrayList<>()).add(edit);
                String variable=first.lambda;
                if (variable==null) {
                    variable="rslIndex";
                    while (original.contains(variable)) variable+="_";
                }
                var code=new StringBuilder(first.lambda==null?variable+" => ":"");
                for (var e:indexed.entrySet()) code.append(variable).append(" == ").append(e.getKey()).append(" ? ")
                        .append(editedCall(original,e.getValue())).append(" : ");
                after=code.append(before).toString();
            }
            String text=revised.getOrDefault(range.file(),original);
            revised.put(range.file(),text.substring(0,range.start())+after+text.substring(range.end()));
            sources.add(obj("span",range,"before",before,"after",after));
        }
        return new Output(revised,changes,sources);
    }
}
