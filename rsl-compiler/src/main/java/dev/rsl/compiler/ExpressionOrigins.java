package dev.rsl.compiler;

import dev.rsl.core.Blueprint.Source;
import dev.rsl.lang.Ast.*;
import dev.rsl.lang.Eval;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;

/** Follow the evaluated expression and the selected aggregate element. Numeric equality
 * cannot distinguish two arguments with identical values or a write of the same value. */
final class ExpressionOrigins {
    private static final class Value {
        final Expr expression;
        final Set<Source> inputs=new LinkedHashSet<>(), controls=new LinkedHashSet<>();
        final List<Span> returns=new ArrayList<>();
        Map<Object,Value> elements=Map.of();
        Value(Expr expression) { this.expression=expression; }
        Value(Value prior) {
            this(prior.expression);
            include(prior);
            elements=prior.elements;
        }
        void include(Value other) {
            inputs.addAll(other.inputs);
            controls.addAll(other.controls);
            returns.addAll(other.returns);
        }
        void control(Value other) {
            controls.addAll(other.inputs);
            controls.addAll(other.controls);
        }
    }
    /** The same array may be passed to a child instance or copied before a later update. */
    static final class Aggregates {
        private final Map<Source,Map<Object,Value>> elements=new HashMap<>();
        void forward(Source source,Collection<Source> inputs) {
            if (inputs.size()!=1) return;
            var parts=elements.get(inputs.iterator().next());
            if (parts!=null) elements.put(source,parts);
        }
    }
    private final Aggregates aggregates;
    private final Map<Expr,Value> values=new IdentityHashMap<>();
    private final Map<Expr,Object> results=new IdentityHashMap<>();
    private final Map<Call,Value> calls=new IdentityHashMap<>();
    private final Map<Call,Map<Object,Value>> generated=new IdentityHashMap<>();
    private final Map<Map<String,Object>,Map<String,Value>> locals=new IdentityHashMap<>();
    private record Iteration(Call call,String operation,Value input,Deque<Value> arguments) {}
    private Expr previous;

    ExpressionOrigins(Aggregates aggregates) { this.aggregates=aggregates; }
    private Value value(Expr e) { var found=values.get(e); return found==null?new Value(e):found; }
    Set<Source> sources(Expr e) { return value(e).inputs; }
    Set<Source> controls(Expr e) { return value(e).controls; }
    List<Span> returns(Expr e) { return value(e).returns; }
    Expr valueExpression(Expr e) { return value(e).expression; }
    void retain(Source source,Expr e) {
        var parts=value(e).elements;
        if(!parts.isEmpty())aggregates.elements.put(source,parts);
    }
    private Value reference(Expr e,Source source) {
        var result=new Value(e);
        if (source!=null) {
            result.inputs.add(source);
            result.elements=aggregates.elements.getOrDefault(source,Map.of());
        }
        return result;
    }

    Source loopSource(For loop,int ordinal,Source fallback,Function<Expr,Source> trace) {
        var list=value(loop.iterable());
        if (!list.elements.containsKey(ordinal)) return fallback;
        var item=new Name(loop.name(),loop.iterable().span());
        values.put(item,select(item,list,ordinal));
        try { return trace.apply(item); }
        finally { values.remove(item); }
    }

    /** Visit the operands of this operation only. Nested statements are recorded when executed. */
    static void operands(Node node,Consumer<Expr> visit) {
        if(node==null)return;
        if(node instanceof Expr e)visit.accept(e);
        switch(node) {
            case Assign a -> { operands(a.target(),visit); operands(a.value(),visit); }
            case Anchor a -> operands(a.value(),visit);
            case Binding b -> operands(b.value(),visit);
            case Block b -> {
                operands(b.subject(),visit);
                if(Set.of("patch","inventory","requires","weighted","pareto","timing").contains(b.kind()))
                    b.body().forEach(s->operands(s,visit));
            }
            case Command c -> c.args().forEach(e->operands(e,visit));
            case Connect c -> { operands(c.from(),visit); operands(c.to(),visit); operands(c.using(),visit); }
            case Expose e -> operands(e.target(),visit);
            case For f -> operands(f.iterable(),visit);
            case If i -> operands(i.condition(),visit);
            case Part p -> operands(p.dimension(),visit);
            case Place p -> {
                operands(p.instance(),visit); operands(p.at(),visit);
                new TreeMap<>(p.options()).values().forEach(e->operands(e,visit));
            }
            case Port p -> { operands(p.at(),visit); operands(p.face(),visit); }
            case Unary u -> operands(u.value(),visit);
            case Binary b -> { operands(b.left(),visit); operands(b.right(),visit); }
            case Member m -> operands(m.target(),visit);
            case Index i -> { operands(i.target(),visit); i.indices().forEach(x->operands(x,visit)); }
            case Tuple t -> t.items().forEach(x->operands(x,visit));
            case ArrayLiteral a -> a.items().forEach(x->operands(x,visit));
            case Call c -> {
                operands(c.callee(),visit);
                for(var arg:c.args())operands(arg.value(),visit);
            }
            case Generic g -> operands(g.target(),visit);
            case Cast c -> operands(c.value(),visit);
            case Conditional c -> {
                operands(c.condition(),visit); operands(c.ifTrue(),visit); operands(c.ifFalse(),visit);
            }
            case Match m -> { operands(m.subject(),visit); m.arms().forEach(a->operands(a.value(),visit)); }
            case Lambda l -> operands(l.body(),visit);
            default -> {}
        }
    }

    Eval.ReadObserver observer(Map<String,Object> lexical,Map<String,Source> sources,Eval.ReadObserver after) {
        return new Eval.ReadObserver() {
            private final Deque<Iteration> iterations=new ArrayDeque<>();
            private Map<String,Value> bindings(Map<String,Object> scope) {
                return locals.computeIfAbsent(scope,key->new LinkedHashMap<>());
            }
            @Override public void read(Expr e,Map<String,Object> scope,Object result) {
                Value direct=null;
                if (e instanceof Name n) {
                    var local=locals.get(scope);
                    if (local!=null && local.containsKey(n.name())) direct=local.get(n.name());
                    else if (scope.get(n.name())==lexical.get(n.name())) direct=reference(e,sources.get(n.name()));
                }
                completed(e,direct,result);
                after.read(e,scope,result);
            }
            @Override public void bind(Map<String,Object> scope,String name,Expr initializer) {
                var input=initializer!=null?value(initializer):iterations.isEmpty()?null:iterations.peek().arguments.poll();
                bindings(scope).put(name,input);
            }
            @Override public void copy(Map<String,Object> from,Map<String,Object> to,String name) {
                var outer=locals.get(from);
                if (outer!=null && outer.containsKey(name)) bindings(to).put(name,outer.get(name));
            }
            @Override public void leave(Map<String,Object> scope) { locals.remove(scope); }
            @Override public void loop(Map<String,Object> scope,For loop,int ordinal) {
                bindings(scope).put(loop.name(),select(loop.iterable(),value(loop.iterable()),ordinal));
            }
            @Override public void write(Map<String,Object> scope,Assign a) {
                var location=path(a.target());
                var local=bindings(scope);
                local.put(location.name,replace(local.get(location.name),location.keys,0,value(a.value())));
            }
            @Override public void result(Call call,Map<String,Object> scope,Expr returned) {
                if (returned==null) {
                    var fields=new LinkedHashMap<Object,Value>();
                    bindings(scope).forEach((key,v)->{ if (v!=null) fields.put(key,v); });
                    calls.put(call,aggregate(call,fields));
                } else {
                    var result=new Value(value(returned));
                    result.returns.add(returned.span());
                    calls.put(call,result);
                }
            }
            @Override public void element(Call call,int index,Expr expression) {
                generated.computeIfAbsent(call,k->new LinkedHashMap<>()).put(index,value(expression));
            }
            @Override public void iteration(Call call,String operation,int index) {
                var parameters=new ArrayDeque<Value>();
                Value input=null;
                if (!operation.equals("array")) {
                    var args=arguments(call);
                    input=select(call,value(args.getFirst()),index);
                    if (operation.equals("fold")) parameters.add(calls.getOrDefault(call,value(args.get(1))));
                    parameters.add(input);
                }
                iterations.push(new Iteration(call,operation,input,parameters));
            }
            @Override public void yielded(Expr expression,Object result) {
                var current=iterations.pop();
                var output=new Value(value(expression));
                if (current.operation.equals("fold")) {
                    calls.put(current.call,output);
                    return;
                }
                var items=generated.computeIfAbsent(current.call,k->new LinkedHashMap<>());
                if (current.operation.equals("filter")) {
                    if (!Boolean.TRUE.equals(result)) return;
                    output=new Value(current.input);
                    output.control(value(expression));
                }
                items.put(items.size(),output);
            }
        };
    }

    private record Location(String name,List<Object> keys) {}
    private Object key(Expr index) {
        Object value=results.get(index);
        return value instanceof Number n?n.intValue():value;
    }
    /** ValuePath has already evaluated each subscript. Reuse those readings, including
     * method-style at(), so that tracing never executes a user expression twice. */
    private Location path(Expr target) {
        var keys=new ArrayList<Object>();
        while (!(target instanceof Name)) {
            switch (target) {
                case Index i -> {
                    for (var sub:i.indices().reversed()) keys.add(key(sub));
                    target=i.target();
                }
                case Member m -> { keys.add(m.name()); target=m.target(); }
                case Call c when c.callee() instanceof Member m -> {
                    keys.add(key(c.args().getFirst().value()));
                    target=m.target();
                }
                default -> throw new IllegalArgumentException("无法定位赋值目标 "+target.span().location());
            }
        }
        Collections.reverse(keys);
        return new Location(((Name)target).name(),keys);
    }

    String root(Assign a) { return path(a.target()).name; }
    void write(Assign a,Source original,Source assigned,Source next) {
        var location=path(a.target());
        var updated=replace(reference(a.target(),original),location.keys,0,reference(a.value(),assigned));
        aggregates.elements.put(next,updated.elements);
    }

    private Value replace(Value prior,List<Object> path,int depth,Value written) {
        if (depth==path.size()) return written;
        var key=path.get(depth);
        var parts=new LinkedHashMap<Object,Value>();
        if (prior!=null) parts.putAll(prior.elements);
        parts.put(key,replace(parts.get(key),path,depth+1,written));
        return aggregate(prior==null?written.expression:prior.expression,parts);
    }

    private Value aggregate(Expr e,Map<Object,Value> fields) {
        var result=new Value(e);
        result.elements=fields;
        return result;
    }
    private Value sequence(Expr e,List<Expr> items) {
        var fields=new LinkedHashMap<Object,Value>();
        for(int i=0;i<items.size();i++) fields.put(i,value(items.get(i)));
        return aggregate(e,fields);
    }

    private Value select(Expr e,Value parent,Object key) {
        if (parent.elements.isEmpty()) {
            var result=new Value(e);
            result.include(parent);
            return result;
        }
        Value child;
        if (key instanceof Eval.Range range) {
            var selected=new LinkedHashMap<Object,Value>();
            int i=0;
            for (var sub:range.values()) {
                var item=parent.elements.get(sub);
                if (item!=null) selected.put(i,item);
                i++;
            }
            child=aggregate(e,selected);
        } else {
            var selected=parent.elements.get(key);
            child=selected==null?new Value(e):new Value(selected);
        }
        child.controls.addAll(parent.controls);
        child.returns.addAll(parent.returns);
        return child;
    }
    private Value index(Expr e,Expr base,List<Expr> subs) {
        var result=value(base);
        for (var sub:subs) {
            result=select(e,result,key(sub));
            result.control(value(sub));
        }
        return result;
    }

    private List<Expr> arguments(Call call) {
        var args=new ArrayList<Expr>();
        var callee=call.callee() instanceof Generic g?g.target():call.callee();
        if (callee instanceof Member m) args.add(m.target());
        for (var arg:call.args()) args.add(arg.value());
        return args;
    }

    private Value call(Call call) {
        var computed=calls.remove(call);
        if(computed!=null) return computed;
        var generatedItems=generated.remove(call);
        if(generatedItems!=null) return aggregate(call,generatedItems);
        var callee=call.callee() instanceof Generic g?g.target():call.callee();
        var args=call.args().stream().map(Arg::value).toList();
        String name=callee instanceof Member m?m.name():callee instanceof Name n?n.name():"";
        if (name.equals("slice") || name.equals("fold")) {
            var all=arguments(call);
            if (all.size()==3) {
                if (name.equals("fold")) return new Value(value(all.get(1)));
                var parent=value(all.getFirst());
                if (!parent.elements.isEmpty() && key(all.get(1)) instanceof Integer lo && key(all.get(2)) instanceof Integer hi) {
                    var result=select(call,parent,new Eval.Range(lo,hi,false,1));
                    result.control(value(all.get(1)));
                    result.control(value(all.get(2)));
                    return result;
                }
            }
        }
        if (callee instanceof Member m && m.name().equals("at") && args.size()==1)
            return index(call,m.target(),args);
        if (callee instanceof Name n) {
            if (n.name().equals("at") && args.size()==2)
                return index(call,args.getFirst(),List.of(args.getLast()));
            if (n.name().equals("list") || n.name().equals("List")) return sequence(call,args);
        }
        var result=new Value(call);
        result.include(value(callee instanceof Member m?m.target():callee));
        for (var arg:args) result.include(value(arg instanceof Lambda l?l.body():arg));
        return result;
    }

    private void completed(Expr e,Value direct,Object result) {
        Expr branch=previous;
        previous=e;
        if (result instanceof Number || result instanceof Eval.Range || result instanceof String) results.put(e,result);
        else results.remove(e);
        var captured=direct==null?new Value(e):direct;
        if (direct==null) switch(e) {
            case Name ignored -> {}
            case Literal ignored -> {}
            case Unary u -> captured.include(value(u.value()));
            case Binary b -> {
                captured.include(value(b.left()));
                if (branch==b.right()) captured.include(value(b.right()));
            }
            case Member m -> captured=select(e,value(m.target()),m.name());
            case Index i -> captured=index(e,i.target(),i.indices());
            case Tuple t -> captured=sequence(e,t.items());
            case ArrayLiteral a -> captured=sequence(e,a.items());
            case Call c -> captured=call(c);
            case Generic g -> captured=new Value(value(g.target()));
            case Cast c -> captured=new Value(value(c.value()));
            case Conditional c -> {
                if(branch==c.ifTrue() || branch==c.ifFalse())captured=new Value(value(branch));
                captured.control(value(c.condition()));
            }
            case Match m -> {
                for(var arm:m.arms())if(arm.value()==branch)captured=new Value(value(branch));
                captured.control(value(m.subject()));
            }
            case Lambda l -> captured=new Value(value(l.body()));
        }
        values.put(e,captured);
    }
}
