package dev.rsl.lang;

import dev.rsl.lang.Ast.*;
import java.util.function.Function;
import java.util.*;
import java.util.stream.Stream;

/** Only constants that specialize a public type participate in the handle type. */
public final class PublicParameters {
    private PublicParameters() {}

    public static List<String> of(Decl body,Function<Decl,Map<String,Decl>> scopes) {
        return parameters(scopes,body,Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private static List<String> parameters(Function<Decl,Map<String,Decl>> scopes,Decl body,Set<Decl> active) {
        if(body.params().isEmpty() && body.generics().isEmpty() || !active.add(body))return List.of();
        var used=new HashSet<String>();
        var bindings=new HashMap<String,Set<String>>();
        var shapes=new HashMap<String,Set<String>>();
        for(var p:body.params())if(p.type()!=null && p.type().contains("Instance<"))
            shapes.put(p.name(),names(p.type(),bindings));
        collect(scopes,body,body.body(),active,used,bindings,shapes);
        active.remove(body);
        return Stream.concat(body.generics().stream(),body.params().stream()).map(Param::name)
                .filter(used::contains).toList();
    }

    private static void collect(Function<Decl,Map<String,Decl>> scopes,Decl body,List<Stmt> statements,Set<Decl> active,Set<String> used,
                                Map<String,Set<String>> bindings,Map<String,Set<String>> shapes) {
        for(var stmt:statements) {
            if(stmt instanceof Port p)used.addAll(names(p.type(),bindings));
            else if(stmt instanceof Block b && Set.of("readonly","pub","generate").contains(b.kind()))
                collect(scopes,body,b.body(),active,used,new HashMap<>(bindings),new HashMap<>(shapes));
            else if(scopes!=null && stmt instanceof Binding b) {
                var shape=shape(scopes,body,b.value(),active,bindings,shapes);
                bindings.put(b.name(),names(b.value(),bindings));
                shapes.put(b.name(),shape);
            } else if(scopes!=null && stmt instanceof Assign a && a.target() instanceof Name n && bindings.containsKey(n.name())) {
                var shape=shape(scopes,body,a.value(),active,bindings,shapes);
                bindings.put(n.name(),names(a.value(),bindings));
                shapes.put(n.name(),shape);
            } else if(scopes!=null && stmt instanceof Place p && (p.alias()!=null || p.instance() instanceof Call)) {
                String alias=p.alias()!=null?p.alias():path(p.instance());
                shapes.put(alias,shape(scopes,body,p.instance(),active,bindings,shapes));
            } else if(scopes!=null && stmt instanceof Expose e) {
                Expr target=e.target();
                if(target instanceof Index i && i.target() instanceof Member) {
                    // An explicit slice has its own public width. A single lane is always scalar.
                    for(var idx:i.indices())if(idx instanceof Binary b && Set.of("..=","..<","step").contains(b.op()))
                        used.addAll(names(idx,bindings));
                } else used.addAll(shape(scopes,body,target,active,bindings,shapes));
            } else if(stmt instanceof If test) {
                collect(scopes,body,test.thenBody(),active,used,new HashMap<>(bindings),new HashMap<>(shapes));
                collect(scopes,body,test.elseBody(),active,used,new HashMap<>(bindings),new HashMap<>(shapes));
            } else if(stmt instanceof For loop)
                collect(scopes,body,loop.body(),active,used,new HashMap<>(bindings),new HashMap<>(shapes));
        }
    }

    // Follow the contract through a wrapper's placements. A delay argument that never
    // reaches a public width must not make otherwise compatible lanes heterogeneous.
    private static Set<String> shape(Function<Decl,Map<String,Decl>> scopes,Decl body,Expr expression,Set<Decl> active,
                                     Map<String,Set<String>> bindings,Map<String,Set<String>> shapes) {
        if(expression instanceof Member m)return shape(scopes,body,m.target(),active,bindings,shapes);
        if(expression instanceof Index i)return shape(scopes,body,i.target(),active,bindings,shapes);
        if(expression instanceof Name n)return shapes.getOrDefault(n.name(),Set.of());
        if(expression instanceof Lambda l)return shape(scopes,body,l.body(),active,bindings,shapes);
        var used=new HashSet<String>();
        if(expression instanceof ArrayLiteral array)
            for(var child:array.items())used.addAll(shape(scopes,body,child,active,bindings,shapes));
        if(expression instanceof Conditional c) {
            used.addAll(shape(scopes,body,c.ifTrue(),active,bindings,shapes));
            used.addAll(shape(scopes,body,c.ifFalse(),active,bindings,shapes));
        }
        if(!(expression instanceof Call call))return used;
        String key=path(call);
        if(key.equals("array") && call.args().size()==2)
            return shape(scopes,body,call.args().getLast().value(),active,bindings,shapes);
        var child=scopes.apply(body).get(key);
        if(child==null || !Set.of("structure","component","machine","redstone").contains(child.kind()))return used;
        var publicNames=parameters(scopes,child,active);
        for(int i=0;i<call.args().size();i++) {
            var arg=call.args().get(i);
            String name=arg.name()!=null?arg.name():i<child.params().size()?child.params().get(i).name():null;
            if(name!=null && publicNames.contains(name))used.addAll(names(arg.value(),bindings));
        }
        if(call.callee() instanceof Generic generic) {
            for(int i=0;i<Math.min(child.generics().size(),generic.types().size());i++)
                if(publicNames.contains(child.generics().get(i).name()))used.addAll(names(generic.types().get(i),bindings));
        }
        return used;
    }

    private static String path(Expr expr) {
        return switch(expr) {
            case Name n -> n.name();
            case Member m -> path(m.target())+"."+m.name();
            case Generic g -> path(g.target());
            case Call c -> path(c.callee());
            default -> "";
        };
    }

    private static Set<String> names(Expr expr,Map<String,Set<String>> bindings) {
        var names=new HashSet<String>();
        collectNames(expr,bindings,names);
        return names;
    }

    private static void collectNames(Expr expr,Map<String,Set<String>> bindings,Set<String> names) {
        switch(expr) {
            case null -> {}
            case Literal ignored -> {}
            case Name n -> names.addAll(bindings.getOrDefault(n.name(),Set.of(n.name())));
            case Member m -> collectNames(m.target(),bindings,names);
            case Index i -> {
                collectNames(i.target(),bindings,names);
                i.indices().forEach(x->collectNames(x,bindings,names));
            }
            case Unary u -> collectNames(u.value(),bindings,names);
            case Binary b -> { collectNames(b.left(),bindings,names); collectNames(b.right(),bindings,names); }
            case Conditional c -> {
                collectNames(c.condition(),bindings,names);
                collectNames(c.ifTrue(),bindings,names);
                collectNames(c.ifFalse(),bindings,names);
            }
            case Cast c -> collectNames(c.value(),bindings,names);
            case Call c -> c.args().forEach(a->collectNames(a.value(),bindings,names));
            case Generic g -> g.types().forEach(t->names.addAll(names(t,bindings)));
            case Tuple t -> t.items().forEach(x->collectNames(x,bindings,names));
            case ArrayLiteral a -> a.items().forEach(x->collectNames(x,bindings,names));
            case Match m -> {
                collectNames(m.subject(),bindings,names);
                m.arms().forEach(a->collectNames(a.value(),bindings,names));
            }
            case Lambda l -> {
                var inner=new HashMap<>(bindings);
                l.names().forEach(n->inner.put(n,Set.of()));
                collectNames(l.body(),inner,names);
            }
        }
    }

    private static Set<String> names(String text,Map<String,Set<String>> bindings) {
        var names=new HashSet<String>();
        for(var token:Lexer.lex("<type>",text))
            if(token.kind()==Lexer.Kind.ID)names.addAll(bindings.getOrDefault(token.text(),Set.of(token.text())));
        return names;
    }
}
