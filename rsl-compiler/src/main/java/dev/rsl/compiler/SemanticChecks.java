package dev.rsl.compiler;

import dev.rsl.lang.Ast.*;
import dev.rsl.lang.Eval;
import dev.rsl.lang.ModuleScope;
import dev.rsl.lang.Parser;
import dev.rsl.lang.SyntaxError;
import dev.rsl.lang.Values;
import dev.rsl.core.Semantics;
import dev.rsl.logic.PortContracts;
import java.util.*;

import static dev.rsl.compiler.SemanticType.*;
import static dev.rsl.compiler.SemanticType.Stage.*;
import static dev.rsl.compiler.Sources.error;

/**
 * Checks the source graph before expansion. Walks both arms but does not evaluate either:
 * concrete values, physical ownership and actual construction cycles belong to expansion.
 */
final class SemanticChecks {
    private final Sources sources;
    private final Map<Decl,Signature> signatures=new IdentityHashMap<>();
    private final Deque<Decl> checking=new ArrayDeque<>();
    private final Map<SemanticType,Scope> parts=new IdentityHashMap<>();
    private final SemanticBuiltins builtins=new SemanticBuiltins(this);
    private final StaticArguments staticArguments=new StaticArguments();
    private Expr transientMaterial;
    private final Expr supplementedTarget;
    private final Set<String> supplied;

    private SemanticChecks(Sources sources, Expr target, Set<String> supplied) {
        this.sources=sources;
        this.supplementedTarget=target;
        this.supplied=supplied;
    }
    static void check(Sources sources, Decl root) { check(sources,List.of(root)); }
    static void check(Sources sources, Collection<Decl> roots) {
        var checks=new SemanticChecks(sources,null,Set.of());
        for (Decl root:roots) checks.visit(root,root);
        checks.staticArguments.check();
    }
    /** Only this invocation of the selected test target can obtain missing inputs from the CLI. */
    static void checkTest(Sources sources, Decl bench, Set<String> supplied) {
        var checks=new SemanticChecks(sources,bench.target(),supplied);
        checks.visit(bench,bench);
        checks.staticArguments.check();
    }

    enum Phase {
        VALUE, BUILD, LOGIC, EDGE, TIMING, ENVIRONMENT, REQUIRE, GOAL, TEST, SETUP, TIMELINE, TEARDOWN, PLAYER, PATCH, INVENTORY;
        boolean logic() { return this==LOGIC || this==EDGE; }
        boolean trial() { return this==SETUP || this==TIMELINE || this==TEARDOWN || this==PLAYER; }
    }

    private record Symbol(Node site, String kind, SemanticType type) {}

    static final class Scope {
        final Decl owner;
        final Scope parent;
        final Phase phase;
        final Map<String,Symbol> locals=new LinkedHashMap<>();
        final Map<String,Object> constants=new HashMap<>();
        final Set<SemanticType> fixedInstances=Collections.newSetFromMap(new IdentityHashMap<>());
        private Map<String,Symbol> updates;
        final Map<String,SemanticType> typeParams;
        final Map<String,Binding> pending=new LinkedHashMap<>();
        final Deque<String> resolving=new ArrayDeque<>();
        boolean sizeKnown;
        boolean assertion;

        Scope(Decl owner) {
            this.owner=owner;
            parent=null;
            typeParams=new LinkedHashMap<>();
            phase=switch (owner.kind()) {
                case "structure","redstone","machine","component","impl" -> Phase.BUILD;
                case "environment" -> Phase.ENVIRONMENT;
                case "testbench" -> Phase.TEST;
                default -> Phase.VALUE;
            };
        }
        Scope(Scope parent, Phase phase) {
            this.owner=parent.owner;
            this.parent=parent;
            this.phase=phase;
            this.typeParams=parent.typeParams;
            sizeKnown=parent.sizeKnown;
            assertion=parent.assertion;
        }
        Scope nested() { return new Scope(this,phase); }
        boolean fixed(SemanticType instance) {
            for (Scope s=this;s!=null;s=s.parent) if (s.fixedInstances.contains(instance)) return true;
            return false;
        }
        Scope branch() {
            Scope child=nested();
            child.updates=new LinkedHashMap<>();
            return child;
        }
        void join(SemanticType control) {
            updates.forEach((key,item) -> parent.update(key,parent.lookup(key).type.viewOf(item.type).depend(control)));
        }
        Symbol lookup(String name) {
            for (Scope s=this;s!=null;s=s.parent) {
                Symbol item=s.locals.get(name);
                if (item==null && s.updates!=null) item=s.updates.get(name);
                if (item!=null) return item;
            }
            return null;
        }
        Object known(String name) {
            for (Scope s=this;s!=null;s=s.parent)
                if (s.locals.containsKey(name)) return s.constants.get(name);
            return null;
        }
        /** Add proven integer arguments to this lexical scope without shadowing loop variables. */
        Scope withArguments(Map<String,SemanticType> bindings) {
            Scope result=nested();
            bindings.forEach((name,value)->{
                Symbol symbol=lookup(name);
                if (symbol!=null && symbol.site instanceof Param && symbol.type.integer() && value.name.matches("#-?[0-9]+")) {
                    result.locals.put(name,symbol);
                    result.constants.put(name,new Values.IntLiteral(new java.math.BigInteger(value.name.substring(1))));
                }
            });
            return result;
        }
        boolean positive(String name) {
            Symbol symbol=lookup(name);
            if (symbol==null || !symbol.type.integer()) return false;
            String range=symbol.type.range;
            return range.matches("\\[[1-9][0-9]*\\.\\..*");
        }
        void bind(String name, SemanticType t, Node site, String kind) {
            Symbol old=locals.putIfAbsent(name,new Symbol(site,kind,t));
            if (old!=null) throw error(site,"DUPLICATE",name+" 已在 "+old.site.span().location()+" 声明");
        }
        void update(String name, SemanticType t) {
            for (Scope scope=this;scope!=null;scope=scope.parent) {
                Symbol old=scope.locals.get(name);
                if (old==null && scope.updates!=null) {
                    old=scope.lookup(name);
                    scope.updates.put(name,new Symbol(old.site,old.kind,t));
                    return;
                }
                if (old==null) continue;
                scope.locals.put(name,new Symbol(old.site,old.kind,t));
                return;
            }
        }
        void need(Node site, Phase... expected) {
            for (Phase allowed:expected) if (phase==allowed) return;
            throw error(site,"PHASE",phase+" 阶段不允许此操作，需要 "+Arrays.toString(expected));
        }
        void trial(Node site) {
            if (!phase.trial()) throw error(site,"PHASE","仅试验或玩家脚本可访问世界，当前为 "+phase);
        }
    }

    private static final class Signature {
        final Scope scope;
        final Map<String,SemanticType> params=new LinkedHashMap<>();
        final Map<String,SemanticType> defaults=new LinkedHashMap<>();
        final Map<String,Symbol> members=new LinkedHashMap<>();
        final List<WordRead> wordReads=new ArrayList<>();
        final List<WordIndex> wordIndices=new ArrayList<>();
        SemanticType result;
        boolean complete;
        Signature(Decl d) { scope=new Scope(d); }
        void checkWords(Map<String,SemanticType> bindings) {
            for (var read:wordReads) read.specialize(bindings);
            for (var index:wordIndices) index.specialize(bindings);
        }
        void actualWords(Map<String,Object> arguments) {
            var bindings=new LinkedHashMap<String,SemanticType>();
            scope.locals.forEach((name,symbol)->{
                if (symbol.type.integer() && arguments.get(name) instanceof Number value)
                    bindings.put(name,length(Values.whole(value).toString()));
            });
            checkWords(bindings);
        }
    }

    private Signature visit(Decl d, Node site) {
        sources.referenced(checking.peekLast(),d);
        Signature known=signatures.get(d);
        if (known!=null) {
            if (!known.complete && Set.of("type","record","environment").contains(d.kind())) {
                var path=new ArrayList<String>();
                boolean cycle=false;
                for (Decl item:checking) {
                    if (item==d) cycle=true;
                    if (cycle) path.add(sources.name(item));
                }
                path.add(sources.name(d));
                throw error(site,d.kind().equals("environment")?"ENVIRONMENT_CYCLE":"TYPE_CYCLE",String.join(" -> ",path));
            }
            return known;
        }
        var signature=new Signature(d);
        signatures.put(d,signature);
        checking.addLast(d);
        try {
            declaration(d,signature);
            signature.complete=true;
            return signature;
        } catch (SyntaxError e) { throw e; }
        catch (IllegalArgumentException e) { throw error(site,"TYPE",e.getMessage()); }
        finally { checking.removeLast(); }
    }

    private void declaration(Decl d, Signature sig) {
        Scope s=sig.scope;
        if (d.kind().equals("implementation") || d.kind().equals("impl")) {
            Decl contract=sources.resolve(d,d.returnType(),d);
            if (!contract.kind().equals("component")) throw error(d,"INTERFACE",d.returnType()+" 不是元件规格");
            visit(contract,d);
            if (d.kind().equals("implementation")) {
                Decl implementation=sources.resolve(d,d.name(),d);
                if (!implementation.kind().equals("component")) throw error(d,"IMPLEMENTATION",d.name()+" 不是元件");
                visit(implementation,d);
                return;
            }
        }
        for (Param p:d.generics()) {
            if (s.typeParams.containsKey(p.name()) || s.locals.containsKey(p.name())) throw error(p,"DUPLICATE",p.name());
            if (p.type()==null) s.typeParams.put(p.name(),type("$"+p.name()));
            else s.bind(p.name(),resolve(s,p.type(),p).stage(VALUE),p,"generic");
        }
        for (Param p:d.params()) {
            if (s.typeParams.containsKey(p.name())) throw error(p,"DUPLICATE",p.name());
            SemanticType t=p.type()==null ? named(d.name(),d,List.of()) : resolve(s,p.type(),p);
            if (d.exported()) publicType(t,p);
            if (p.defaultValue()!=null) sig.defaults.put(p.name(),expect(s,p.defaultValue(),t));
            sig.params.put(p.name(),t);
            s.bind(p.name(),(d.kind().equals("fn") ? t.parameter(p) : t).stage(VALUE),p,"param");
        }
        switch (d.kind()) {
            case "type","fn" -> {
                sig.result=resolve(s,d.returnType(),d);
                if (d.exported()) publicType(sig.result,d);
            }
            case "record","enum" -> sig.result=named(d.name(),d,genericFormals(d));
            case "testbench" -> {
                SemanticType target=constructor(s,d.target(),false);
                if (target.is("Environment")) {
                    if (d.environment()!=null) throw error(d.environment(),"ENVIRONMENT","单测环境不能再附加环境");
                } else {
                    if (d.environment()==null) throw error(d,"ENVIRONMENT","测试体需要 in 环境");
                    constructor(s,d.environment(),true);
                }
                s.bind("dut",target,d,"dut");
            }
            case "structure","redstone","component","machine","impl" ->
                s.bind("self",named("Instance",d,List.of()),d,"self");
        }
        boolean returns=statements(s,d.body());
        if (!sig.wordReads.isEmpty() || !sig.wordIndices.isEmpty()) for (Stmt stmt:d.body())
            if (stmt instanceof Block b && b.kind().equals("logic"))
                ModuleScope.logic(sources.visible(d),b,sig::actualWords);
        if (d.kind().equals("fn") && !returns) throw error(d,"MISSING_RETURN",d.name()+" 有可达路径未返回 "+sig.result);
    }

    private static void publicType(SemanticType t, Node site) {
        if (t.decl!=null && !t.decl.exported()) throw error(site,"PRIVATE_TYPE","公开签名引用私有类型 "+t.decl.name());
        for (var arg:t.args) publicType(arg,site);
    }

    private SemanticType constructor(Scope s, Expr expr, boolean environment) {
        if (!(expr instanceof Call c)) throw error(expr,"CONSTRUCTOR","必须调用体定义");
        SemanticType t=expression(s,c);
        if (!t.is("Environment") && (environment || !t.is("Instance")))
            throw error(expr,"CONSTRUCTOR",environment?"需要环境实例":"需要被测体实例");
        return t;
    }
    private static List<SemanticType> genericFormals(Decl d) {
        return d.generics().stream().map(p -> p.type()==null ? type("$"+p.name()) : length(p.name())).toList();
    }
    private static Map<String,SemanticType> bindings(List<String> names, List<SemanticType> actual) {
        var result=new LinkedHashMap<String,SemanticType>();
        for (int i=0;i<Math.min(names.size(),actual.size());i++) result.put(names.get(i),actual.get(i));
        return result;
    }
    private Map<String,SemanticType> substitutions(SemanticType t) {
        if (t.decl==null || t.args.isEmpty()) return Map.of();
        List<String> names=t.oneOf("Instance","Component") ? InstanceTypes.publicParameters(sources,t.decl)
                : t.decl.generics().stream().map(Param::name).toList();
        return bindings(names,t.args);
    }
    private static void arity(Node site, String name, int size, int expected) {
        if (size!=expected) throw error(site,"ARITY",name+" 需要 "+expected+" 个参数，得到 "+size);
    }
    private static String restriction(String text) {
        if (!text.endsWith("]")) return "";
        int depth=0;
        for(int i=text.length()-1;i>=0;i--) {
            char c=text.charAt(i);
            if (c==']') depth++;
            if (c=='[' && --depth==0) return text.substring(i);
        }
        return "";
    }

    SemanticType resolve(Scope s, String text, Node site) {
        boolean readonly=text.startsWith("readonly ");
        if (readonly) text=text.substring(9);
        String bounds=restriction(text);
        String raw=text.substring(0,text.length()-bounds.length());
        String base=Eval.base(raw);
        List<String> args=Eval.typeArgs(raw);
        SemanticType t=resolveBase(s,base,args,site).readonly(readonly).checkedShape(site);
        if (!bounds.isEmpty()) {
            int sep=bounds.indexOf("..");
            String lo=bounds.substring(1,sep);
            String hi=bounds.substring(sep+2,bounds.length()-1);
            if (!t.number() && !t.quantity()) throw error(site,"RANGE_TYPE","无效的受限类型 "+t);
            // Bounds are mathematical endpoints, not values stored in the restricted slot.
            constant(s,lo,site,t,false);
            if (!hi.isEmpty()) constant(s,hi.substring(1),site,t,false);
            t=t.restricted(bounds);
        }
        return t;
    }

    private SemanticType resolveBase(Scope s, String base, List<String> args, Node site) {
        SemanticType formal=s.typeParams.get(base);
        if (formal!=null) {
            arity(site,base,args.size(),0);
            return formal;
        }
        Decl d=declarationAt(s,base,site);
        if (d!=null) {
            if (!Set.of("type","enum","record").contains(d.kind())) throw error(site,"TYPE_REQUIRED",base);
            Signature sig=visit(d,site);
            Map<String,SemanticType> vars=explicit(s,d,args,site);
            return sig.result.specialize(vars);
        }
        if (base.equals("Instance") || base.equals("Component")) {
            arity(site,base,args.size(),1);
            String target=args.getFirst();
            Decl body=sources.resolve(s.owner,Eval.base(target),site);
            if (base.equals("Component") ? !body.kind().equals("component") : !buildable(body))
                throw error(site,"INSTANCE_TYPE",base+" 不能引用 "+target);
            visit(body,site);
            List<String> actual=Eval.typeArgs(target);
            List<String> names=InstanceTypes.publicParameters(sources,body);
            if (base.equals("Instance") || !actual.isEmpty()) arity(site,target,actual.size(),names.size());
            var parameters=new ArrayList<SemanticType>();
            for (int i=0;i<actual.size();i++) {
                String name=names.get(i);
                boolean typeParam=body.generics().stream().anyMatch(p -> p.name().equals(name) && p.type()==null);
                parameters.add(typeParam?resolve(s,actual.get(i),site):constant(s,actual.get(i),site,INT));
            }
            return named(base,body,parameters);
        }
        int count=switch(base) {
            case "Bool","Char","String","Int","Int8","Int16","Int32","Int64","UInt8","UInt16","UInt32","UInt64",
                 "BigInt","PositiveInt","Power","Float","Float32","Float64","Duration","WallDuration","Length","Angle",
                 "Frequency","ItemCount","Pos","Vec","Dir","Size","Point","Region","Bit","Pulse","Clock","Entity",
                 "Block","Item","ItemStack","Fluid","Dimension","Biome","Inventory","BlockState","BlockEntity",
                 "Space","Motion","Mechanical","Structure","Redstone","Machine","Edge","EvidenceGap","Contract" -> 0;
            case "Array","Result","Map" -> 2;
            case "Bits","Bus","List","Set","Optional","Signal" -> 1;
            case "Range" -> args.isEmpty()?0:1;
            case "Tuple" -> args.size();
            default -> throw error(site,"UNKNOWN_TYPE",base);
        };
        arity(site,base,args.size(),count);
        if (base.equals("Range") && args.isEmpty()) return type("Range",INT);
        if (base.equals("Int64")) return INT;
        if (base.equals("Float64")) return type("Float");
        if (base.equals("Power")) return INT.restricted("[0..=15]");
        if (base.equals("PositiveInt")) return INT.restricted("[1..]");
        var items=new ArrayList<SemanticType>();
        for (int i=0;i<args.size();i++) {
            if (base.equals("Bits") || base.equals("Bus") || base.equals("Array") && i==1) {
                items.add(constant(s,args.get(i),site,INT));
            } else items.add(resolve(s,args.get(i),site));
        }
        if (base.equals("Bits") && items.getFirst().is("#1")) return BIT;
        return named(base,null,items);
    }

    private Map<String,SemanticType> explicit(Scope s, Decl d, List<String> actual, Node site) {
        arity(site,d.name(),actual.size(),d.generics().size());
        var bindings=new LinkedHashMap<String,SemanticType>();
        for(int i=0;i<actual.size();i++) {
            Param p=d.generics().get(i);
            SemanticType t=p.type()==null ? resolve(s,actual.get(i),site)
                    : constant(s,actual.get(i),site,signatures.get(d).scope.lookup(p.name()).type.specialize(bindings));
            bindings.put(p.name(),t);
        }
        return bindings;
    }

    private SemanticType constant(Scope s, String text, Node site, SemanticType required) {
        return constant(s,text,site,required,true);
    }
    private SemanticType constant(Scope s, String text, Node site, SemanticType required, boolean stored) {
        try {
            Expr e=Parser.parseExpression(site.span().file(),text);
            SemanticType t=expression(s,e);
            require(e,t,required);
            if (stored) StaticValues.validate(s,e,required);
            if (t.dynamic()) throw error(site,"PHASE","类型参数不得依赖线路或试验");
            staticArguments.require(site,t);
            Integer value=StaticValues.index(s,e);
            return length(value==null?text:value.toString());
        } catch (SyntaxError e) {
            String cause=e.getMessage();
            String prefix=e.span().location()+": ";
            throw error(site,"TYPE_ARGUMENT",text+" / "+(cause.startsWith(prefix)?cause.substring(prefix.length()):cause));
        }
    }

    private static boolean buildable(Decl d) {
        return Set.of("component","structure","machine","redstone","impl").contains(d.kind());
    }
    private boolean statements(Scope s, List<Stmt> body) {
        for (Stmt st:body) if (st instanceof Binding b && b.kind().equals("const")) s.pending.put(b.name(),b);
        boolean returns=false;
        for (Stmt st:body) {
            try { returns|=statement(s,st); }
            catch (SyntaxError err) { throw err; }
            catch (IllegalArgumentException err) { throw error(st,"TYPE",err.getMessage()); }
        }
        return returns;
    }

    private boolean statement(Scope s, Stmt st) {
        switch(st) {
            case Return r -> {
                if (!s.owner.kind().equals("fn")) throw error(r,"PHASE","return 只能用于函数");
                Signature sig=signatures.get(s.owner);
                SemanticType result=expect(s,r.value(),sig.result);
                sig.result=sig.result.viewOf(result);
                return true;
            }
            case If i -> {
                SemanticType cond=expect(s,i.condition(),BOOL);
                if (cond.line()) throw error(i.condition(),"PHASE","线路不能决定生成期分支");
                // Check both arms against the same incoming bindings before joining possible writes.
                Scope thenScope=s.branch(), elseScope=s.branch();
                boolean yes=statements(thenScope,i.thenBody());
                boolean no=statements(elseScope,i.elseBody());
                Object known=StaticValues.known(s,i.condition());
                if (!yes && !Boolean.FALSE.equals(known)) thenScope.join(cond);
                if (!no && !Boolean.TRUE.equals(known)) elseScope.join(cond);
                return (yes || Boolean.FALSE.equals(known)) && (no || Boolean.TRUE.equals(known));
            }
            case For loop -> {
                var t=expression(s,loop.iterable());
                if (t.line()) throw error(loop.iterable(),"PHASE","线路不能决定循环次数");
                var nested=s.branch();
                nested.bind(loop.name(),t.element(loop).materialize(),loop,"loop");
                boolean returns=statements(nested,loop.body());
                if (!returns && !(t.is("Array") && t.arg(1).is("#0"))) nested.join(t);
                return returns && StaticValues.nonEmpty(s,loop.iterable(),t);
            }
            case Binding b -> binding(s,b,false);
            case Block block -> { return block(s,block); }
            case Assign a -> assignment(s,a);
            case CellBatch batch -> {
                for(Assign a:batch.assignments()) {
                    transientMaterial=a.value();
                    try { assignment(s,a); }
                    catch(SyntaxError err) { throw err; }
                    catch(IllegalArgumentException err) { throw error(a,"TYPE",err.getMessage()); }
                    finally { transientMaterial=null; }
                }
            }
            case Cases cases -> {
                s.need(cases,Phase.TEST);
                SemanticType row=expression(s,cases.rows()).element(cases.rows());
                List<SemanticType> items=row.is("Tuple") ? row.args : List.of(row);
                arity(cases,"cases",items.size(),cases.names().size());
                Scope nested=s.nested();
                for (int i=0;i<items.size();i++) nested.bind(cases.names().get(i),items.get(i).materialize(),cases,"case");
                statements(nested,cases.body());
            }
            case Port p -> port(s,p,false);
            case Anchor a -> {
                s.need(a,Phase.BUILD);
                expect(s,a.value(),POS);
                publish(s,a.name(),POS,a,"anchor");
            }
            case Place p -> placement(s,p,false);
            case Part p -> {
                s.need(p,Phase.BUILD);
                expect(s,p.dimension(),type("Dimension"));
                Scope body=s.nested();
                SemanticType partition=type("Part");
                parts.put(partition,body);
                statements(body,p.body());
                publish(s,p.name(),partition,p,"part");
            }
            case Expose x -> {
                s.need(x,Phase.BUILD);
                SemanticType value=reference(s,x.target());
                if (!value.port() && !value.oneOf("Part","Region","Cell","Pos","Instance"))
                    throw error(x.target(),"INTERFACE","无法公开 "+value);
                publish(s,x.alias(),value,x,"expose");
            }
            case Connect c -> connect(s,c);
            case Wait w -> {
                s.trial(w);
                expect(s,w.duration(),TIME);
            }
            case Drive d -> {
                s.trial(d);
                var port=endpoint(s,d.target());
                if (port.is("output") || port.readonly) throw error(d.target(),"PORT_DIRECTION","不能驱动输出或只读端口");
                expect(s,d.value(),port.payload());
            }
            case Expect x -> {
                s.need(x,Phase.SETUP,Phase.TIMELINE);
                var assertion=s.nested();
                assertion.assertion=true;
                var result=expression(assertion,x.condition());
                if (!x.mode().equals("eventually") || !result.is("Event")) require(x.condition(),result,BOOL);
                if (x.duration()!=null) expect(s,x.duration(),TIME);
            }
            case Command c -> command(s,c);
        }
        return false;
    }

    private void publish(Scope s, String name, SemanticType t, Node site, String kind) {
        s.bind(name,t,site,kind);
        Signature sig=signatures.get(s.owner);
        if (s.parent==null || t.port() || kind.equals("expose")) sig.members.putIfAbsent(name,s.locals.get(name));
    }

    private void binding(Scope s, Binding b, boolean readonly) {
        boolean constant=b.kind().equals("const");
        if (constant) s.resolving.addLast(b.name());
        SemanticType target=b.type()==null ? null : resolve(s,b.type(),b);
        SemanticType value;
        switch(b.kind()) {
            case "bind" -> {
                s.need(b,Phase.BUILD);
                SemanticType at=reference(s,b.value());
                if (!at.oneOf("Region","Cell","Wire") && !at.port()) throw error(b,"BIND","需要格位或线路");
                value=type("inout",target).readonly(at.readonly);
            }
            case "entity" -> {
                s.need(b,Phase.BUILD,Phase.SETUP,Phase.TIMELINE,Phase.TEARDOWN);
                value=expect(s,b.value(),type("Entity"));
            }
            case "state" -> {
                s.need(b,Phase.LOGIC);
                if (target!=null && target.is("Array")) {
                    if (!Semantics.isV4()) throw error(b,"REGISTER_TYPE","状态字阵列需要 "+Semantics.V4);
                    wordType(b,target);
                }
                SemanticType init=expect(s,b.value(),target);
                if (init.dynamic() && b.value() instanceof ArrayLiteral a) for (Expr item:a.items())
                    if (expression(s,item).dynamic()) throw error(item,"STATE_INIT",b.name()+" 的字初值不能依赖线路");
                if (target==null || init.dynamic()) throw error(b,"STATE_INIT","状态需要显式类型和生成期初值");
                value=target.stage(LINE);
            }
            default -> {
                SemanticType actual=expect(s,b.value(),target);
                if (constant && (actual.dynamic() || actual.oneOf("Instance","Environment")))
                    throw error(b,"PHASE","const 需要确定的普通值");
                if (constant) staticArguments.require(b,actual);
                if (actual.is("Effect")) throw error(b,"PHASE","动作不能作为值");
                if (actual.is("Environment")) throw error(b,"PHASE","环境仅可在测试头或 use 中引入");
                value=target==null ? actual.materialize() : target.viewOf(actual);
                if (value.incomplete()) throw error(b.value(),"INCOMPLETE_TYPE","请给出完整的变体或集合类型");
                if (target==null) record(s,b.value(),value);
                if (!constant && !value.dynamic()) value=value.stage(VALUE);
            }
        }
        if (constant) {
            s.resolving.removeLast();
            s.pending.remove(b.name());
        }
        Object known=null;
        if ((constant || b.kind().equals("let")) && !value.dynamic()) {
            if (value.is("Range")) known=StaticValues.nonEmpty(s,b.value(),value);
            else if (value.is("Bool")) known=StaticValues.known(s,b.value());
            else if (value.number() || value.quantity()) {
                Object raw=StaticValues.known(s,b.value());
                known=StaticValues.checked(s,b.value(),raw,value);
            }
        }
        s.bind(b.name(),value.readonly(readonly),b,b.kind());
        if (known!=null) s.constants.put(b.name(),known);
    }

    // A forward local never becomes visible. Follow pending constants solely to diagnose a closed chain.
    private void pendingConstant(Scope s, Name name) {
        for (Scope p=s;p!=null;p=p.parent) {
            Binding next=p.pending.get(name.name());
            if (next==null || p.resolving.isEmpty()) continue;
            var chain=p.resolving;
            if (chain.contains(name.name())) {
                var path=new ArrayList<>(chain);
                path.add(name.name());
                throw error(name,"CONSTANT_CYCLE",String.join(" -> ",path.subList(path.indexOf(name.name()),path.size())));
            }
            chain.addLast(name.name());
            try { expression(p,next.value()); }
            finally { chain.removeLast(); }
            return;
        }
    }

    private boolean block(Scope s, Block block) {
        Phase phase;
        switch (block.kind()) {
            case "readonly","pub","private" -> {
                s.need(block,Phase.BUILD);
                boolean readonly=block.kind().equals("readonly");
                switch (block.body().getFirst()) {
                    case Port p -> port(s,p,readonly);
                    case Place p -> placement(s,p,readonly);
                    case Binding b -> binding(s,b,readonly);
                    default -> throw error(block,"ACCESS","访问限定符需要端口、绑定或放置");
                }
                return false;
            }
            case "generate" -> {
                s.need(block,Phase.BUILD,Phase.LOGIC);
                phase=s.phase;
            }
            case "logic" -> {
                s.need(block,Phase.BUILD);
                if (!s.owner.kind().equals("component")) throw error(block,"PHASE","logic 仅用于行为元件");
                phase=Phase.LOGIC;
            }
            case "on","timing" -> {
                boolean contract=Semantics.isV4() && block.kind().equals("timing") && s.phase==Phase.BUILD
                        && s.owner.kind().equals("component") && s.owner.body().contains(block)
                        && s.owner.body().stream().noneMatch(t->t instanceof Block b && b.kind().equals("logic"));
                if(!contract)s.need(block,Phase.LOGIC);
                if (!(block.subject() instanceof Call c) || !path(c.callee()).equals("rising") || c.args().size()!=1)
                    throw error(block,"CLOCK","需要 rising(clock)");
                SemanticType clock=endpoint(s,c.args().getFirst().value());
                if (!clock.arg(0).is("Clock")) throw error(c,"CLOCK","需要 Clock 端口");
                phase=block.kind().equals("timing")?Phase.TIMING:Phase.EDGE;
            }
            case "inventory","patch","policy","requires","weighted","pareto" -> {
                s.need(block,Phase.BUILD);
                if (block.kind().equals("patch")) writableRegion(s,block.subject());
                if (block.kind().equals("inventory")) {
                    var holder=reference(s,block.subject());
                    if (!holder.oneOf("Cell","Region","Entity"))
                        throw error(block.subject(),"CONTAINER","初装对象须为容器格或实体");
                    if (holder.readonly)throw error(block.subject(),"READONLY","只读对象不能预装库存");
                }
                if (block.kind().equals("policy")) {
                    if (block.subject() instanceof Call c && path(c.callee()).equals("replace")) {
                        for (Arg arg:c.args()) reference(s,arg.value());
                    } else expect(s,block.subject(),type("Policy"));
                }
                phase=switch (block.kind()) {
                    case "inventory" -> Phase.INVENTORY;
                    case "patch" -> Phase.PATCH;
                    case "requires" -> Phase.REQUIRE;
                    case "weighted","pareto" -> Phase.GOAL;
                    default -> Phase.BUILD;
                };
            }
            case "setup","timeline","teardown" -> {
                s.need(block,Phase.TEST);
                phase=Phase.valueOf(block.kind().toUpperCase(Locale.ROOT));
            }
            case "expectAll" -> {
                s.need(block,Phase.SETUP,Phase.TIMELINE);
                phase=s.phase;
            }
            case "player" -> {
                s.need(block,Phase.ENVIRONMENT);
                Call spec=(Call)block.subject();
                for(var field:spec.args())expect(s,field.value(),type(field.name().equals("at")?"Point":"Mode"));
                environmentPlayer(s,path(spec.callee()),block);
                phase=Phase.PLAYER;
            }
            default -> throw error(block,"PHASE","未支持的阶段 "+block.kind());
        }
        Scope nested=new Scope(s,phase);
        return statements(nested,block.body());
    }

    private void port(Scope s, Port p, boolean readonly) {
        s.need(p,Phase.BUILD);
        SemanticType t=resolve(s,p.type(),p);
        if (t.bits()) throw error(p,"PORT_TYPE","位组值需要声明为 Signal<"+t+">");
        if (t.is("Signal") && t.arg(0).is("Bus")) throw error(p,"PORT_TYPE","不能将物理总线作为信号载荷");
        String concrete=t.signature(sources.visible(s.owner));
        if (concrete!=null) {
            try { PortContracts.portType(concrete,Map.of()); }
            catch (IllegalArgumentException ex) {
                String message=ex.getMessage();
                String code=message.startsWith("PORT_")?message.split("[: ]",2)[0]:"PORT_TYPE";
                throw error(p,code,message.replaceFirst("^PORT_[A-Z_]+:? *",""));
            }
        }
        if (s.owner.exported()) publicType(t,p);
        if (p.face()!=null) expect(s,p.face(),DIR);
        if (p.at()!=null) {
            SemanticType location=reference(s,p.at());
            if (!location.port() && !location.oneOf("Region","Cell","Wire")) require(p.at(),location,POS);
            readonly|=location.readonly;
        }
        publish(s,p.name(),type(p.direction(),t).readonly(readonly),p,"port");
    }

    private void placement(Scope s, Place p, boolean readonly) {
        s.need(p,Phase.BUILD);
        SemanticType instance=expression(s,p.instance());
        if (!instance.is("Instance")) throw error(p.instance(),"INSTANCE","只能放置已构造的实例，得到 "+instance);
        if (p.at()!=null) expect(s,p.at(),p.options().containsKey("relative")?type("Vec"):POS);
        for (var entry:p.options().entrySet()) {
            Expr e=entry.getValue();
            switch (entry.getKey()) {
                case "up","forward" -> expect(s,e,DIR);
                case "in","within" -> expect(s,e,REGION);
                case "rotations","rotate" -> expression(s,e);
                case "using" -> {
                    Decl d=sources.resolve(s.owner,path(e),e);
                    if (!d.kind().equals("impl") && !d.kind().equals("component"))
                        throw error(e,"IMPLEMENTATION","using 需要元件实现");
                    visit(d,e);
                }
                case "relative" -> {
                    if (!reference(s,e).is("Instance")) throw error(e,"INSTANCE","相对定位需要已放置实例");
                }
                case "anchor" -> {
                    if (instance.decl!=null) memberOfInstance(s,instance,path(e),e);
                }
                case "dock" -> {
                    if (e instanceof Tuple t) {
                        endpoint(s,t.items().getFirst());
                        Expr local=t.items().getLast();
                        memberOfInstance(s,instance,path(local),local);
                    } else endpoint(s,e);
                }
                case "parts" -> mapping(s,instance,(ArrayLiteral)e);
                case "mirror" -> { /* Axis labels are grammar tokens. */ }
                default -> throw error(e,"PLACEMENT_OPTION",entry.getKey());
            }
        }
        String name=p.alias();
        if (name==null && p.instance() instanceof Call c) name=path(c.callee());
        var placed=instance.readonly(readonly);
        if (name!=null && !name.isBlank()) publish(s,name,placed,p,"placed");
        if ("fixed".equals(p.mode()) && p.at()!=null && !p.options().containsKey("rotations")) {
            s.fixedInstances.add(placed);
            if (p.instance() instanceof Name) s.fixedInstances.add(instance);
        }
    }

    private void mapping(Scope s, SemanticType instance, ArrayLiteral mappings) {
        Set<String> seen=new HashSet<>();
        for (Expr item:mappings.items()) {
            Call mapping=(Call)item;
            List<Arg> args=mapping.args();
            Expr source=args.getFirst().value();
            if (!seen.add(path(source))) throw error(source,"DUPLICATE","重复映射分区 "+path(source));
            if (!memberOfInstance(s,instance,path(source),source).is("Part")) throw error(source,"PART","需要公开分区");
            Expr target=args.get(1).value();
            if (path(mapping.callee()).equals("as")) publish(s,path(target),type("Part"),target,"part");
            for (int i=2;i<args.size();i++) {
                Arg a=args.get(i);
                if ("at".equals(a.name())) expect(s,a.value(),POS);
                if ("up".equals(a.name()) || "forward".equals(a.name())) expect(s,a.value(),DIR);
            }
        }
    }

    private void connect(Scope s, Connect c) {
        s.need(c,Phase.BUILD);
        var source=endpoint(s,c.from());
        var sink=endpoint(s,c.to());
        if (source.is("input") || sink.is("output")) throw error(c,"PORT_DIRECTION","需要从输出连接到输入");
        if (sink.readonly) throw error(c.to(),"READONLY","不能驱动只读端口");
        boolean mapped=(c.from() instanceof Index || c.to() instanceof Index)
                && source.payload().bits() && source.payload().same(sink.payload());
        if (c.using()==null && !mapped && !source.arg(0).same(sink.arg(0))) throw mismatch(c,source.arg(0),sink.arg(0));
        var registration=sources.connector(s.owner,c.using());
        if(registration!=null)visit(registration.entry(),c.using());
        if(c.using() instanceof Call connector) {
            boolean threshold=registration==null && path(connector.callee()).equalsIgnoreCase("Threshold");
            if(threshold && connector.args().size()>1)throw error(connector,"ARGUMENT_COUNT","Threshold 只接受一个阈值");
            var names=new HashSet<String>();
            for(var arg:connector.args()) {
                if(arg.name()!=null && !names.add(arg.name()))throw error(arg,"DUPLICATE_ARGUMENT",arg.name());
                if(threshold) {
                    if(arg.name()!=null && !arg.name().equals("threshold"))throw error(arg,"UNKNOWN_PARAMETER",arg.name());
                    expect(s,arg.value(),INT);
                } else expression(s,arg.value());
            }
        }
        // Explicit connector names are bound against the project connector registry during routing.
    }

    private static Expr root(Expr e) {
        while (true) {
            if (e instanceof Index i) e=i.target();
            else if (e instanceof Member m) e=m.target();
            else return e;
        }
    }

    private void assignment(Scope s, Assign a) {
        Expr target=a.target();
        if (s.phase==Phase.INVENTORY) {
            if (!(target instanceof Index i) || !path(i.target()).equals("slot") || i.indices().size()!=1)
                throw error(target,"SLOT","需要 slot[索引]");
            expect(s,i.indices().getFirst(),INT);
            expect(s,a.value(),type("ItemStack"));
            return;
        }
        if (s.phase==Phase.ENVIRONMENT && target instanceof Index i && path(i.target()).equals("mount")) {
            arity(i,"mount",i.indices().size(),1);
            if (!(i.indices().getFirst() instanceof Name)) expression(s,i.indices().getFirst());
            expect(s,a.value(),POS);
            return;
        }
        Symbol base=root(target) instanceof Name n ? s.lookup(n.name()) : null;
        if (target instanceof Name n && (base==null || s.phase==Phase.PATCH || s.phase==Phase.TIMING)) {
            field(s,n,a.value());
            return;
        }
        SemanticType location=reference(s,target);
        if (location.port()) {
            s.need(a,Phase.LOGIC);
            if (location.is("input") || base==null || !base.type.port())
                throw error(target,"PORT_DIRECTION","只能驱动当前元件的输出");
            SemanticType signal=expression(s,a.value());
            boolean bus=location.arg(0).is("Bus");
            if (bus!=signal.is("Bus") && !(target instanceof Index || a.value() instanceof Index))
                throw error(a,"PORT_MAPPING","总线与位组之间须显式映射通道");
            require(a.value(),signal.payload(),location.payload());
            StaticValues.validate(s,a.value(),location.payload());
        } else if (base!=null && base.kind.equals("state")) {
            s.need(a,Phase.EDGE);
            if (base.type.is("Array") && (!(target instanceof Index i) || !(i.target() instanceof Name)
                    || i.indices().size()!=1 || !location.bits()))
                throw error(target,"REGISTER_WORD","状态字阵列仅允许以生成期整数下标写入完整的 "+base.type.arg(0));
            expect(s,a.value(),location);
        } else if (location.oneOf("Cell","Region") && target instanceof Index && s.phase==Phase.BUILD) {
            if (location.readonly) throw error(target,"READONLY","只读视图不能写入格位");
            materialValue(s,a.value());
        } else {
            if (base==null || !base.kind.equals("var"))
                throw error(target,"READONLY","仅可通过可写 var 修改普通值");
            SemanticType rhs=expect(s,a.value(),location);
            if (rhs.line() && !location.line()) throw error(a,"PHASE","运行信号不能改写生成期变量");
            if (root(target) instanceof Name n) {
                var path=new ArrayDeque<PathStep>();
                for (Expr item=target;!(item instanceof Name);) {
                    if (item instanceof Member m) {
                        path.addFirst(new PathStep(m,m.name()));
                        item=m.target();
                    } else if (item instanceof Index i) {
                        for (var key:i.indices().reversed()) path.addFirst(new PathStep(key,null));
                        item=i.target();
                    } else throw error(item,"READONLY","需要变量、记录字段或下标");
                }
                s.update(n.name(),assignedView(base.type,path,rhs));
            }
        }
    }

    private record PathStep(Expr site,String member) {}
    private static String slot(Expr key) {
        Integer index=PortContracts.staticInteger(key);
        if (index!=null) return String.valueOf(index);
        return key instanceof Literal literal?literal.kind()+":"+literal.text():"*";
    }
    private SemanticType assignedView(SemanticType base, Deque<PathStep> path, SemanticType value) {
        if (path.isEmpty()) return base.viewOf(value);
        PathStep step=path.removeFirst();
        if (base.readonly) throw error(step.site,"READONLY","只读路径不能写入");
        if (step.member!=null && base.decl!=null && base.decl.kind().equals("record")) {
            var field=signatures.get(base.decl).params.get(step.member).specialize(substitutions(base));
            return base.withField(step.member,assignedView(base.field(step.member,field),path,value));
        }
        if (step.member==null && base.oneOf("Array","List","Map")) {
            String key=slot(step.site);
            return base.withField(key,assignedView(base.indexed(key),path,value));
        }
        if (step.member==null && base.is("Tuple")) {
            int index=Integer.parseInt(((Literal)step.site).text());
            var items=new ArrayList<>(base.args);
            items.set(index,assignedView(base.arg(index),path,value));
            return base.withArgs(items).depend(value);
        }
        throw error(step.site,"READONLY","不能经此路径修改 "+base);
    }

    private void field(Scope s, Name n, Expr value) {
        String key=n.name();
        SemanticType target=switch(s.phase) {
            case BUILD -> switch(key) {
                case "size" -> {
                    s.sizeKnown=!path(value).equals("auto");
                    yield s.sizeKnown ? type("Size") : type("Auto");
                }
                case "origin" -> POS;
                case "up","forward" -> DIR;
                case "policy","writePolicy" -> type("Policy");
                case "contract","startup" -> type("Contract");
                default -> null;
            };
            case ENVIRONMENT -> switch(key) {
                case "world" -> type("World");
                case "mount" -> POS;
                case "chunks" -> type("Chunks");
                case "difficulty","weather","gamemode" -> STRING;
                case "logicWorld" -> Semantics.isV4()?STRING:null;
                case "time","simulationDistance","viewDistance","randomTickSpeed","seed","trialSeed" -> INT;
                case "naturalSpawning","mobSpawning","daylightCycle","weatherCycle" -> BOOL;
                case "dimension" -> type("Dimension");
                default -> null;
            };
            case TIMING -> switch(key) {
                case "setup","hold","validAfter","minPeriod","minHigh","minLow" -> TIME;
                default -> null;
            };
            case PATCH -> {
                // Block properties come from the selected game profile. Values remain ordinary expressions.
                expression(s,value);
                yield HOLE;
            }
            default -> null;
        };
        if (target==null) throw error(n,"UNKNOWN_FIELD",s.phase+" 中未定义可写字段 "+key);
        if (target!=HOLE) expect(s,value,target);
    }

    void materialValue(Scope s,Expr e) {
        var value=expression(s,e);
        if(!value.oneOf("Block","Resource","BlockState","BlockEntity","Fluid"))
            throw error(e,"TYPE","需要方块、状态、方块实体或流体，收到 "+value);
    }

    private void writableRegion(Scope s, Expr e) {
        SemanticType t=expect(s,e,REGION);
        if (t.readonly) throw error(e,"READONLY","只读视图不能修改区域");
    }

    private void environmentPlayer(Scope s,String name,Node site) {
        var prior=s.locals.get(name);
        if(prior==null || !prior.kind.equals("player"))s.bind(name,type("Player"),site,"player");
    }
    private void command(Scope s, Command c) {
        List<Expr> args=c.args();
        Expr first=args.getFirst();
        switch(c.kind()) {
            case "expr" -> {
                if (s.phase==Phase.REQUIRE) expect(s,first,BOOL);
                else if (!expression(s,first).is("Effect")) throw error(first,"EFFECT","语句调用需要声明的效果");
            }
            case "override","fill","replace","clear","reserve","wire" -> {
                s.need(c,Phase.BUILD);
                switch(c.kind()) {
                    case "override","fill" -> {
                        writableRegion(s,first);
                        materialValue(s,args.get(1));
                    }
                    case "replace" -> {
                        materialValue(s,first);
                        materialValue(s,args.get(1));
                        writableRegion(s,args.getLast());
                    }
                    case "wire" -> {
                        SemanticType owner=reference(s,first);
                        if (!owner.is("Instance") || owner.readonly) throw error(first,"WIRE","需要可写入的实例");
                        expression(s,args.get(1));
                        s.bind(c.name(),type("Wire"),c,"wire");
                    }
                    default -> writableRegion(s,first);
                }
            }
            case "require","prefer","minimize","maximize" -> {
                s.need(c,Phase.BUILD,Phase.GOAL);
                if(c.kind().equals("require") && OffsetConstraint.check(this,s,first,sources))break;
                Scope goal=new Scope(s,Phase.GOAL);
                for (Expr arg:args) {
                    if(!c.kind().equals("require") && arg==first && arg instanceof Call aggregate
                            && aggregate.args().size()==1 && Set.of("sum","max").contains(path(aggregate.callee())))
                        expect(goal,aggregate.args().getFirst().value(),null);
                    else expect(goal,arg,c.kind().equals("require")?BOOL:null);
                }
            }
            case "use" -> {
                s.need(c,Phase.ENVIRONMENT);
                constructor(s,first,true);
            }
            case "player" -> {
                s.need(c,Phase.ENVIRONMENT);
                if(args.size()==1 && first instanceof Call spec) {
                    for(var field:spec.args())expect(s,field.value(),type(field.name().equals("at")?"Point":"Mode"));
                } else {
                    expect(s,first,type("Point"));
                    if(args.size()>1)expect(s,args.get(1),type("Mode"));
                }
                environmentPlayer(s,c.name(),c);
            }
            case "report" -> {
                s.need(c,Phase.SETUP,Phase.TIMELINE);
                expression(s,first);
            }
            case "observe","inject" -> {
                s.trial(c);
                SemanticType t=expression(s,first);
                if (c.kind().equals("inject")) {
                    if (!t.oneOf("ItemStack","Entity")) throw error(first,"INJECT","需要物品堆或实体");
                    reference(s,args.get(1));
                    t=type("Batch");
                }
                if (c.name()!=null) s.bind(c.name(),t.stage(OBSERVED),c,c.kind());
            }
            default -> throw error(c,"PHASE","未支持的语句 "+c.kind());
        }
    }

    static String path(Expr e) {
        return switch(e) {
            case Name n -> n.name();
            case Member m -> {
                String prefix=path(m.target());
                yield prefix.isEmpty() ? "" : prefix+"."+m.name();
            }
            case Generic g -> path(g.target());
            default -> "";
        };
    }

    private boolean local(Scope s, String path) {
        int dot=path.indexOf('.');
        return s.lookup(dot<0 ? path : path.substring(0,dot))!=null;
    }

    private Decl declarationAt(Scope s, String path, Node site) {
        var scope=sources.visible(s.owner);
        Decl d=scope.get(path);
        int dot=path.indexOf('.');
        if (d==null && dot>0 && dot==path.lastIndexOf('.') &&
                ModuleScope.module(scope,path.substring(0,dot))!=null && ModuleScope.builtin(scope,path)==null)
            return sources.resolve(s.owner,path,site);
        return d;
    }

    private void record(Scope s, Expr e, SemanticType result) {
        if (!(e instanceof Conditional || e instanceof Match || e instanceof ArrayLiteral || e instanceof Call && result.oneOf("Array","List","Map","Set"))) return;
        var visible=sources.visible(s.owner);
        String type=result.spelling(visible,s.typeParams.keySet(),e instanceof Call);
        if (type!=null) ModuleScope.type(visible,e,type);
    }
    void callType(Scope s, Call c, List<SemanticType> generics, List<SemanticType> params, SemanticType result) {
        // Literal block calls have no generic inference to recover by AST identity on expansion.
        if(c==transientMaterial)return;
        ModuleScope.call(sources.visible(s.owner),c,callSignature(s,generics,params,result));
    }
    private ModuleScope.CallType callSignature(Scope s,List<SemanticType> generics,List<SemanticType> params,SemanticType result) {
        var visible=sources.visible(s.owner);
        Set<String> outer=new HashSet<>();
        for (var p:s.owner.generics()) outer.add(p.name());
        var types=generics.stream().map(t -> t==null ? null : t.signature(visible,outer)).toList();
        var parameters=params.stream().map(t -> t==null ? null : t.signature(visible,outer)).toList();
        return new ModuleScope.CallType(types,parameters,result.signature(visible,outer));
    }
    SemanticType expect(Scope s, Expr e, SemanticType target) {
        SemanticType actual=expression(s,e);
        if (target!=null) {
            require(e,actual,target);
            StaticValues.validate(s,e,target);
            if (actual.incomplete() || actual.containsLiteral()) record(s,e,target);
        }
        return actual;
    }
    SemanticType expression(Scope s, Expr e) {
        try {
            SemanticType t=reference(s,e);
            if (t.port()) {
                if (!s.phase.logic()) throw error(e,"PHASE","端口不是普通值，试验中请显式采样 .value");
                if (t.arg(0).oneOf("Clock","Pulse")) throw error(e,"PHASE","时钟或脉冲不能当作普通逻辑值");
                t=(t.arg(0).is("Bus") ? t.arg(0) : t.payload()).stage(LINE);
            }
            if (t.line() && !s.phase.logic()) throw error(e,"PHASE","运行信号不属于当前阶段");
            record(s,e,t);
            return t;
        } catch (SyntaxError err) { throw err; }
        catch (IllegalArgumentException err) { throw error(e,"TYPE",err.getMessage()); }
    }
    SemanticType reference(Scope s, Expr e) {
        return switch(e) {
            case Literal lit -> {
                if (!lit.unit().isEmpty()) yield TIME;
                yield switch(lit.kind()) {
                    case "int" -> type("IntLiteral");
                    case "float" -> type("FloatLiteral");
                    case "bool" -> BOOL;
                    case "char" -> type("Char");
                    case "string" -> STRING;
                    case "direction" -> DIR;
                    default -> throw error(lit,"LITERAL",lit.kind());
                };
            }
            case Name name -> name(s,name);
            case Member m -> member(s,m);
            case Index index -> index(s,index);
            case Call c -> call(s,c);
            case Match m -> match(s,m);
            case Unary u -> unary(s,u);
            case Binary b -> binary(s,b);
            case Cast c -> cast(c,expression(s,c.value()),resolve(s,c.type(),c));
            case Conditional c -> {
                SemanticType condition=expect(s,c.condition(),BOOL);
                SemanticType yes=expression(s,c.ifTrue()), no=expression(s,c.ifFalse());
                var common=merge(c,yes,no);
                if (yes.containsLiteral() || no.containsLiteral()) StaticValues.validate(s,c,common);
                yield common.depend(condition);
            }
            case Tuple tuple -> {
                var items=tuple.items().stream().map(x -> expression(s,x)).toList();
                SemanticType t=named("Tuple",null,items);
                for (var item:items) t=t.depend(item);
                yield t;
            }
            case ArrayLiteral a -> {
                SemanticType element=mergeAll(a.items().stream().map(item -> new Candidate(item,expression(s,item))).toList());
                if (!element.literal()) for (Expr item:a.items()) StaticValues.validate(s,item,element);
                yield type("Array",element,length(String.valueOf(a.items().size()))).depend(element);
            }
            case Generic g -> throw error(g,"GENERIC","泛型实参必须用于调用");
            case Lambda l -> throw error(l,"LAMBDA","此处不能使用内联表达式");
        };
    }

    SemanticType endpoint(Scope s, Expr expr) {
        SemanticType t=reference(s,expr);
        if (!t.port()) throw error(expr,"PORT","需要端口引用，得到 "+t);
        return t;
    }
    private SemanticType declarationValue(Decl d, Node site) {
        visit(d,site);
        String tag=switch (d.kind()) {
            case "fn" -> "Function";
            case "structure" -> "Structure";
            case "machine" -> "Machine";
            case "redstone" -> "Redstone";
            case "component","impl" -> "Component";
            case "enum" -> "EnumType";
            default -> throw error(site,"VALUE_REQUIRED",d.name()+" 不是值");
        };
        return named(tag,d,List.of());
    }
    private SemanticType name(Scope s, Name n) {
        Symbol symbol=s.lookup(n.name());
        if (symbol!=null) return symbol.type;
        Decl d=sources.visible(s.owner).get(n.name());
        if (d!=null) return declarationValue(d,n);
        pendingConstant(s,n);
        if (s.phase==Phase.REQUIRE) {
            switch (n.name()) {
                case "dimension" -> { return type("Dimension"); }
                case "isSlimeChunk","loaded","naturalSpawning","daylightCycle","mobSpawning" -> { return BOOL; }
                case "difficulty","weather","minecraft","loader" -> { return STRING; }
                case "simulationDistance","viewDistance","time","randomTickSpeed","seed" -> { return INT; }
            }
        }
        return switch (n.name()) {
            case "None" -> type("Optional",HOLE);
            case "strict","sameOnly","replace" -> type("Policy");
            case "loaded","native","scripted" -> type("Chunks");
            case "auto" -> type("Auto");
            case "pre","post" -> type("SamplePhase");
            case "rising","falling" -> type("EdgeKind");
            case "survival","creative","adventure","spectator" -> type("Mode");
            case "emptySlot","keepExisting" -> type("ItemStack");
            case "identity","combinational","inverted","threshold" -> type("ContractProperty");
            default -> throw error(n,"UNKNOWN_OR_PRIVATE","未定义或不可见的名称 "+n.name());
        };
    }
    private SemanticType member(Scope s, Member m) {
        String path=path(m), key=m.name();
        if (!path.isEmpty() && !local(s,path)) {
            Decl d=declarationAt(s,path,m);
            if (d!=null) return declarationValue(d,m);
            if (m.target() instanceof Name n && n.name().equals("mc")) return RESOURCE;
            SemanticType unit=switch(path) {
                case "unit.block" -> type("Length");
                case "unit.deg" -> type("Angle");
                case "unit.hz" -> type("Frequency");
                case "unit.item" -> type("ItemCount");
                case "wall.s" -> type("WallDuration");
                default -> null;
            };
            if (unit!=null) return unit;
        }
        SemanticType base=reference(s,m.target());
        if(key.equals("slot") && s.phase.trial() && base.oneOf("Cell","Entity"))
            return type("List",type("ItemStack")).inherit(base);
        if (base.port()) {
            s.trial(m);
            return switch(key) {
                case "value" -> base.payload().stage(OBSERVED);
                case "lastChange" -> type("Result",type("Optional",TIME),type("EvidenceGap")).stage(OBSERVED);
                default -> throw error(m,"PORT_MEMBER",key);
            };
        }
        if (base.is("Instance") || base.is("Environment")) return memberOfInstance(s,base,key,m);
        if (base.is("Part")) {
            Scope scope=parts.get(base);
            Symbol child=scope==null ? null : scope.locals.get(key);
            if (child!=null) return child.type.inherit(base);
        }
        if (base.decl!=null) {
            var sig=signatures.get(base.decl);
            if (base.is("EnumType") && sig.params.containsKey(key)) return sig.result;
            if (base.decl.kind().equals("record") && sig.params.containsKey(key))
                return base.field(key,sig.params.get(key).specialize(substitutions(base))).inherit(base);
        }
        if (Set.of("x","y","z").contains(key) && base.oneOf("Pos","Vec","Size","Point"))
            return (base.is("Point")?type("Float"):INT).depend(base);
        if (base.is("Edge")) {
            if (key.equals("time")) return TIME.depend(base);
            if (key.equals("phase")) return type("SamplePhase").depend(base);
        }
        if (Set.of("length","size","count").contains(key) && (base.bits() ||
                base.oneOf("Tuple","Array","List","Set","Map","Range","Region","String","Batch","Stream")))
            return INT.depend(base);
        throw error(m,"UNKNOWN_MEMBER",base+" 未声明成员 "+key);
    }

    private SemanticType memberOfInstance(Scope s, SemanticType base, String key, Node site) {
        if (base.decl==null) {
            if (base.args.size()==1 && base.arg(0).is("Crossbar") && key.matches("[XZ][0-9]+(in|out)"))
                return type(key.endsWith("in")?"input":"output",type("Signal",BOOL)).inherit(base);
            throw error(site,"UNKNOWN_MEMBER","未声明公开成员 "+key);
        }
        var sig=signatures.get(base.decl);
        if (key.equals("size")) {
            if (s.phase!=Phase.GOAL && !s.phase.trial() && !s.fixed(base) && !(base.decl==s.owner?s.sizeKnown:sig.scope.sizeKnown))
                throw error(site,"EARLY_SIZE","布局前不能读取未确定的尺寸");
            return type("Size").inherit(base);
        }
        Symbol symbol=sig.members.get(key);
        if (symbol==null && s.phase.trial()) {
            Symbol observed=sig.scope.locals.get(key);
            if (observed!=null && Set.of("placed","bind","wire","entity").contains(observed.kind)) symbol=observed;
        }
        if (symbol==null || symbol.kind.equals("placed") && !s.phase.trial()
                && Set.of("component","impl","machine").contains(base.decl.kind()))
            throw error(site,"UNKNOWN_OR_PRIVATE",base.decl.name()+"."+key+" 未声明或不可见");
        return symbol.type.specialize(substitutions(base)).inherit(base);
    }

    private SemanticType index(Scope s, Index idx) {
        SemanticType t=reference(s,idx.target());
        if(t.is("Region") && s.phase.trial() && idx.indices().size()==1) {
            expect(s,idx.indices().getFirst(),INT);
            return CELL.inherit(t);
        }
        if (t.is("Instance") || t.is("Environment") || t.is("Part")) {
            if (!s.phase.trial() && t.decl!=null && !path(idx.target()).equals("self")
                    && Set.of("component","impl","machine").contains(t.decl.kind()))
                throw error(idx,"PRIVATE","不能下标访问封装体 "+t.decl.name());
            boolean region=false;
            if (idx.indices().size()==1) {
                SemanticType key=expression(s,idx.indices().getFirst());
                region=key.is("Region");
                if (!region) require(idx,key,POS);
            } else {
                arity(idx,"格位",idx.indices().size(),3);
                for (Expr coord:idx.indices()) {
                    SemanticType key=expression(s,coord);
                    if (key.is("Range")) { require(coord,key.arg(0),INT); region=true; }
                    else require(coord,key,INT);
                }
            }
            return (region?REGION:CELL).inherit(t);
        }
        for (Expr expr:idx.indices()) {
            SemanticType key=expression(s,expr);
            if (key.line()) throw error(expr,"PHASE","线路下标必须是生成期值");
            if (t.is("Map") && !key.is("Range")) {
                require(expr,key,t.arg(0));
                t=t.indexed(slot(expr)).inherit(t).depend(key);
                continue;
            }
            boolean range=key.is("Range");
            require(expr,range?key.arg(0):key,INT);
            if (t.port() || t.bits()) {
                if (!t.payload().bits()) throw error(idx,"INDEX_TYPE","需要位组或总线");
                int count=PortContracts.checkStaticIndex(knownWidth(t.payload()),expr,e -> StaticValues.integer(s,e));
                SemanticType payload=range ? bits(count<0?"?":String.valueOf(count)) : BIT;
                if (t.port()) payload=type(t.name,type("Signal",payload));
                t=payload.inherit(t).depend(key);
            } else if (t.is("String")) {
                t=(range?STRING:type("Char")).inherit(t).depend(key);
            } else if (t.oneOf("List","Array","Range","Set","Map")) {
                if (Semantics.isV4() && s.phase.logic() && t.is("Array") && t.arg(0).bits() && !range) {
                    var access=new WordIndex(s,t.arg(1),expr);
                    if (!access.check(s,t.arg(1))) signatures.get(s.owner).wordIndices.add(access);
                }
                SemanticType element=t.is("Map")?t.arg(0):t.indexed(range?null:slot(expr));
                t=(range ? type("List",element) : element).inherit(t).depend(key);
            } else if (t.is("Tuple") && expr instanceof Literal lit && lit.text().matches("[0-9]+")) {
                int n=Integer.parseInt(lit.text());
                if (n>=t.args.size()) throw error(expr,"INDEX","元组成员不存在");
                t=t.arg(n).inherit(t);
            } else if (t.is("Wire")) t=CELL.inherit(t);
            else throw error(idx,"INDEX_TYPE",t+" 不支持此下标");
        }
        return t;
    }

    static int knownWidth(SemanticType type) {
        String value=type.width();
        return value.matches("[0-9]+") ? Integer.parseInt(value) : -1;
    }

    private SemanticType unary(Scope s, Unary u) {
        SemanticType v=expression(s,u.value());
        boolean valid=switch(u.op()) {
            case "!" -> v.is("Bool");
            case "~" -> v.integer() || v.bits();
            case "-","+" -> (v.number() || v.quantity()) && !v.line();
            default -> false;
        };
        if (!valid) throw error(u,"OPERATOR",u.op()+" 不支持 "+v);
        return v.restricted("");
    }

    static SemanticType cast(Node site, SemanticType from, SemanticType to) {
        if (from.bits() && to.bits()) {
            if (from.width().matches("[0-9]+") && to.width().matches("[0-9]+") &&
                    new java.math.BigInteger(from.width()).compareTo(new java.math.BigInteger(to.width()))>0)
                throw error(site,"BIT_NARROWING","缩窄位组必须显式切片");
            return to.inherit(from);
        }
        if (from.same(to) || from.number() && to.number() || from.integer() && (to.bits() || to.is("Char"))
                || from.bits() && (to.bits() || to.integer()) || from.is("Char") && (to.integer() || to.is("String"))
                || from.is("Bool") && to.is("Bit") || from.is("Bit") && to.is("Bool")) {
            if (from.line() && !from.same(to) && !((from.is("Bit") && to.is("Bool")) || (from.is("Bool") && to.is("Bit"))))
                throw error(site,"PHASE","线路不能转换为普通数值");
            return to.inherit(from);
        }
        throw error(site,"CAST","不能从 "+from+" 转换到 "+to);
    }

    static SemanticType numericType(String type) {
        if (type.startsWith("Bits<")) return bits(Eval.typeArgs(type).getFirst());
        if (type.equals("Int64")) return INT;
        if (type.equals("Float64")) return type("Float");
        return type(type);
    }

    static SemanticType bitOperation(Node site, String op, SemanticType a, SemanticType b) {
        if (a.is("IntLiteral") && b.bits()) a=b.stage(CONSTANT);
        if (b.is("IntLiteral") && a.bits() && !op.equals(">>") && !op.equals("<<")) b=a.stage(CONSTANT);
        boolean shift=op.equals("<<") || op.equals(">>");
        if (!a.bits() || (shift ? !b.integer() || b.line() : !b.bits()))
            throw error(site,"BIT_TYPE",a+" "+op+" "+b);
        boolean symbolic=!a.width().matches("[0-9]+") || !shift && !b.width().matches("[0-9]+");
        SemanticType result;
        if (symbolic) {
            result=switch(op) {
                case "==","!=","<",">","<=",">=" -> BOOL;
                case "<<",">>","^","&","|" -> a;
                case "+","*","addWide" -> bits("?");
                case "addWrap","addSaturate","addCarry" -> a.same(b)?a:bits("?");
                default -> throw error(site,"BIT_OPERATOR","位组不支持 "+op);
            };
        } else {
            if (!shift && !a.width().equals(b.width()) && Set.of("^","&","|","==","!=","<",">","<=",">=").contains(op))
                throw error(site,"BIT_WIDTH","运算 "+op+" 需要同宽位组，得到 "+a+" 与 "+b);
            String left=a.toString().replace("readonly ",""), right=b.toString().replace("readonly ","");
            String resultType=Values.binaryType(op,left,right);
            if (op.equals("addCarry")) resultType=Eval.typeArgs(resultType).getFirst();
            result=numericType(resultType);
        }
        if (op.equals("addCarry")) result=type("Tuple",result,BIT);
        return result.depend(a).depend(b);
    }

    private SemanticType binary(Scope s, Binary b) {
        String op=b.op();
        SemanticType a=expression(s,b.left()), z=expression(s,b.right());
        SemanticType out;
        boolean equal=op.equals("==") || op.equals("!=");
        boolean compare=equal || Set.of("<",">","<=",">=").contains(op);
        if (a.line() || z.line()) {
            if (!Set.of("&","|","^","+","*","<<",">>","==","!=","<",">","<=",">=").contains(op))
                throw error(b,"PHASE","线路运算不支持 "+op);
        }
        if (op.equals("..<") || op.equals("..=")) {
            if (!(a.integer() && z.integer() || a.is("Duration") && z.is("Duration")))
                throw error(b,"RANGE_TYPE","区间端点须为整数或同类游戏时长");
            out=type("Range",a.is("Duration")?TIME:INT);
        } else if (op.equals("step")) {
            if (!a.is("Range")) throw error(b,"RANGE_TYPE","step 需要区间");
            require(b.right(),z,a.arg(0));
            out=a;
        } else if (a.bits() || z.bits()) {
            out=bitOperation(b,op,a,z);
            if (op.equals("<<") || op.equals(">>"))
                PortContracts.checkStaticShift(knownWidth(a),b.right(),StaticValues.integer(s,b.right()));
            else if (a.literal()) StaticValues.validate(s,b.left(),z);
            else if (z.literal()) StaticValues.validate(s,b.right(),a);
        }
        else if (a.is("Bool") && z.is("Bool") && Set.of("&&","||","&","|","^","==","!=").contains(op)) out=BOOL;
        else if (s.assertion && compare && (a.same(EDGE_RESULT) && z.is("Duration") || z.same(EDGE_RESULT) && a.is("Duration")))
            out=BOOL;
        else if ((a.number() || a.quantity()) && (z.number() || z.quantity())) {
            if (a.number() && z.number() && !(op.equals("<<") || op.equals(">>") || op.equals("**"))) {
                SemanticType common=merge(b,a,z).restricted("");
                if (a.literal()) StaticValues.validate(s,b.left(),common);
                if (z.literal()) StaticValues.validate(s,b.right(),common);
            }
            out=numericType(Values.binaryType(op,a.numeric(),z.numeric()));
        } else if (equal) {
            if (!(a.is("Resource") && z.oneOf("Block","Dimension","Item","Entity","Biome","Fluid")
                    || z.is("Resource") && a.oneOf("Block","Dimension","Item","Entity","Biome","Fluid"))) {
                SemanticType common=merge(b,a,z);
                if (common.incomplete()) throw error(b,"INCOMPLETE_TYPE","相等比较缺少完整的变体类型");
                if (a.incomplete()) record(s,b.left(),common);
                if (z.incomplete()) record(s,b.right(),common);
            }
            out=BOOL;
        } else if (a.oneOf("Region","Cell") && z.oneOf("Region","Cell") && Set.of("&","|","+","-").contains(op))
            out=REGION.readonly(a.readonly || z.readonly);
        else if (a.oneOf("Set","Map") && z.is(a.name) && Set.of("&","|","-").contains(op)) out=merge(b,a,z);
        else if (a.is("Pos") && z.is("Pos") && op.equals("-")) out=type("Vec");
        else if (a.oneOf("Pos","Vec") && z.is("Vec") && Set.of("+","-").contains(op)) out=a;
        else if ((a.is("Vec") && z.integer() || z.is("Vec") && a.integer()) && op.equals("*")) out=type("Vec");
        else throw error(b,"OPERATOR","不支持 "+a+" "+op+" "+z);
        return out.depend(a).depend(z);
    }

    private SemanticType match(Scope s, Match m) {
        SemanticType subject=expression(s,m.subject());
        if (subject.incomplete()) throw error(m.subject(),"INCOMPLETE_TYPE","match 需要完整类型");
        var tags=new LinkedHashMap<String,SemanticType>();
        if (subject.is("Optional")) {
            tags.put("Some",subject.arg(0)); tags.put("None",null);
        } else if (subject.is("Result")) {
            tags.put("Ok",subject.arg(0)); tags.put("Err",subject.arg(1));
        } else if (subject.decl!=null && subject.decl.kind().equals("enum")) {
            for (Param p:subject.decl.params()) tags.put(p.name(),null);
        } else throw error(m.subject(),"MATCH_TYPE","需要 enum、Optional 或 Result，得到 "+subject);
        var candidates=new ArrayList<Candidate>();
        for (Arm arm:m.arms()) {
            Expr pattern=arm.pattern();
            List<Arg> fields=List.of();
            if (pattern instanceof Call c) { fields=c.args(); pattern=c.callee(); }
            String tag=path(pattern);
            if (pattern instanceof Member member) {
                Decl owner=sources.visible(s.owner).get(path(member.target()));
                if (owner==null || owner!=subject.decl || local(s,path(member.target()))) throw error(pattern,"MATCH_TAG","限定标签不属于 "+subject);
                tag=member.name();
            }
            if (!tags.containsKey(tag)) throw error(pattern,"MATCH_TAG","无效或重复的标签 "+tag);
            SemanticType payload=tags.remove(tag);
            arity(pattern,tag,fields.size(),payload==null?0:1);
            Scope local=s.nested();
            if (payload!=null) {
                if (!(fields.getFirst().value() instanceof Name key)) throw error(pattern,"PATTERN","需要绑定名");
                if (!key.name().equals("_")) local.bind(key.name(),payload.inherit(subject),key,"pattern");
            }
            candidates.add(new Candidate(arm.value(),expression(local,arm.value())));
        }
        if (!tags.isEmpty()) throw error(m,"NONEXHAUSTIVE","缺少分支 "+tags.keySet());
        SemanticType result=mergeAll(candidates);
        StaticValues.validate(s,m,result);
        return result.depend(subject);
    }

    private static SemanticType wordType(Node where,SemanticType type) {
        if (!type.is("Array") || !type.arg(0).bits() || type.arg(1).is("#0"))
            throw error(where,"WORD_TABLE","需要正长度的 Array<Bits<W>, D>，得到 "+type);
        return type.arg(0);
    }

    /** Revisit symbolic widths before generation can discard an unselected arm. Never evaluate that arm. */
    private record WordIndex(Scope scope,SemanticType depth,Expr index) {
        boolean check(Scope values,SemanticType length) {
            int count=length.concreteLength()?Integer.parseInt(length.name.substring(1)):-1;
            return PortContracts.checkStaticIndex(count,index,e->StaticValues.integer(values,e))>=0 && count>=0;
        }
        void specialize(Map<String,SemanticType> bindings) {
            check(scope.withArguments(bindings),depth.specialize(bindings));
        }
    }

    private record WordRead(Scope scope,Call call,SemanticType table,SemanticType index,SemanticType fallback) {
        void specialize(Map<String,SemanticType> bindings) {
            Expr source=call.args().getFirst().value(), address=call.args().get(1).value(), other=call.args().getLast().value();
            SemanticType word=wordType(source,table.specialize(bindings).checkedShape(source));
            index.specialize(bindings).checkedShape(address);
            SemanticType actual=fallback.specialize(bindings).checkedShape(other);
            if (actual.bits() && !word.same(actual))
                throw error(other,"LOGIC_WIDTH","readWord 后备值需要 "+word+"，实际 "+actual);
            StaticValues.validate(scope.withArguments(bindings),other,word);
        }
    }

    private SemanticType readWord(Scope s,Call c,List<String> types) {
        s.need(c,Phase.LOGIC,Phase.EDGE);
        arity(c,"readWord 类型参数",types.size(),0);
        arity(c,"readWord",c.args().size(),3);
        for (Arg arg:c.args()) if (arg.name()!=null)
            throw error(arg,"ARGUMENT","readWord 依次接受字表、地址、后备值");
        Expr xs=c.args().getFirst().value(), address=c.args().get(1).value(), fallback=c.args().getLast().value();
        SemanticType table=expression(s,xs);
        SemanticType word=wordType(xs,table);
        SemanticType index=expression(s,address);
        if (!index.bits()) throw error(address,"WORD_ADDRESS","readWord 地址须为已定宽的 Bits<A>，得到 "+index);
        SemanticType other=expect(s,fallback,word);
        signatures.get(s.owner).wordReads.add(new WordRead(s,c,table,index,other));
        return word.depend(table).depend(index).depend(other);
    }

    private SemanticType call(Scope s, Call c) {
        List<String> types=List.of();
        Expr callee=c.callee();
        if (callee instanceof Generic g) { types=g.types(); callee=g.target(); }
        String key=path(callee);
        var visible=sources.visible(s.owner);
        boolean shadowed=local(s,key);
        Decl d=shadowed?null:declarationAt(s,key,callee);
        if (d!=null) return invoke(s,c,d,types);
        if (!shadowed && Semantics.isV4() && key.equals("readWord")) return readWord(s,c,types);
        if(!shadowed && dev.rsl.core.Semantics.isV3() && key.equals("portOffset"))
            throw error(c,"PHASE",sources.text(c)+" 只用于机器体 require，须与展开期整数直接比较");
        String standard=shadowed?null:ModuleScope.builtin(visible,key);
        if (standard!=null) return builtins.call(s,c,standard.substring(5),types,null);
        if (callee instanceof Name n && !shadowed) return builtins.call(s,c,n.name(),types,null);
        if (callee instanceof Member m && builtins.method(m.name()))
            return builtins.call(s,c,m.name(),types,m.target());
        SemanticType reference=reference(s,callee);
        if (reference.oneOf("Structure","Component","Redstone","Machine","Function")) {
            if (reference.decl!=null) return invoke(s,c,reference.decl,types).readonly(reference.readonly);
            s.need(c,Phase.BUILD);
            for (Arg arg:c.args()) expression(s,arg.value());
            return type("Instance",type(reference.name)).readonly(reference.readonly);
        }
        throw error(callee,"NOT_CALLABLE","不能调用 "+reference);
    }

    private static void infer(Decl d, Node site, SemanticType formal, SemanticType actual, Map<String,SemanticType> vars) {
        if (formal.variable() || formal.length()) {
            String name=formal.name.substring(1);
            if (d.generics().stream().noneMatch(g -> g.name().equals(name))) return;
            if (actual.containsLiteral() || actual.incomplete() || actual.length()!=formal.length()) return;
            SemanticType old=vars.putIfAbsent(name,actual);
            if (old!=null && !old.same(actual)) throw error(site,"GENERIC_CONFLICT",name+" 同时匹配 "+old+" 和 "+actual);
            return;
        }
        if (formal.is("Bits") && actual.is("Bit")) {
            infer(d,site,formal.arg(0),length("1"),vars);
            return;
        }
        if (!formal.is(actual.name) && !(formal.is("List") && actual.is("Array"))) return;
        for (int i=0;i<Math.min(formal.args.size(),actual.args.size());i++) infer(d,site,formal.arg(i),actual.arg(i),vars);
    }

    private void completeGenerics(Decl d, Node site, Map<String,SemanticType> vars) {
        Scope declaration=signatures.get(d).scope;
        for (Param g:d.generics()) {
            SemanticType actual=vars.get(g.name());
            if (actual==null) throw error(site,"GENERIC_REQUIRED","无法从直接位置确定 "+d.name()+"."+g.name()+"，请显式给全泛型实参");
            if (g.type()!=null && actual.concreteLength()) {
                SemanticType bound=declaration.lookup(g.name()).type.specialize(vars);
                StaticValues.checked(declaration,site,new Values.IntLiteral(new java.math.BigInteger(actual.name.substring(1))),bound);
            }
        }
    }

    private void contract(Node site, SemanticType actual, SemanticType target) {
        if (!target.is("Component") || target.decl==null || actual.decl==null || target.decl==actual.decl) return;
        Signature api=signatures.get(target.decl), impl=signatures.get(actual.decl);
        for (var entry:api.members.entrySet()) if (entry.getValue().type.port()) {
            Symbol offered=impl.members.get(entry.getKey());
            SemanticType required=entry.getValue().type.specialize(substitutions(target));
            if (offered==null || !required.same(offered.type) ||
                    offered.type.readonly && !required.readonly && !required.is("output"))
                throw error(site,"INTERFACE","缺少兼容端口 "+target.decl.name()+"."+entry.getKey());
        }
    }

    private SemanticType invoke(Scope s, Call c, Decl d, List<String> types) {
        Signature sig=visit(d,c);
        boolean body=buildable(d), environment=d.kind().equals("environment");
        if (body) {
            s.need(c,Phase.BUILD,Phase.TEST);
            ModuleScope.target(sources.visible(s.owner),c,d);
        }
        else if (environment) s.need(c,Phase.ENVIRONMENT,Phase.TEST);
        else if (!Set.of("fn","record").contains(d.kind())) throw error(c,"NOT_CALLABLE",d.name());
        Map<String,SemanticType> vars=types.isEmpty()?new LinkedHashMap<>():explicit(s,d,types,c);
        var arguments=new LinkedHashMap<String,Arg>();
        var actual=new LinkedHashMap<String,SemanticType>();
        boolean named=false;
        for (int i=0;i<c.args().size();i++) {
            Arg a=c.args().get(i);
            if (a.name()!=null) named=true;
            else if (named || i>=d.params().size()) throw error(a,"ARGUMENT","多余或顺序错误的位置实参");
            String name=a.name()!=null ? a.name() : d.params().get(i).name();
            SemanticType formal=sig.params.get(name);
            if (formal==null) throw error(a,"UNKNOWN_PARAMETER","未声明的形参 "+d.name()+"."+name);
            if (arguments.putIfAbsent(name,a)!=null) throw error(a,"DUPLICATE_ARGUMENT",d.name()+"."+name);
            SemanticType t=expression(s,a.value());
            if (t.line()) throw error(a,"PHASE","不能将线路传入普通调用 "+d.name());
            actual.put(name,t);
            if (types.isEmpty()) infer(d,a,formal,t,vars);
        }
        if (types.isEmpty() && vars.size()<d.generics().size()) {
            var deferred=new LinkedHashMap<String,SemanticType>();
            for (var entry:actual.entrySet()) {
                SemanticType t=entry.getValue();
                if (t.oneOf("Array","List")) infer(d,arguments.get(entry.getKey()),sig.params.get(entry.getKey()),t.materialize(),deferred);
            }
            deferred.forEach(vars::putIfAbsent);
        }
        completeGenerics(d,c,vars);
        for (Param p:d.params()) {
            Arg arg=arguments.get(p.name());
            if (arg==null && c==supplementedTarget && supplied.contains(p.name())) continue;
            if (arg==null && p.defaultValue()==null) throw error(c,"MISSING_ARGUMENT",d.name()+"."+p.name());
            if (arg!=null) {
                SemanticType formal=sig.params.get(p.name()).specialize(vars).checkedShape(arg), t=actual.get(p.name());
                require(arg.value(),t,formal);
                StaticValues.validate(s,arg.value(),formal);
                contract(arg,t,formal);
                if (t.incomplete() || t.containsLiteral()) record(s,arg.value(),formal);
            } else if (!vars.isEmpty()) {
                StaticValues.validate(sig.scope,p.defaultValue(),sig.params.get(p.name()).specialize(vars).checkedShape(c));
            }
            if (d.kind().equals("fn")) {
                if (arg==null && sig.defaults.containsKey(p.name()))
                    actual.put(p.name(),sig.defaults.get(p.name()).returned(actual));
                if (actual.containsKey(p.name()))
                    staticArguments.pass(p,arg==null?c:arg.value(),actual.get(p.name()));
            }
            Expr e=arg==null?p.defaultValue():arg.value();
            Integer value=StaticValues.index(arg==null ? sig.scope : s,e);
            if (value!=null) vars.put(p.name(),length(value.toString()));
            else if (e instanceof Name n) vars.put(p.name(),length(n.name()));
        }
        if (body) {
            sig.checkWords(vars);
            var shape=InstanceTypes.publicParameters(sources,d).stream().map(n -> vars.getOrDefault(n,length(n))).toList();
            if (!shape.isEmpty()) for (Symbol member:sig.members.values())
                if (member.type.port()) member.type.specialize(vars).checkedShape(c);
            return named("Instance",d,shape);
        }
        if (environment) return named("Environment",d,List.of());
        if (sig.result==null) throw error(c,"CONSTANT_CYCLE","签名依赖尚未确定的 "+d.name());
        SemanticType result=sig.result.specialize(vars).checkedShape(c);
        result=d.kind().equals("record") ? result.fields(actual) : result.returned(actual);
        for (var t:actual.values()) result=result.depend(t);
        callType(s,c,d.generics().stream().map(p -> vars.get(p.name())).toList(),
                d.params().stream().map(p -> sig.params.get(p.name()).specialize(vars)).toList(),result);
        return result;
    }

    SemanticType callback(Scope s, Expr e, List<SemanticType> parameters, boolean array) {
        if (e instanceof Lambda l) {
            arity(l,"lambda",l.names().size(),parameters.size());
            var nested=s.nested();
            for (int i=0;i<parameters.size();i++) nested.bind(l.names().get(i),parameters.get(i),l,"lambda");
            return expression(nested,l.body());
        }
        if (array) return expression(s,e);
        SemanticType f=expression(s,e);
        if (!f.is("Function")) throw error(e,"CALLBACK","需要函数或内联表达式");
        Decl d=f.decl;
        Signature sig=signatures.get(d);
        arity(e,d.name(),parameters.size(),d.params().size());
        var vars=new LinkedHashMap<String,SemanticType>();
        var formals=List.copyOf(sig.params.values());
        for (int i=0;i<parameters.size();i++) infer(d,e,formals.get(i),parameters.get(i),vars);
        completeGenerics(d,e,vars);
        for (int i=0;i<parameters.size();i++) {
            require(e,parameters.get(i),formals.get(i).specialize(vars));
            staticArguments.pass(d.params().get(i),e,parameters.get(i));
        }
        SemanticType result=sig.result.specialize(vars).returned(bindings(List.copyOf(sig.params.keySet()),parameters));
        ModuleScope.callback(sources.visible(s.owner),e,callSignature(s,
                d.generics().stream().map(p -> vars.get(p.name())).toList(),
                formals.stream().map(formal -> formal.specialize(vars)).toList(),result));
        return result;
    }
}
