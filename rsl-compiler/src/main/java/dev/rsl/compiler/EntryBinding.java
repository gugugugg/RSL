package dev.rsl.compiler;

import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import dev.rsl.core.*;
import dev.rsl.core.Blueprint.Source;
import dev.rsl.lang.*;
import dev.rsl.lang.Ast.*;
import java.util.*;
import static dev.rsl.compiler.Sources.*;

/** A test header is a call in its declaring module, including its lexical and generic arguments. */
record EntryBinding(Decl caller, Decl target, List<Arg> arguments, List<String> types,
                    Map<String,Object> scope, Map<String,Source> origins, Map<String,Arg> specified,
                    Map<String,Object> supplied, Map<String,Object> testValues, Map<String,Source> testOrigins) {

    static EntryBinding create(Sources defs, Decl target, Decl test, Map<String,Object> supplied,
                               Map<String,Source> locations, Map<String,Object> testParameters, Map<String,Source> testLocations) {
        var scope = new LinkedHashMap<String,Object>();
        var testOrigins = new LinkedHashMap<String,Source>();
        var specified = new LinkedHashMap<String,Arg>();
        var args = new ArrayList<Arg>();
        List<String> types = List.of();
        if (test != null) {
            if (!test.kind().equals("testbench")) throw error(test,"TEST",test.name());
            if (defs.resolve(test,key(test.target()),test.target()) != target)
                throw error(test.target(),"WRONG_TARGET","测试目标与入口 "+defs.name(target)+" 不同");
            scope.putAll(bindTest(defs,test,testParameters,testLocations,testOrigins));
            if (test.target() instanceof Call call) {
                args.addAll(call.args());
                types = generics(call);
                for (int i=0;i<args.size();i++) {
                    var a=args.get(i);
                    String name=a.name();
                    if (name==null && i<target.params().size()) name=target.params().get(i).name();
                    if (name!=null) specified.put(name,a);
                }
            }
        } else if (!testParameters.isEmpty()) throw error(target,"TEST","缺少测试入口");
        Map<String,Object> testValues = new LinkedHashMap<>(scope);
        var origins = new LinkedHashMap<String,Source>();
        for (var arg:specified.entrySet()) {
            if (!(arg.getValue().value() instanceof Name ref)) continue;
            Source value=testOrigins.get(ref.name());
            if (value==null) continue;
            var chain=new ArrayList<>(value.chain());
            chain.add("test-target "+ref.span().location()+" -> "+arg.getKey());
            origins.put(arg.getKey(),new Source(value.file(),value.line(),value.column(),value.start(),value.end(),
                    value.path(),value.reason(),chain));
        }
        for (var entry:supplied.entrySet()) {
            String name = entry.getKey();
            var src = locations.getOrDefault(name,new Source("parameters",1,1,0,0,name,"parameter",List.of(name)));
            var span = new Span(src.file(),src.start(),src.end(),src.line(),src.column(),src.line(),
                    src.column()+src.end()-src.start());
            if (specified.containsKey(name)) {
                var chain = new ArrayList<>(src.chain());
                chain.add("test-target "+specified.get(name).span().location());
                src = new Source(src.file(),src.line(),src.column(),src.start(),src.end(),name,src.reason(),chain);
            } else {
                String symbol = "$input."+name;
                args.add(new Arg(name,new Name(symbol,span),span));
                scope.put(symbol,entry.getValue());
            }
            origins.put(name,src);
        }
        return new EntryBinding(test==null?target:test,target,args,types,scope,origins,specified,supplied,testValues,testOrigins);
    }

    private static Map<String,Object> bindTest(Sources defs,Decl test,Map<String,Object> values,
                                                Map<String,Source> locations,Map<String,Source> origins) {
        var args=new ArrayList<Arg>();
        for (String k:values.keySet()) {
            var src=locations.getOrDefault(k,new Source("testParameters",1,1,0,0,k,"parameter",List.of(k)));
            var span=new Span(src.file(),src.start(),src.end(),src.line(),src.column(),src.line(),
                    src.column()+src.end()-src.start());
            args.add(new Arg(k,new Name(k,span),span));
            origins.put(k,src);
        }
        var sites=new LinkedHashMap<String,Span>();
        var bound=new Eval(defs.visible(test),test.span().file(),defs::visible)
                .bind(test,args,values,List.of(),test.span(),sites);
        sites.forEach((name,site)->origins.putIfAbsent(name,new Source(site.file(),site.line(),site.column(),
                site.start(),site.end(),name,"default",List.of(defs.name(test),name))));
        return bound;
    }

    EntryBinding withTypes(List<String> explicit) {
        if (explicit.isEmpty()) return this;
        return new EntryBinding(caller,target,arguments,List.copyOf(explicit),scope,origins,specified,supplied,testValues,testOrigins);
    }

    static JsonObject declarations(Decl decl) {
        var names=new JsonObject();
        for (Param param:decl.params()) names.add(param.name(),Json.GSON.toJsonTree(param.span()));
        return names;
    }

    static JsonArray typeValues(Decl decl,Map<String,Object> bound) {
        var result=new JsonArray();
        for (Param generic:decl.generics()) result.add(Eval.spelling(bound.get(generic.name())));
        return result;
    }

    static List<String> generics(Expr ref) {
        if (ref instanceof Call c) ref = c.callee();
        return ref instanceof Generic g ? g.types() : List.of();
    }

    /** Duplicate CLI constraints assert the header value. They never overwrite a frozen input. */
    void confirm(Sources defs,Map<String,Object> bound) {
        var targetEval=new Eval(defs.visible(target),target.span().file(),defs::visible);
        for (var entry:specified.entrySet()) {
            String name=entry.getKey();
            if (!supplied.containsKey(name)) continue;
            var p=target.params().stream().filter(param->param.name().equals(name)).findFirst().orElseThrow();
            Object value=targetEval.check(supplied.get(name),p.type(),bound);
            if (!Objects.equals(value,bound.get(name)))
                throw error(entry.getValue(),"TARGET_PARAMETER_CONFLICT",origins.get(name).file()+" 中的 "+name+" 与测试头实参不同");
        }
    }

    boolean editable(Sources defs,Set<String> permissions,String param) {
        return permissions.contains(param) || permissions.contains(target.name()+"."+param)
                || permissions.contains(defs.name(target)+"."+param);
    }

    /** Attaching a new workspace test to an existing candidate cannot change that candidate. */
    void checkSelected(Sources defs,Blueprint machine,Set<String> editable) {
        if (machine==null || target.generics().isEmpty() && specified.keySet().stream().allMatch(k->editable(defs,editable,k))) return;
        var input=new Eval(defs.visible(caller),caller.span().file(),defs::visible);
        var declared=input.bind(target,arguments,scope,types,caller.target().span(),null);
        if (!target.generics().isEmpty() && !typeValues(target,declared).equals(machine.metadata().get("typeArguments")))
            throw error(caller.target(),"FIXED_PARAMETER","所选蓝图中的泛型实参与当前测试头不同");
        var expected=values(declared,target.params(),null);
        var selected=machine.metadata().getAsJsonObject("parameters");
        for (var item:specified.entrySet()) {
            String param=item.getKey();
            if (editable(defs,editable,param)) continue;
            if (selected==null || !expected.get(param).equals(selected.get(param)))
                throw error(item.getValue(),"FIXED_PARAMETER","所选蓝图中的 "+param+" 与当前测试头不同");
        }
    }

    static JsonObject values(Map<String,Object> parameters, List<Param> signature, JsonObject expanded) {
        var result = new JsonObject();
        for (Param p:signature) {
            Object v = parameters.get(p.name());
            if (v == null) continue;
            var encoded=JsonInput.freeze(v);
            if (encoded!=null) result.add(p.name(),encoded);
            else if (expanded!=null && expanded.has(p.name())) result.add(p.name(),expanded.get(p.name()).deepCopy());
            else result.add(p.name(),Json.GSON.toJsonTree(v));
        }
        return result;
    }
}
