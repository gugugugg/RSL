package dev.rsl.logic;

import dev.rsl.core.Semantics;
import dev.rsl.lang.Ast.*;
import dev.rsl.lang.Eval;
import dev.rsl.lang.Values;

import java.math.BigInteger;
import java.util.*;

import static dev.rsl.logic.Synthesizer.error;

/** Specialize generation expressions before lowering wires. A selector with a wire test retains both arms. */
final class LogicExpansion {
    private Eval eval;
    private boolean wordBuiltin;
    private final Map<String,Object> constants;
    private final List<Stmt> body=new ArrayList<>();
    final List<LogicOrigins.Binding> declarations=new ArrayList<>();
    private int serial;

    LogicExpansion(Eval eval,Map<String,Object> constants) {
        this.eval=eval;
        this.constants=constants;
    }

    private Object constantRead(Expr e,Map<String,Object> vars) {
        Call call=(Call)e;
        checkRead(call);
        Expr source=call.args().getFirst().value(), address=call.args().get(1).value();
        Expr fallback=call.args().getLast().value();
        List<?> words=words(eval.eval(source,vars),source);
        if (!(eval.eval(address,vars) instanceof Values.Bits index))
            throw error(address,"WORD_ADDRESS 地址须为已定宽的 Bits<A>");
        String type=Eval.typeOf(words.getFirst());
        Object other;
        try { other=eval.check(eval.eval(fallback,vars),type); }
        catch (IllegalArgumentException bad) { throw error(fallback,"WORD_FALLBACK 需要 "+type+"，"+bad.getMessage()); }
        return index.value().compareTo(BigInteger.valueOf(words.size()))<0?words.get(index.value().intValueExact()):other;
    }

    static List<?> words(Object value,Node where) {
        if (!(value instanceof List<?> rows) || rows.isEmpty() || !Eval.base(Eval.typeOf(value)).equals("Array")
                || !(rows.getFirst() instanceof Values.Bits first)
                || rows.stream().anyMatch(item -> !(item instanceof Values.Bits word) || first.width()!=word.width()))
            throw error(where,"WORD_TABLE 需要正长度且逐字同宽的 Array<Bits<W>, D>");
        return rows;
    }

    private static void checkRead(Call call) {
        if (call.args().size()!=3 || call.args().stream().anyMatch(arg->arg.name()!=null))
            throw error(call,"ARGUMENT readWord 依次接受字表、地址、后备值");
    }

    Block expand(Block logic,Set<String> ports) {
        if (Semantics.isV4()) {
            Eval local=eval.forLogic(logic,constants,this::constantRead);
            wordBuiltin=local!=eval;
            eval=local;
        }
        var frame=new Frame();
        for(String p:ports)frame.wires.put(p,p);
        frame.statements(logic.body(),body);
        return new Block("logic",null,List.copyOf(body),logic.span());
    }

    private final class Frame {
        final Map<String,Object> vars;
        final Map<String,String> wires;
        final Set<String> locals=new HashSet<>();
        final List<LogicOrigins.Index> indices;
        final boolean nested;

        Frame() {
            vars=new LinkedHashMap<>(constants);
            wires=new LinkedHashMap<>();
            indices=List.of();
            nested=false;
        }
        Frame(Frame parent) { this(parent,parent.indices); }
        Frame(Frame parent,List<LogicOrigins.Index> indices) {
            vars=new LinkedHashMap<>(parent.vars);
            wires=new LinkedHashMap<>(parent.wires);
            this.indices=indices;
            nested=true;
        }

        String declare(Binding b) {
            if(!locals.add(b.name()) || !nested && (wires.containsKey(b.name()) || vars.containsKey(b.name())))
                throw error(b,"DUPLICATE "+b.name());
            String id=nested?b.name()+"$"+serial++:b.name();
            if(Semantics.isV4())declarations.add(new LogicOrigins.Binding(b,id,indices,null));
            wires.put(b.name(),id);
            vars.remove(b.name());
            return id;
        }
        void statements(List<Stmt> statements,List<Stmt> out) {
            for(var s:statements)if(s instanceof Binding b && b.kind().equals("state"))declare(b);
            for(var s:statements)switch(s) {
                case Binding b -> {
                    if(b.kind().equals("state")) {
                        if(wired(b.value()))throw error(b,"REGISTER_INIT 初始值需要已定常量");
                        String type=declaredType(b);
                        Expr value;
                        if(type!=null && Eval.base(type).equals("Array")) {
                            if (!Semantics.isV4()) throw error(b,"REGISTER_TYPE 状态字阵列需要 "+Semantics.V4);
                            var rows=words(eval.binding(b,vars),b.value());
                            var items=new ArrayList<Expr>();
                            for (int i=0;i<rows.size();i++) {
                                Span span=b.value() instanceof ArrayLiteral a?a.items().get(i).span():b.value().span();
                                items.add(constant(rows.get(i),span));
                            }
                            value=new ArrayLiteral(List.copyOf(items),b.value().span());
                        } else value=expr(b.value());
                        out.add(new Binding(b.kind(),wires.get(b.name()),type,value,b.span()));
                    } else if(Set.of("let","const").contains(b.kind()) && !wired(b.value())) {
                        Object value=eval.binding(b,vars);
                        if(!locals.add(b.name()) || !nested && (wires.containsKey(b.name()) || vars.containsKey(b.name())))
                            throw error(b,"DUPLICATE "+b.name());
                        wires.remove(b.name());
                        vars.put(b.name(),value);
                        if(Semantics.isV4())declarations.add(new LogicOrigins.Binding(b,null,indices,value));
                    } else if(b.kind().equals("let")) {
                        Expr value=expr(b.value());
                        String type=declaredType(b);
                        String id=declare(b);
                        body.add(new Binding("let",id,type,value,b.span()));
                    } else throw error(b,"LOGIC_BINDING "+b.kind()+" 不能依赖线路");
                }
                case Assign a -> out.add(new Assign(target(a.target()),expr(a.value()),a.span()));
                case If c -> {
                    boolean take=Values.bool(generation(c.condition()));
                    new Frame(this).statements(take?c.thenBody():c.elseBody(),out);
                }
                case For f -> {
                    Object values=generation(f.iterable());
                    if(values instanceof Map<?,?> m)values=m.keySet();
                    if(!(values instanceof Iterable<?> series))throw error(f,"ITERABLE 需要有限集合");
                    int ordinal=0;
                    for(Object item:series) {
                        var path=indices;
                        if(Semantics.isV4()) {
                            var nested=new ArrayList<>(indices);
                            nested.add(new LogicOrigins.Index(f.name(),ordinal++,LogicOrigins.display(item)));
                            path=List.copyOf(nested);
                        }
                        var child=new Frame(this,path);
                        child.wires.remove(f.name());
                        child.vars.put(f.name(),item);
                        child.locals.add(f.name());
                        child.statements(f.body(),out);
                    }
                }
                case Block b when b.kind().equals("generate") -> new Frame(this).statements(b.body(),out);
                case Block b when Set.of("on","timing").contains(b.kind()) -> {
                    var rows=new ArrayList<Stmt>();
                    new Frame(this).statements(b.body(),rows);
                    out.add(new Block(b.kind(),expr(b.subject()),List.copyOf(rows),b.span()));
                }
                default -> throw error(s,"LOGIC_STATEMENT 该语句不能生成逻辑网络");
            }
        }

        private String declaredType(Binding b) {
            return b.type()==null?null:eval.resolveType(b.type(),vars);
        }

        private Expr target(Expr e) {
            if(e instanceof Name n)return new Name(wires.getOrDefault(n.name(),n.name()),n.span());
            if(e instanceof Index i)return new Index(target(i.target()),i.indices().stream().map(this::expr).toList(),i.span());
            throw error(e,"LOGIC_TARGET 需要已声明的端口或状态");
        }
        private Object generation(Expr e) {
            if(wired(e))throw error(e,"LOGIC_STAGE 生成条件和下标不能依赖运行线路");
            return eval.eval(e,vars);
        }
        private boolean wired(Expr e) {
            return switch(e) {
                case null -> false;
                case Literal ignored -> false;
                case Name n -> wires.containsKey(n.name());
                case Unary u -> wired(u.value());
                case Binary b -> wired(b.left()) || wired(b.right());
                case Conditional c -> wired(c.condition()) || wired(c.ifTrue()) || wired(c.ifFalse());
                case Member m -> wired(m.target());
                case Index i -> wired(i.target()) || i.indices().stream().anyMatch(this::wired);
                case Call c -> wired(c.callee()) || c.args().stream().anyMatch(a->wired(a.value()));
                case Cast c -> wired(c.value());
                case Generic g -> wired(g.target());
                case Tuple t -> t.items().stream().anyMatch(this::wired);
                case ArrayLiteral a -> a.items().stream().anyMatch(this::wired);
                case Lambda l -> wired(l.body());
                case Match m -> wired(m.subject()) || m.arms().stream().anyMatch(a->wired(a.value()));
            };
        }

        private Expr expr(Expr e) {
            if(e instanceof Literal)return e;
            if(e instanceof Tuple t)return new Tuple(t.items().stream().map(this::expr).toList(),t.span());
            if(e instanceof Conditional c && !wired(c.condition()))
                return expr(Values.bool(generation(c.condition())) ? c.ifTrue() : c.ifFalse());
            if(!wired(e))return constant(eval.eval(e,vars),e.span());
            if(e instanceof Call c && c.callee() instanceof Name n && n.name().equals("readWord")) {
                if(!wordBuiltin || vars.containsKey(n.name()) || wires.containsKey(n.name()))
                    throw error(c,"PHASE 不能将线路传入普通调用 "+n.name());
                checkRead(c);
            }
            return switch(e) {
                case Name n -> new Name(wires.get(n.name()),n.span());
                case Unary u -> new Unary(u.op(),expr(u.value()),u.span());
                case Binary b -> new Binary(b.op(),expr(b.left()),expr(b.right()),b.span());
                case Conditional c -> new Conditional(expr(c.condition()),expr(c.ifTrue()),expr(c.ifFalse()),c.span());
                case Index i -> new Index(expr(i.target()),i.indices().stream().map(this::expr).toList(),i.span());
                case Call c when c.callee() instanceof Generic g && g.target() instanceof Name n
                        && n.name().equals("Bits") && g.types().size()==1 && c.args().size()==1 ->
                        new Cast(expr(c.args().getFirst().value()),eval.resolveType("Bits<"+g.types().getFirst()+">",vars),c.span());
                case Call c -> new Call(c.callee(),c.args().stream().map(a->new Arg(a.name(),expr(a.value()),a.span())).toList(),c.span());
                case Cast c -> new Cast(expr(c.value()),eval.resolveType(c.type(),vars),c.span());
                default -> throw error(e,"LOGIC_OPERATOR 需要先采样或显式可综合原语");
            };
        }
    }

    private Name constant(Object value,Span span) {
        String id="$constant"+serial++;
        constants.put(id,value);
        return new Name(id,span);
    }
}
