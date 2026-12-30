package dev.rsl.compiler;

import com.google.gson.JsonObject;
import dev.rsl.compiler.Expansion.Frame;
import dev.rsl.core.Blueprint.Port;
import dev.rsl.core.Pos;
import dev.rsl.core.Semantics;
import dev.rsl.lang.Ast.*;
import dev.rsl.lang.Eval;
import dev.rsl.lang.SyntaxError;
import dev.rsl.space.PortOffset;
import dev.rsl.space.Transform;
import java.math.BigInteger;
import java.util.*;
import java.util.function.Supplier;

import static dev.rsl.compiler.Sources.*;

/** An offset is a direct require comparison, not an ordinary integer-valued function. */
final class OffsetConstraint {
    private static final List<String> PARAMETERS=List.of("a","b","d");

    static boolean named(Expr e) {
        return e instanceof Call c && c.callee() instanceof Name n && n.name().equals("portOffset");
    }

    private static Map<String,Expr> arguments(Call call) {
        if(call.args().size()!=3)throw error(call,"ARGUMENT_COUNT","portOffset 需要两个端口和一个方向");
        var result=new LinkedHashMap<String,Expr>();
        boolean named=false;
        for(var arg:call.args()) {
            if(named && arg.name()==null)throw error(arg,"ARGUMENT","位置参数必须在具名参数之前");
            named=arg.name()!=null;
            String name=named?arg.name():PARAMETERS.get(result.size());
            if(!PARAMETERS.contains(name))throw error(arg,"UNKNOWN_PARAMETER","portOffset."+name);
            if(result.put(name,arg.value())!=null)throw error(arg,"DUPLICATE_ARGUMENT","portOffset."+name);
        }
        return result;
    }

    static boolean check(SemanticChecks checker,SemanticChecks.Scope scope,Expr condition,Sources definitions) {
        if(!Semantics.isV3() || !(condition instanceof Binary b) ||
                !Set.of("==","!=","<","<=",">",">=").contains(b.op()) ||
                !(named(b.left()) || named(b.right())) || scope.lookup("portOffset")!=null ||
                definitions.visible(scope.owner).containsKey("portOffset"))return false;
        var call=(Call)(named(b.left())?b.left():b.right());
        if(!scope.owner.kind().equals("machine"))throw error(call,"PHASE","portOffset 只用于机器体 require");
        try {
            var args=arguments(call);
            var a=checker.endpoint(scope,args.get("a"));
            var z=checker.endpoint(scope,args.get("b"));
            checker.expect(scope,args.get("d"),SemanticType.DIR);
            var limit=call==b.left()?b.right():b.left();
            var type=checker.expression(scope,limit);
            if(!type.integer() || type.dynamic())throw error(limit,"TYPE","portOffset 需与展开期整数直接比较");
            checker.callType(scope,call,List.of(),List.of(a,z,SemanticType.DIR),SemanticType.INT);
            return true;
        } catch(SyntaxError ex) {
            throw error(call,ex.code(),definitions.text(call)+"，"+ex.getMessage());
        }
    }

    private record Contact(String name,String part,Integer lane,Pos position) {}

    /** Resolve a public path using the same visibility and partition mapping as placement. */
    private static Contact contact(Frame frame,String name,Node site) {
        var exposure=frame.expose.get(name);
        if(exposure!=null) {
            var pin=frame.internal.get(exposure.source());
            if(pin!=null)return new Contact(name,pin.part(),exposure.lane(),pin.pos());
        }
        Port pin=frame.ports.get(name);
        if(pin==null)pin=frame.internal.get(name);
        if(pin!=null)return new Contact(name,pin.part(),pin.lane(),pin.pos());
        int split=name.lastIndexOf('.');
        if(split<0)return null;
        var instance=frame.resolvePiece(name.substring(0,split),site,false,false);
        if(instance==null)return null;
        pin=instance.frame().ports.get(name.substring(split+1));
        if(pin==null)return null;
        return new Contact(name,instance.destination(pin.part()),pin.lane(),
                pin.pos()==null?null:instance.pose(pin.part()).at(pin.pos()));
    }

    private static Supplier<String> reference(Frame frame,Expr expr) {
        if(!(expr instanceof Index i) || i.indices().size()!=1)return frame.portPath(expr);
        var port=frame.portPath(i.target());
        var lane=frame.value(i.indices().getFirst());
        if(lane instanceof Eval.Range r) {
            if(!r.progression().length().equals(BigInteger.ONE))throw error(expr,"PORT_WIDTH","需要选中唯一接触格");
            lane=r.lo();
        }
        String suffix="["+lane+"]";
        return ()->port.get()+suffix;
    }

    private static Contact select(Frame frame,Expr expr,String name) {
        if(name.startsWith("self."))name=name.substring(5);
        var endpoint=contact(frame,name,expr);
        if(endpoint==null) {
            endpoint=contact(frame,name+"[0]",expr);
            if(endpoint==null)throw error(expr,"PORT_CONTACT",name+" 没有可见的物理触点");
            if(contact(frame,name+"[1]",expr)!=null)throw error(expr,"PORT_WIDTH",name+" 有多个触点，请选中一位");
        }
        return endpoint;
    }

    static Runnable capture(Frame frame,Call call,JsonObject measurement,Sources definitions) {
        var args=arguments(call);
        try {
            var from=reference(frame,args.get("a"));
            var to=reference(frame,args.get("b"));
            measurement.addProperty("axis",Pos.dir(String.valueOf(frame.value(args.get("d")))).axis());
            return ()->{
                try {
                    var a=select(frame,args.get("a"),from.get());
                    var b=select(frame,args.get("b"),to.get());
                    if(!a.part.equals(b.part))throw error(call,"CROSS_PART",a.name+" 位于 "+a.part+"，"+b.name+" 位于 "+b.part);
                    measurement.addProperty("part",a.part);
                    for(String side:List.of("source","destination")) {
                        var pin=side.equals("source")?a:b;
                        measurement.addProperty(side+"Port",pin.name);
                        measurement.addProperty(side+"Path",child(frame.path,pin.name));
                        if(pin.lane!=null)measurement.addProperty(side+"Lane",pin.lane);
                    }
                } catch(SyntaxError ex) {
                    throw error(call,ex.code(),definitions.text(call)+"，"+ex.getMessage());
                }
            };
        } catch(IllegalArgumentException ex) {
            throw error(call,ex instanceof SyntaxError e?e.code():"PORT_OFFSET",definitions.text(call)+"，"+ex.getMessage());
        }
    }

    private record End(String instance,Pos local) {
        Pos placed(Map<String,Transform> poses) {
            if(instance==null)return local;
            var pose=poses.get(instance);
            return pose==null?null:pose.at(local);
        }
    }

    private final JsonObject check,measurement;
    private final End a,b;
    private final Pos axis;

    OffsetConstraint(Frame frame,JsonObject check,JsonObject measurement) {
        this.check=check;
        this.measurement=measurement;
        a=end(frame,measurement.get("sourcePort").getAsString());
        b=end(frame,measurement.get("destinationPort").getAsString());
        axis=Pos.dir(measurement.get("axis").getAsString());
    }

    private End end(Frame frame,String name) {
        var exposure=frame.expose.get(name);
        if(exposure!=null)name=exposure.source();
        var pin=contact(frame,name,frame.decl);
        if(pin==null || pin.position==null)
            throw error(frame.decl,"PORT_CONTACT",check.get("text").getAsString()+"，"+name+" 没有物理触点");
        String instance=frame.containingPiece(name);
        if(instance==null)return new End(null,pin.position);
        var piece=frame.pieces.get(instance);
        // A mapped partition has already been projected into a fixed solver fragment.
        return new End(instance,piece.placement().mode().equals("parts")?pin.position:piece.transform().local(pin.position));
    }

    void check(Map<String,Transform> poses) {
        Pos start=a.placed(poses),end=b.placed(poses);
        if(start==null || end==null)return;
        long actual=PortOffset.distance(start,end,axis);
        if(!PortOffset.satisfies(check,actual))
            throw new IllegalArgumentException(check.get("text").getAsString()+"，"+measurement.get("sourcePath").getAsString()+
                    "@"+start.key()+" → "+measurement.get("destinationPath").getAsString()+"@"+end.key()+
                    " 沿 "+axis.axis()+" 实际 "+actual+" 格，要求 "+check.get("comparison").getAsString()+" "+check.get("limit"));
    }
}
