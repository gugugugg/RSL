package dev.rsl.compiler;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.lang.*;
import dev.rsl.lang.Ast.*;
import java.util.*;
import java.util.function.Function;
import static dev.rsl.core.Json.obj;
import static dev.rsl.compiler.Sources.*;

/** Freeze ordinary expressions and pure calls beside their observation leaves.
 * Both operands are checked by SemanticChecks. Only the selected path runs in the judge. */
final class AssertionCompiler {
    private final Sources defs;
    private final Decl owner;
    private final Map<String,Decl> visible;
    private final Eval eval;
    private final Map<String,Object> constants;
    private final Function<Expr,JsonObject> probe;
    private final List<String> active=new ArrayList<>();
    private final Map<String,String> substitutions=new LinkedHashMap<>();

    AssertionCompiler(Sources defs,Decl owner,Map<String,Object> constants,Function<Expr,JsonObject> probe) {
        this.defs=defs;
        this.owner=owner;
        this.constants=new LinkedHashMap<>(constants);
        this.probe=probe;
        visible=defs.visible(owner);
        eval=new Eval(visible,owner.span().file(),defs::visible);
    }

    JsonObject compile(Expr expr) { return expression(expr,Set.of()); }

    private String specialize(String type) {
        return type==null?null:TypeText.substitute(type,substitutions::get);
    }

    private String resolved(String type) {
        String concrete=specialize(type);
        if (concrete==null || concrete.contains("$") || concrete.contains("?")) return concrete;
        return eval.resolveType(concrete,constants);
    }

    private JsonObject constant(Object v) {
        return switch(v) {
            case Pos p -> coordinates("Pos",p.x(),p.y(),p.z());
            case Eval.Vec p -> coordinates("Vec",p.x(),p.y(),p.z());
            case Eval.Point p -> coordinates("Point",p.x(),p.y(),p.z());
            case dev.rsl.space.Region region -> obj("op","region","value",region);
            case Values.Variant x -> obj("op","variant","tag",x.tag(),"args",x.items().stream().map(this::constant).toList());
            case Eval.Choice x -> obj("op","choice","type",x.type(),"tag",x.name());
            case Eval.Struct x -> {
                var fields=new JsonObject();
                var types=new JsonObject();
                x.fields().forEach((k,val)->{
                    fields.add(k,constant(val));
                    types.addProperty(k,eval.fieldType(x,k));
                });
                yield obj("op","record","type",x.type(),"fields",fields,"fieldTypes",types);
            }
            case Eval.Range range -> obj("op","const","value",Aggregates.encode(range));
            case Map<?,?> mapping -> {
                var pairs=new JsonArray();
                mapping.forEach((k,value)->pairs.add(obj("op","tuple","items",List.of(constant(k),constant(value)))));
                yield obj("op","builtin","name","Map","args",pairs);
            }
            case Set<?> members -> obj("op","set","items",members.stream().map(this::constant).toList());
            case List<?> values -> obj("op",Eval.typeOf(v).startsWith("(")?"tuple":"list","items",values.stream().map(this::constant).toList());
            default -> obj("op","const","value",Aggregates.encode(v));
        };
    }

    private JsonObject coordinates(String type,Object x,Object y,Object z) {
        return obj("op","builtin","name",type,"args",List.of(constant(x),constant(y),constant(z)));
    }

    private boolean localRoot(Expr expression,Set<String> locals) {
        while (expression instanceof Member m) expression=m.target();
        return expression instanceof Name n &&
                (locals.contains(n.name()) || constants.containsKey(n.name()) || probe.apply(n)!=null);
    }

    private JsonObject expression(Expr e,Set<String> locals) {
        if (e instanceof Name n && locals.contains(n.name())) return obj("op","local","name",n.name());
        JsonObject observation=probe.apply(e);
        if (observation!=null) return observation;
        return switch(e) {
            case Literal l -> constant(Values.literal(l));
            case Name n when n.name().equals("None") && !constants.containsKey(n.name()) ->
                    obj("op","variant","tag","None","args",List.of());
            case Name n -> {
                var d=visible.get(n.name());
                if (!constants.containsKey(n.name()) && d!=null && d.kind().equals("const"))
                    yield child(d).compile(d.target());
                yield constant(eval.eval(n,constants));
            }
            case Unary u -> obj("op","unary","operator",u.op(),"arg",expression(u.value(),locals));
            case Binary b -> obj("op",b.op(),"left",expression(b.left(),locals),"right",expression(b.right(),locals));
            case Cast c -> obj("op","cast","type",resolved(c.type()),"arg",expression(c.value(),locals));
            case Conditional c -> obj("op","select","condition",expression(c.condition(),locals),
                    "then",expression(c.ifTrue(),locals),"else",expression(c.ifFalse(),locals),
                    "type",resolved(ModuleScope.type(visible,c)));
            case Match m -> match(m,locals);
            case Member m -> {
                String prefix=SemanticChecks.path(m.target());
                boolean local=localRoot(m.target(),locals);
                var decl=local?null:visible.get(prefix);
                if (decl!=null && decl.kind().equals("enum"))
                    yield obj("op","choice","type",ModuleScope.identity(visible,decl),"tag",m.name());
                if(!local && m.target() instanceof Name n
                        && (Set.of("mc","unit","wall").contains(n.name()) || ModuleScope.module(visible,n.name())!=null
                        || visible.containsKey(n.name()))) yield constant(eval.eval(m,constants));
                yield obj("op","field","target",expression(m.target(),locals),"name",m.name());
            }
            case Index i -> obj("op","index","target",expression(i.target(),locals),"indices",items(i.indices(),locals));
            case Tuple t -> obj("op","tuple","items",items(t.items(),locals));
            case ArrayLiteral a -> obj("op","list","items",items(a.items(),locals),"type",resolved(ModuleScope.type(visible,a)));
            case Call c -> call(c,locals);
            default -> throw error(e,"TEST_EXPRESSION",defs.text(e));
        };
    }

    private List<JsonObject> items(List<Expr> list,Set<String> locals) {
        return list.stream().map(item->expression(item,locals)).toList();
    }

    private AssertionCompiler child(Decl d) {
        var next=new AssertionCompiler(defs,d,Map.of(),ignored->null);
        next.active.addAll(active);
        next.active.add(defs.canonicalName(d));
        return next;
    }

    private JsonObject match(Match m,Set<String> locals) {
        var arms=new JsonArray();
        for (var arm:m.arms()) {
            Expr pattern=arm.pattern();
            var names=new ArrayList<String>();
            if (pattern instanceof Call c) {
                pattern=c.callee();
                c.args().forEach(a->names.add(key(a.value())));
            }
            String tag=pattern instanceof Member member?member.name():pattern instanceof Literal l?l.text():key(pattern);
            var scope=new LinkedHashSet<>(locals);
            for (String name:names) if (!name.equals("_")) scope.add(name);
            arms.add(obj("tag",tag,"names",names,"value",expression(arm.value(),scope)));
        }
        return obj("op","match","subject",expression(m.subject(),locals),"arms",arms,"type",resolved(ModuleScope.type(visible,m)));
    }

    private JsonObject call(Call c, Set<String> locals) {
        String name;
        try { name=key(c); }
        catch(SyntaxError err) {
            if (!(c.callee() instanceof Member m))throw err;
            name=m.name();
        }
        var target=visible.get(name);
        var info=ModuleScope.call(visible,c);
        if (info==null) info=ModuleScope.callback(visible,c.callee());
        var supplied=new JsonArray();
        if (target!=null && Set.of("fn","record").contains(target.kind())) {
            if (active.contains(defs.canonicalName(target)))
                return obj("op","reentry","path",String.join(" -> ",active)+" -> "+defs.canonicalName(target));
            var child=child(target);
            var types=info==null?EntryBinding.generics(c):info.types();
            for (int i=0;i<target.generics().size() && i<types.size();i++) {
                String type=types.get(i);
                if(type==null)continue;
                var g=target.generics().get(i);
                type=specialize(type);
                child.substitutions.put(g.name(),type);
                if (g.type()!=null) {
                    Object value=eval.eval(Parser.parseExpression(c.span().file(),type),constants);
                    child.constants.put(g.name(),child.eval.check(value,g.type(),child.constants));
                }
            }
            for(int i=0;i<c.args().size();i++) {
                var a=c.args().get(i);
                String param=a.name()==null?target.params().get(i).name():a.name();
                supplied.add(obj("name",param,"value",expression(a.value(),locals)));
            }
            var params=new JsonArray();
            var scope=new LinkedHashSet<String>();
            for(int i=0;i<target.params().size();i++) {
                var p=target.params().get(i);
                String type=info==null||info.params().size()<=i?null:info.params().get(i);
                params.add(obj("name",p.name(),"type",type!=null?specialize(type):child.resolved(p.type()),
                        "default",p.defaultValue()==null?null:child.expression(p.defaultValue(),scope)));
                scope.add(p.name());
            }
            boolean record=target.kind().equals("record");
            String result=info!=null&&info.result()!=null?specialize(info.result())
                    :record?defs.canonicalName(target):child.resolved(target.returnType());
            return obj("op",record?"construct":"call","name",defs.canonicalName(target),"args",supplied,
                    "params",params,"result",result,"body",record?null:child.statements(target.body(),scope));
        }
        String builtin=ModuleScope.builtin(visible,name);
        Expr callee=c.callee() instanceof Generic g?g.target():c.callee();
        if (builtin==null && callee instanceof Member m) {
            supplied.add(expression(m.target(),locals));
            name=m.name();
        }
        if (Set.of("fold","filter","map","array").contains(name)) {
            for (int i=0;i<c.args().size()-1;i++) supplied.add(expression(c.args().get(i).value(),locals));
            var last=c.args().getLast().value();
            int arity=name.equals("fold")?2:1;
            List<String> names;
            Expr body;
            if (last instanceof Lambda fn) {
                names=fn.names();
                body=fn.body();
            } else if (name.equals("array")) {
                names=List.of("$index");
                body=last;
            } else {
                names=arity==2?List.of("$acc","$item"):List.of("$item");
                var args=names.stream().map(k->new Arg(null,new Name(k,last.span()),last.span())).toList();
                body=new Call(last,args,last.span());
            }
            var scope=new LinkedHashSet<>(locals);
            scope.addAll(names);
            return obj("op","iterate","name",name,"args",supplied,"names",names,"body",expression(body,scope));
        }
        for (var a:c.args()) supplied.add(expression(a.value(),locals));
        if (Set.of("Ok","Err","Some","None").contains(name))return obj("op","variant","tag",name,"args",supplied);
        var types=EntryBinding.generics(c);
        if (supplied.size()==1 && (types.size()==1 && name.equals("Bits") ||
                types.isEmpty() && name.matches("U?Int(8|16|32|64)?|BigInt|Float(32|64)?")))
            return obj("op","cast","type",resolved(dev.rsl.core.TypeText.compose(name,types)),"arg",supplied.get(0));
        if (name.equals("tryAs") && types.size()==1) return obj("op","tryAs","type",resolved(types.getFirst()),"arg",supplied.get(0));
        var value=obj("op","builtin","name",builtin==null?name:builtin,"args",supplied);
        if (Set.of("Pos","Vec","Size","Point").contains(name) && c.args().stream().anyMatch(a->a.name()!=null)) {
            var axes=new JsonArray();
            for (int i=0;i<c.args().size();i++) {
                String axis=c.args().get(i).name();
                axes.add(axis==null?i:"xyz".indexOf(axis));
            }
            value.add("axes",axes);
        }
        if (!types.isEmpty() && Set.of("Map","Set","List").contains(name))
            return obj("op","coerce","type",resolved(dev.rsl.core.TypeText.compose(name,types)),"arg",value);
        return value;
    }

    /** Store the syntax of each selector. Only a reached assignment evaluates its indices. */
    String writePath(Expr target,Set<String> locals,JsonArray steps) {
        return switch(target) {
            case Name n -> n.name();
            case Member m -> {
                String root=writePath(m.target(),locals,steps);
                steps.add(obj("field",m.name()));
                yield root;
            }
            case Index index -> {
                String root=writePath(index.target(),locals,steps);
                for (Expr key:index.indices()) steps.add(obj("index",expression(key,locals)));
                yield root;
            }
            default -> throw error(target,"TEST_FUNCTION","需要可写的变量、记录字段或下标");
        };
    }

    private JsonArray statements(List<Stmt> statements,Set<String> outer) {
        var locals=new LinkedHashSet<>(outer);
        var body=new JsonArray();
        for (var s:statements) {
            switch (s) {
                case Return r -> body.add(obj("op","return","value",expression(r.value(),locals)));
                case Binding b -> {
                    String type=b.type()!=null?b.type():ModuleScope.type(visible,b.value());
                    body.add(obj("op","bind","name",b.name(),"type",resolved(type),"value",expression(b.value(),locals)));
                    locals.add(b.name());
                }
                case Assign a -> {
                    var steps=new JsonArray();
                    String root=writePath(a.target(),locals,steps);
                    var assign=obj("op","assign","name",root,"value",expression(a.value(),locals));
                    if (!steps.isEmpty()) assign.add("path",steps);
                    body.add(assign);
                }
                case If i -> body.add(obj("op","if","condition",expression(i.condition(),locals),
                        "then",statements(i.thenBody(),locals),"else",statements(i.elseBody(),locals)));
                case For f -> {
                    var loop=new LinkedHashSet<>(locals);
                    loop.add(f.name());
                    body.add(obj("op","for","name",f.name(),"items",expression(f.iterable(),locals),"body",statements(f.body(),loop)));
                }
                default -> throw error(s,"TEST_FUNCTION",defs.text(s));
            }
        }
        return body;
    }
}
