package dev.rsl.logic;

import dev.rsl.core.Blueprint;
import dev.rsl.core.Pos;
import dev.rsl.lang.Ast;
import dev.rsl.lang.Eval;
import dev.rsl.lang.Parser;
import dev.rsl.core.Numbers;
import dev.rsl.profile.TargetProfile;
import dev.rsl.space.Region;
import dev.rsl.space.Transform;
import java.util.*;
import java.util.function.Function;
import java.math.BigInteger;

/** Mechanical compatibility, transport contract and profile checks precede any cost comparison. */
public final class ImplSelector {
    private ImplSelector() {}
    public record Site(Region allowed, Pos at, String up, String forward, String mirror, String anchorName) {
        public Site(Region allowed,Pos at,String up,String forward,String mirror) {
            this(allowed,at,up,forward,mirror,null);
        }
    }
    public record Shape(Pos min,Pos max,Pos anchor,List<String> contacts,List<String> environment,
                        Map<String,Map<String,Integer>> timing) {}
    public record Option<T>(String name,T value,Shape shape,long cost) {}
    public record Decision<T>(Option<T> winner,List<Option<T>> alternatives) {}

    public static <T> Decision<T> choose(List<Option<T>> eligible) {
        // Keep every shape/contact class available to callers, including more expensive alternatives.
        var sorted=new ArrayList<>(eligible);
        sorted.sort(Comparator.<Option<T>,Boolean>comparing(o->!o.shape().environment().isEmpty())
                .thenComparingLong(Option::cost).thenComparing(Option::name));
        return new Decision<>(sorted.getFirst(),List.copyOf(sorted));
    }

    public static boolean matches(Ast.Decl impl,Ast.Decl component,String qualified,Map<String,Ast.Decl> scope) {
        if(!Set.of("impl","implementation").contains(impl.kind()))return false;
        var target=scope.get(impl.returnType());
        return target!=null ? target==component : qualified.equals(impl.returnType());
    }

    public static Ast.Decl implementation(Ast.Decl registration,Map<String,Ast.Decl> scope) {
        if(!registration.kind().equals("implementation"))return registration;
        var actual=scope.get(registration.name());
        if(actual==null || !actual.kind().equals("component"))
            throw Synthesizer.error(registration,"IMPL_INTERFACE 未登记的元件 "+registration.name());
        return actual;
    }

    /** The chosen default is one invocation. It cannot stand in for the declared argument domain. */
    public static void parameters(Ast.Decl contract,Map<String,Object> args,Eval declared,
                                  Ast.Decl impl,Map<String,Object> actual,Eval implementation) {
        if(contract==impl)return;
        for(var p:contract.params())for(var q:impl.params())if(p.name().equals(q.name()) && p.type()!=null && q.type()!=null) {
            String expected=declared.resolveType(p.type(),args);
            String offered=implementation.resolveType(q.type(),actual);
            if(expected.equals(offered))continue;
            var before=Domain.read(expected,declared,p);
            var after=Domain.read(offered,implementation,q);
            if(!after.accepts(before))throw new IllegalArgumentException("IMPL_PARAMETER "+p.name()+
                    " 需要覆盖 "+expected+"，实现只接受 "+offered);
        }
    }

    private record Domain(String base,Object low,Object high,boolean exclusive) {
        private static Object value(Eval engine,Ast.Param p,String spelling) {
            return engine.eval(Parser.parseExpression(p.span().file(),spelling),Map.of());
        }
        static Domain read(String name,Eval engine,Ast.Param p) {
            int open=name.endsWith("]")?name.lastIndexOf('['):-1;
            String type=open<0?name:name.substring(0,open);
            Object lo=null,hi=null;
            boolean exclusive=false;
            if(open>=0) {
                var range=name.substring(open+1,name.length()-1);
                int split=range.indexOf("..");
                if(split<0)return new Domain(name,null,null,false);
                if(split>0)lo=value(engine,p,range.substring(0,split));
                if(split+2<range.length()) {
                    exclusive=range.charAt(split+2)=='<';
                    hi=value(engine,p,range.substring(split+3));
                }
            }
            if(type.matches("U?Int(8|16|32|64)?|BigInt")) {
                BigInteger a=lo==null?null:Numbers.whole(lo);
                BigInteger b=hi==null?null:Numbers.whole(hi).subtract(exclusive?BigInteger.ONE:BigInteger.ZERO);
                if(!type.equals("BigInt")) {
                    boolean signed=!type.startsWith("U");
                    int width=type.endsWith("Int")?64:Integer.parseInt(type.substring(type.indexOf("Int")+3));
                    var magnitude=BigInteger.ONE.shiftLeft(width-(signed?1:0));
                    var min=signed?magnitude.negate():BigInteger.ZERO;
                    var max=magnitude.subtract(BigInteger.ONE);
                    a=a==null?min:min.max(a);
                    b=b==null?max:max.min(b);
                }
                return new Domain("integer",a,b,false);
            }
            return new Domain(type,lo,hi,exclusive);
        }
        private static int compare(Object a,Object b) {
            if(a instanceof BigInteger x && b instanceof BigInteger y)return x.compareTo(y);
            return Numbers.bool(Numbers.binary("<",a,b))?-1:Numbers.bool(Numbers.binary(">",a,b))?1:0;
        }
        boolean accepts(Domain other) {
            if(!base.equals(other.base))return false;
            if(low!=null && (other.low==null || compare(low,other.low)>0))return false;
            if(high==null)return true;
            if(other.high==null)return false;
            int c=compare(high,other.high);
            return c>0 || c==0 && (!exclusive || other.exclusive);
        }
    }

    public static void ports(Ast.Decl contract,Map<String,Object> args,Map<String,Blueprint.Port> physical,
                             Function<Ast.Expr,Object> eval) {
        ports(contract,args,physical,eval,null);
    }

    public static void ports(Ast.Decl contract,Map<String,Object> args,Map<String,Blueprint.Port> physical,
                             Function<Ast.Expr,Object> eval,Eval scope) {
        var projected=new LinkedHashMap<String,Blueprint.Port>();
        var used=new HashSet<String>();
        for(var stmt:contract.body()) {
            boolean readonly=stmt instanceof Ast.Block b && b.kind().equals("readonly");
            if(readonly)stmt=((Ast.Block)stmt).body().getFirst();
            if(!(stmt instanceof Ast.Port p))continue;
            var type=PortContracts.portType(scope==null?p.type():scope.resolveType(p.type(),args),args);
            for(int i=0;i<type.width();i++) {
                String name=type.label(p.name(),i);
                if(projected.containsKey(name))throw new IllegalArgumentException("DUPLICATE_PORT "+name);
                var actual=physical.get(name);
                boolean bit=type.width()==1 && !type.bus() && type.lane().equals("Signal<Bit>");
                if(actual==null && bit)actual=physical.get(type.bundle()?p.name():p.name()+"[0]");
                if(actual==null || !p.direction().equals(actual.direction()) || !type.lane().equals(actual.type())
                        || !readonly && actual.readonly() && !p.direction().equals("output"))
                    throw new IllegalArgumentException("IMPL_PORT "+p.direction()+" "+name+" "+type.lane());
                String aggregate=type.bundle()?type.name():null;
                if(!(bit && (actual.aggregate()==null || "Signal<Bits<1>>".equals(actual.aggregate())))
                        && (!Objects.equals(aggregate,actual.aggregate()) || type.bundle() && !Objects.equals(i,actual.lane())))
                    throw new IllegalArgumentException("IMPL_PORT "+name+" 要求 "+type.name()+"，实际 "+actual.aggregate());
                used.add(actual.name());
                projected.put(name,new Blueprint.Port(name,actual.direction(),actual.type(),actual.part(),actual.pos(),
                        actual.face(),actual.owner(),aggregate,type.bundle()?i:null,readonly||actual.readonly()));
                if(p.face()!=null && !Pos.dir(String.valueOf(eval.apply(p.face()))).equals(Pos.dir(actual.face())))
                    throw new IllegalArgumentException("IMPL_CONTACT "+name+" 接触面不符");
            }
        }
        for(var entry:physical.entrySet())if(!used.contains(entry.getKey()) && !entry.getValue().direction().equals("output"))
            throw new IllegalArgumentException("IMPL_PORT 存在未闭合的额外输入 "+entry.getKey());
        if(!physical.equals(projected)) {
            physical.clear();
            physical.putAll(projected);
        }
    }

    private static Map<String,Map<String,Integer>> contracts(Ast.Decl d,Map<String,Object> parameters) {
        var result=new TreeMap<String,Map<String,Integer>>();
        for(var stmt:d.body())if(stmt instanceof Ast.Block b) {
            List<Ast.Stmt> items=b.kind().equals("logic")?b.body():List.of(b);
            for(var child:items)if(child instanceof Ast.Block timing && timing.kind().equals("timing")) {
                String key=ClockContracts.clock(timing);
                if(result.putIfAbsent(key,ClockContracts.timing(timing,parameters))!=null)
                    throw new IllegalArgumentException("IMPL_TIMING 重复时钟 "+key);
            }
        }
        return result;
    }
    public static Map<String,Map<String,Integer>> timing(Ast.Decl contract,Map<String,Object> args,
                                                        Ast.Decl impl,Map<String,Object> bound) {
        var provided=contracts(impl,bound);
        var requested=contracts(contract,args);
        for(var clock:provided.keySet())if(!requested.containsKey(clock))
            throw new IllegalArgumentException("IMPL_TIMING 需要额外时钟契约 "+clock);
        for(var e:requested.entrySet()) {
            if(!provided.containsKey(e.getKey()))throw new IllegalArgumentException("IMPL_TIMING 未声明时钟 "+e.getKey());
            ClockContracts.satisfy(e.getValue(),provided.get(e.getKey()));
        }
        return provided;
    }

    public static void fit(Site site,Region body,Pos anchor,String up,String forward) {
        // PlacementSearch still chooses automatic rotations and translations. Holes in a component
        // remain available, so a fixed candidate is tested against its occupied cells only.
        if(site==null || site.allowed()==null || site.at()==null)return;
        Transform t=Transform.placement(anchor,site.at(),
                site.up()==null?up:site.up(),site.forward()==null?forward:site.forward(),site.mirror());
        var actual=body.transform(t);
        if(!actual.subtract(site.allowed()).isEmpty())
            throw new IllegalArgumentException("IMPL_SHAPE "+actual.min()+" .. "+actual.max());
    }

    /** Environment predicates with a known answer use the actual target; site predicates stay pending. */
    public static List<String> environment(Ast.Decl impl,TargetProfile profile,String dimension,boolean fixed) {
        var pending=new ArrayList<String>();
        for(var s:impl.body())if(s instanceof Ast.Block b && b.kind().equals("requires")) {
            for(var row:b.body()) {
                if(!(row instanceof Ast.Command c) || c.args().isEmpty())continue;
                var expr=c.args().getFirst();
                Boolean ok=null;
                if(expr instanceof Ast.Binary eq && Set.of("==","!=").contains(eq.op()) && eq.left() instanceof Ast.Name n) {
                    String actual=switch(n.name()) {
                        case "dimension" -> dimension;
                        case "minecraft" -> profile.minecraft();
                        case "loader" -> profile.loader();
                        default -> null;
                    };
                    String desired=switch(eq.right()) {
                        case Ast.Member m when m.target() instanceof Ast.Name mc && mc.name().equals("mc") ->
                            switch(m.name()) {case "nether"->"minecraft:the_nether";case "end"->"minecraft:the_end";default->"minecraft:"+m.name();};
                        case Ast.Literal l when l.kind().equals("string") -> l.text();
                        default -> null;
                    };
                    if(actual!=null && desired!=null)ok=(actual.equals(desired)==eq.op().equals("=="));
                }
                if(expr instanceof Ast.Call call && call.callee() instanceof Ast.Name name) {
                    if(Set.of("quasiConnectivity","zeroTick","updateOrder","orientationSensitive").contains(name.name())&&!fixed)
                        throw new IllegalArgumentException("IMPL_EXPLICIT "+name.name()+" 需 using 指定");
                    if(call.args().size()==1 && call.args().getFirst().value() instanceof Ast.Literal l) {
                        if(name.name().equals("hasMod"))ok=profile.mods().containsKey(l.text());
                        if(name.name().equals("hasBlock"))ok=profile.blocks().contains(l.text());
                    }
                }
                if(Boolean.FALSE.equals(ok))throw new IllegalArgumentException("IMPL_ENVIRONMENT "+row.span().location());
                if(ok==null)pending.add(row.span().location());
            }
        }
        return List.copyOf(pending);
    }
}
