package dev.rsl.compiler;

import com.google.gson.*;
import dev.rsl.core.Blueprint.Source;
import dev.rsl.core.Json;
import dev.rsl.core.Semantics;
import dev.rsl.lang.Ast.*;
import java.util.*;

import static dev.rsl.compiler.Sources.*;
import static dev.rsl.lang.Values.bool;
import static dev.rsl.lang.Values.ticks;

/** Capture an obligation while the declaring frame and the current iteration are still in scope. */
final class DeferredPredicate {
    private static final Set<String> METRICS=Set.of("latency","volume","materials","wireLength",
            "footprint","height","area","sharedCell","replacesCell","sharedRegion");
    private static final Set<String> DEFINITIONS=Set.of("fn","const","type","enum","record");
    private static final Map<String,String> REVERSE=Map.of("<",">","<=",">=",">","<",">=","<=","==","==","!=","!=");
    private final Sources definitions;
    private final Expansion.Frame frame;
    private final Expr original,root;
    private final Map<Expr,String> observations=new IdentityHashMap<>();
    private final Map<Expr,Expr> reduced=new IdentityHashMap<>();
    private final Set<Expr> delayed=Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<Expr> potential=Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<Expr> skipped=Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<Expr> guarded=Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<String> awaits=new LinkedHashSet<>();
    private final Map<Expr,Object> values=new IdentityHashMap<>();
    private final JsonArray measurements=new JsonArray();
    private final JsonArray locations=new JsonArray();
    private final JsonArray guards=new JsonArray();
    private Expr threshold,subject;
    private String comparison;
    private Runnable offsetBinding;

    DeferredPredicate(Sources definitions,Expansion.Frame frame,Expr condition) {
        this.definitions=definitions;
        this.frame=frame;
        original=condition;
        mark(condition);
        classify(condition);
        root=selected(condition);
        if(root instanceof Binary binary && REVERSE.containsKey(binary.op())) {
            if(delayed.contains(binary.left()) && !delayed.contains(binary.right())) {
                threshold=selected(binary.right());
                subject=selected(binary.left());
                comparison=binary.op();
            } else if(delayed.contains(binary.right()) && !delayed.contains(binary.left())) {
                threshold=selected(binary.left());
                subject=selected(binary.right());
                comparison=REVERSE.get(binary.op());
            }
        }
    }

    boolean deferred() { return !awaits.isEmpty(); }
    Runnable offsetBinding() { return offsetBinding; }
    String rule() { return awaits.contains("latency")?"WORLD":"LAYOUT"; }
    boolean directLatency() { return "latency".equals(observations.get(subject)); }
    boolean test() { return bool(values.computeIfAbsent(root,frame::value)); }

    private static String qualified(Expr e) {
        return switch(e) {
            case Name n -> n.name();
            case Member m -> qualified(m.target())+"."+m.name();
            case Generic g -> qualified(g.target());
            default -> "";
        };
    }

    private Decl resolve(Expr e) {
        String name=qualified(e);
        if(name.isEmpty())return null;
        int dot=name.indexOf('.');
        if(frame.vars.containsKey(dot<0?name:name.substring(0,dot)))return null;
        return definitions.visible(frame.decl).get(name);
    }

    /** A local may hold the result of a helper called before this statement. The same links
     * survive a stage boundary in originChains, so resuming needs no extra evaluator state. */
    static final class ValueFunctions {
        private final Map<JsonElement,Set<Decl>> callers=new HashMap<>();
        private int processed;

        void update(Sources definitions,JsonArray rows) {
            if(rows==null)return;
            while(processed<rows.size()) {
                var row=rows.get(processed++).getAsJsonObject();
                if(!row.has("returns") && callers.isEmpty())continue;
                var used=new LinkedHashSet<Decl>();
                for(var input:row.getAsJsonArray("inputs"))used.addAll(callers.getOrDefault(input,Set.of()));
                if(row.has("returns"))for(var item:row.getAsJsonArray("returns")) {
                    var span=Json.GSON.fromJson(item,Span.class);
                    var program=definitions.programs.get(span.file());
                    if(program==null)continue;
                    for(var d:program.declarations())if(d.kind().equals("fn") &&
                            d.span().start()<=span.start() && span.end()<=d.span().end())used.add(d);
                }
                if(!used.isEmpty())callers.put(row.get("source"),used);
            }
        }

        void inherit(ValueFunctions prior) { callers.putAll(prior.callers); }
        Set<Decl> calledBy(Source source) {
            return callers.isEmpty() || source==null?Set.of():callers.getOrDefault(Json.GSON.toJsonTree(source),Set.of());
        }
    }

    private void captureDefinitions(JsonObject check) {
        var used=new TreeMap<String,Decl>();
        var names=new HashSet<String>();
        ExpressionOrigins.operands(original,e->{
            if(skipped.contains(e) || !(e instanceof Name || e instanceof Member))return;
            if(e instanceof Name n && frame.vars.containsKey(n.name()) && names.add(n.name()))
                for(var fn:frame.valueFunctions(n.name()))used.putAll(definitions.dependencies(fn,DEFINITIONS));
            var d=resolve(e);
            if(d!=null && DEFINITIONS.contains(d.kind()) && !used.containsKey(definitions.canonicalName(d)))
                used.putAll(definitions.dependencies(d,DEFINITIONS));
        });
        if(!skipped.isEmpty())for(var field:List.of("captures","captureOrigins"))
            if(check.has(field))check.getAsJsonObject(field).keySet().retainAll(names);
        if(used.isEmpty())return;
        var bodies=new JsonObject();
        var sources=new JsonObject();
        used.forEach((key,d)->{
            bodies.add(key,Json.obj("kind",d.kind(),"text",definitions.text(d)));
            sources.add(key,Json.GSON.toJsonTree(source(d,key,"obligation-dependency")));
        });
        check.add("dependencies",bodies);
        check.add("dependencySources",sources);
    }

    private List<Expr> children(Expr e) {
        return switch(e) {
            case Name ignored -> List.of();
            case Literal ignored -> List.of();
            case Unary u -> List.of(u.value());
            case Binary b -> List.of(b.left(),b.right());
            case Conditional c -> List.of(c.condition(),c.ifTrue(),c.ifFalse());
            case Tuple t -> t.items();
            case ArrayLiteral a -> a.items();
            case Member m -> List.of(m.target());
            case Index i -> {
                var list=new ArrayList<Expr>();
                list.add(i.target());
                list.addAll(i.indices());
                yield list;
            }
            case Call c -> c.args().stream().map(Arg::value).toList();
            case Cast c -> List.of(c.value());
            case Generic g -> List.of(g.target());
            case Lambda l -> List.of(l.body());
            case Match m -> {
                var list=new ArrayList<Expr>();
                list.add(m.subject());
                for(var arm:m.arms())list.add(arm.value());
                yield list;
            }
        };
    }

    private boolean metric(Call c,Name name) {
        return METRICS.contains(name.name()) || Semantics.isV3() && OffsetConstraint.named(c) && !frame.vars.containsKey(name.name());
    }

    private void mark(Expr e) {
        if(e instanceof Call c && c.callee() instanceof Name n && metric(c,n) ||
                e instanceof Member m && m.name().equals("size"))potential.add(e);
        for(var child:children(e)) {
            mark(child);
            if(potential.contains(child))potential.add(e);
        }
    }

    private Expr selected(Expr e) { return reduced.getOrDefault(e,e); }

    private boolean guard(Expr test) {
        boolean value=bool(values.computeIfAbsent(selected(test),frame::value));
        guards.add(Json.obj("expression",definitions.text(test),"value",value));
        return value;
    }

    private void choose(Expr parent,Expr child) {
        reduced.put(parent,selected(child));
        if(delayed.contains(child))delayed.add(parent);
    }

    private boolean known(Expr test) {
        return !delayed.contains(test) && (!guarded.contains(test) || selected(test) instanceof Literal ||
                selected(test) instanceof Name n && frame.vars.get(n.name()) instanceof Boolean);
    }

    private void conditionalBranch(Expr branch) {
        ExpressionOrigins.operands(branch,guarded::add);
        classify(branch);
    }

    private void classify(Expr e) {
        if(!potential.contains(e))return;
        // Unreachable arms are type-checked by SemanticChecks but must not be evaluated or scheduled.
        if(e instanceof Binary b && (b.op().equals("&&") || b.op().equals("||"))) {
            classify(b.left());
            if(known(b.left())) {
                if(guard(b.left())==b.op().equals("||")) {
                    ExpressionOrigins.operands(b.right(),skipped::add);
                    choose(e,b.left());
                }
                else { classify(b.right()); choose(e,b.right()); }
            } else {
                conditionalBranch(b.right());
                delayed.add(e);
            }
            return;
        }
        if(e instanceof Conditional c) {
            classify(c.condition());
            if(known(c.condition())) {
                var branch=guard(c.condition())?c.ifTrue():c.ifFalse();
                ExpressionOrigins.operands(branch==c.ifTrue()?c.ifFalse():c.ifTrue(),skipped::add);
                classify(branch);
                choose(e,branch);
            } else {
                conditionalBranch(c.ifTrue());
                conditionalBranch(c.ifFalse());
                delayed.add(e);
            }
            return;
        }
        String metric=null;
        if(e instanceof Call c && c.callee() instanceof Name n && metric(c,n) && resolve(n)==null)
            metric=n.name();
        if(e instanceof Member m && m.name().equals("size") && frame.instanceTarget(m.target(),frame.vars)) {
            var piece=frame.resolvePiece(frame.ref(m.target()),m,false,false);
            if(piece!=null && (piece.frame().unresolved || !piece.placement().mode().equals("fixed")))metric="size";
        }
        if(metric!=null) {
            observations.put(e,metric);
            awaits.add(metric);
            delayed.add(e);
        }
        for(var child:children(e)) {
            classify(child);
            if(delayed.contains(child))delayed.add(e);
        }
    }

    private JsonObject measurement(Expr e,String metric) {
        int index=measurements.size();
        var item=Json.obj("kind",metric,"path",frame.path,"part",frame.part);
        if(guarded.contains(e))item.addProperty("guarded",true);
        measurements.add(item);
        locations.add(Json.GSON.toJsonTree(source(e,frame.path,metric)));
        if(e instanceof Member m)item.addProperty("target",child(frame.path,frame.ref(m.target())));
        if(e instanceof Call call && metric.equals("portOffset")) {
            offsetBinding=OffsetConstraint.capture(frame,call,item,definitions);
        } else if(e instanceof Call call && metric.equals("latency")) {
            var formals=List.of("source","destination","from","to");
            var arguments=new LinkedHashMap<String,Expr>();
            for(int i=0;i<call.args().size();i++) {
                var arg=call.args().get(i);
                arguments.put(arg.name()==null?formals.get(i):arg.name(),arg.value());
            }
            if(!arguments.keySet().containsAll(formals))
                throw error(call,"ARGUMENTS","latency 需要起点、终点和 from、to 两个边沿");
            for(String side:List.of("source","destination")) {
                var name=frame.ref(arguments.get(side));
                item.addProperty(side+"Port",name);
                item.addProperty(side+"Path",child(frame.path,name));
            }
            for(String edge:List.of("from","to"))
                item.addProperty(edge,String.valueOf(frame.value(arguments.get(edge))));
            if(arguments.get("pairing") instanceof Name mode && !mode.name().equals("fifo"))
                item.addProperty("pairing",mode.name().toUpperCase(Locale.ROOT));
            for(String key:List.of("requestKey","responseKey"))
                if(arguments.containsKey(key))item.addProperty(key,child(frame.path,frame.ref(arguments.get(key))));
        } else if(e instanceof Call call) {
            var inputs=new JsonArray();
            for(var arg:call.args())inputs.add(Json.obj("name",arg.name(),"expression",expression(arg.value())));
            item.add("arguments",inputs);
        }
        return Json.obj("measurement",index);
    }

    private JsonObject expression(Expr e) {
        e=selected(e);
        var metric=observations.get(e);
        if(metric!=null)return measurement(e,metric);
        if(e instanceof Name n && n.name().equals("self"))return Json.obj("subject",frame.path,"part",frame.part);
        // When a measured value controls execution, freeze leaf values now and retain the
        // conditional calculation. Even pure arithmetic can be undefined on a skipped arm.
        if(!delayed.contains(e) && (!guarded.contains(e) || e instanceof Literal ||
                e instanceof Name n && frame.vars.containsKey(n.name()))) {
            Object value=values.computeIfAbsent(e,frame::value);
            return Json.obj("value",frame.captured(value));
        }
        if(e instanceof Binary b)return Json.obj("operator",b.op(),"left",expression(b.left()),"right",expression(b.right()));
        if(e instanceof Unary u)return Json.obj("operator",u.op(),"operand",expression(u.value()));
        if(e instanceof Conditional c)return Json.obj("condition",expression(c.condition()),
                "ifTrue",expression(c.ifTrue()),"ifFalse",expression(c.ifFalse()));
        var operands=new JsonArray();
        for(var child:children(e))operands.add(expression(child));
        return Json.obj("expression",definitions.text(e),"operands",operands);
    }

    void attach(JsonObject check) {
        captureDefinitions(check);
        if(!guards.isEmpty())check.add("guards",guards);
        if(!deferred())return;
        check.add("awaits",Json.GSON.toJsonTree(awaits));
        check.add("predicate",expression(root));
        check.add("measurements",measurements);
        check.add("measurementSources",locations);
        if(awaits.contains("portOffset")) {
            if(!"portOffset".equals(observations.get(subject)) || threshold==null || !values.containsKey(threshold))
                throw error(original,"PHASE","portOffset 需与展开期整数直接比较");
        }
        if(threshold!=null && values.containsKey(threshold)) {
            check.addProperty("comparison",comparison);
            check.add("limit",frame.captured(values.get(threshold)));
            check.add("limitSource",Json.GSON.toJsonTree(frame.trace(threshold,"limit")));
        }
        if(!directLatency())return;
        var item=measurements.get(0).getAsJsonObject();
        for(String key:List.of("sourcePort","destinationPort","sourcePath","destinationPath","from","to"))
            check.add(key,item.get(key));
        for(String key:List.of("pairing","requestKey","responseKey"))
            if(item.has(key))check.add(key,item.get(key));
        int limit=ticks(values.get(threshold));
        check.addProperty("limitGt",limit);
        if(comparison.equals("<="))frame.latencies.add(new Expansion.Frame.Latency(
                item.get("sourcePort").getAsString(),item.get("destinationPort").getAsString(),limit,frame.part));
    }
}
