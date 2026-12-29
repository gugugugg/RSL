package dev.rsl.compiler;

import com.google.gson.*;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Json;
import dev.rsl.lang.Ast.*;
import dev.rsl.lang.Eval;
import dev.rsl.logic.PortContracts;
import java.util.*;

import static dev.rsl.compiler.Sources.*;
import static dev.rsl.lang.Values.*;

/** Compile declarations without reading a port as an ordinary build-time value. */
final class TransportContracts {
    private final Expansion.Frame frame;
    private final Map<String,Blueprint.Port> ports=new LinkedHashMap<>();

    TransportContracts(Expansion.Frame frame) {
        this.frame=frame;
        for(var stmt:frame.decl.body()) {
            var port=frame.portOf(stmt);
            if(port==null)continue;
            var type=PortContracts.portType(frame.eval.resolveType(port.type(),frame.vars),frame.vars);
            for(int i=0;i<type.width();i++) {
                String name=type.label(port.name(),i);
                ports.put(name,new Blueprint.Port(name,port.direction(),type.lane(),frame.part,null,null,
                        frame.path,type.bundle()?type.name():null,type.bundle()?i:null,stmt instanceof Block));
            }
        }
        ports.putAll(frame.ports);
    }

    static boolean record(Expr expression) {
        return expression instanceof Call c && c.callee() instanceof Name n &&
                Set.of("transfer","contracts","sampled","pulse","startSequence").contains(n.name());
    }

    JsonObject read(Expr expr) {
        if(expr instanceof Name n && frame.vars.get(n.name()) instanceof JsonObject value && value.has("protocolId"))
            return value.deepCopy();
        if(!(expr instanceof Call c) || !(c.callee() instanceof Name n))
            throw error(expr,"CONTRACT","需要传输或启动记录");
        return switch(n.name()) {
            case "contracts" -> {
                var args=args(c,"records");
                var contracts=new JsonArray();
                for(var e:items(args.get("records"),c)) {
                    var value=read(e);
                    if(!kind(value,"transfer"))throw error(e,"CONTRACT","需要传输记录");
                    contracts.add(value);
                }
                yield Json.obj("protocolId","contracts","records",contracts);
            }
            case "transfer" -> transfer(c);
            case "pulse" -> pulse(c);
            case "sampled" -> sampled(c);
            case "startSequence" -> startup(c);
            default -> throw error(c,"CONTRACT","未知传输或启动记录 "+n.name());
        };
    }

    static boolean kind(JsonObject record,String key) { return key.equals(record.get("protocolId").getAsString()); }

    /** Combine the receiver's input conditions with the restrictions of the selected driving stage. */
    static void link(Expansion.Frame frame,String source,String receiver,JsonArray obligations,JsonObject protocol) {
        var outputs=aliases(frame,source);
        var inputs=aliases(frame,receiver);
        for(var item:obligations) {
            var check=item.getAsJsonObject();
            var op=check.get("operation").getAsString();
            if(op.equals("timing") && check.has("clock") && inputs.contains(check.get("clock").getAsString())) {
                if(check.has("windowGt"))minimum(protocol,"pulseGt",check.getAsJsonObject("windowGt"),"minHigh");
                continue;
            }
            if(!op.equals("transfer"))continue;
            var rule=check.getAsJsonObject("protocol");
            if(rule.has("clock") && inputs.contains(rule.get("clock").getAsString()))
                minimum(protocol,"pulseGt",rule.getAsJsonObject("windowGt"),"minHigh");
            if(matches(rule,"destinations",outputs)) {
                minimum(protocol,"maxFanout",rule,"maxFanout");
                minimum(protocol,"pulseGt",rule,"stableGt");
                geometry(protocol,rule);
            }
            if(!matches(rule,"sources",inputs))continue;
            geometry(protocol,rule);
            minimum(protocol,"pulseGt",rule,"pulseGt");
            minimum(protocol,"pulseGt",rule,"minHighGt");
            minimum(protocol,"maxSkewGt",rule,"maxSkewGt");
            int power=rule.get("minimumPower").getAsInt();
            if(power>protocol.get("minimumPower").getAsInt())protocol.addProperty("minimumPower",power);
        }
    }

    private static void geometry(JsonObject protocol,JsonObject rule) {
        for(String key:List.of("capacity","clearance"))if(rule.has(key)) {
            int need=rule.get(key).getAsInt();
            if(!protocol.has(key) || need>protocol.get(key).getAsInt())protocol.addProperty(key,need);
        }
    }

    static void resolveReceiver(Expansion.Frame frame,JsonObject edge,JsonObject protocol) {
        String pin=edge.get("to").getAsString();
        while(true) {
            var alias=frame.containingPiece(pin);
            if(alias==null || alias.equals(pin))return;
            frame=frame.pieces.get(alias).frame();
            String local=pin.substring(alias.length()+1);
            var detail=frame.portDetails.get(local);
            if(detail!=null && detail.has("minimumPower")) {
                int n=detail.get("minimumPower").getAsInt();
                if(n>protocol.get("minimumPower").getAsInt()) {
                    protocol.add("declaredMinimumPower",protocol.get("minimumPower"));
                    protocol.addProperty("minimumPower",n);
                }
                return;
            }
            var forwarded=frame.expose.get(local);
            if(forwarded==null)return;
            pin=forwarded.source();
        }
    }

    private static Set<String> aliases(Expansion.Frame frame,String pin) {
        var result=new LinkedHashSet<String>();
        while(result.add(child(frame.path,pin))) {
            var alias=frame.containingPiece(pin);
            if(alias==null || alias.equals(pin))break;
            var body=frame.pieces.get(alias).frame();
            var forwarded=body.expose.get(pin.substring(alias.length()+1));
            if(forwarded==null)break;
            frame=body;
            pin=forwarded.source();
        }
        return result;
    }
    private static boolean matches(JsonObject rule,String group,Set<String> names) {
        for(var lane:rule.getAsJsonArray(group))if(names.contains(lane.getAsString()))return true;
        return false;
    }
    private static void minimum(JsonObject target,String key,JsonObject rule,String field) {
        if(rule.has(field)) {
            int n=rule.get(field).getAsInt();
            if(n>=0 && (n>0 || key.equals("maxSkewGt")) && n<target.get(key).getAsInt())target.addProperty(key,n);
        }
    }

    private Map<String,Expr> args(Call c,String... keys) {
        var result=new LinkedHashMap<String,Expr>();
        var known=Set.of(keys);
        for(int i=0;i<c.args().size();i++) {
            var arg=c.args().get(i);
            String name=arg.name();
            if(name==null && i<keys.length)name=keys[i];
            if(name==null || !known.contains(name))throw error(arg,"UNKNOWN_PARAMETER",String.valueOf(name));
            if(result.putIfAbsent(name,arg.value())!=null)throw error(arg,"DUPLICATE_ARGUMENT",name);
        }
        return result;
    }

    private List<Expr> items(Expr expr,Call call) {
        if(!(expr instanceof ArrayLiteral a) || a.items().isEmpty())throw error(call,"CONTRACT","需非空记录数组");
        return a.items();
    }

    private List<Blueprint.Port> pins(Expr expr,String direction,Call call) {
        if(expr==null)throw error(call,"CONTRACT","缺少"+direction+" 端口引用");
        var result=new ArrayList<Blueprint.Port>();
        if(expr instanceof Index index && index.indices().size()==1 &&
                frame.value(index.indices().getFirst()) instanceof Eval.Range range) {
            String base=frame.ref(index.target());
            for(var i:range.values()) {
                String key=base+"["+i+"]";
                if(!ports.containsKey(key))throw error(expr,"PORT_INDEX",key);
                result.add(ports.get(key));
            }
        } else {
            String name=frame.ref(expr);
            if(ports.containsKey(name))result.add(ports.get(name));
            else for(int i=0;ports.containsKey(name+"["+i+"]");i++)result.add(ports.get(name+"["+i+"]"));
        }
        if(result.isEmpty())throw error(expr,"CONTRACT_PORT","需要已声明的公开端口 "+frame.ref(expr));
        for(var p:result)if(!direction.equals(p.direction()) && !"inout".equals(p.direction()))
            throw error(expr,"PORT_DIRECTION",p.name()+" 需为 "+direction);
        return result;
    }

    private String pin(Expr expr,String direction,Call call,boolean clock) {
        var pins=pins(expr,direction,call);
        var first=pins.getFirst();
        var type=PortContracts.portType(first.type(),Map.of());
        if(pins.size()!=1 || !type.electrical() || clock && !first.type().equals("Clock"))
            throw error(expr,"CONTRACT_PORT","需要"+(clock?"时钟":"单通道电信号"));
        return child(frame.path,first.name());
    }

    private int time(Map<String,Expr> args,String key,Call call) {
        var e=args.get(key);
        if(e==null)throw error(call,"CONTRACT_TIME","缺少 "+key);
        Object value=frame.value(e);
        if(!isTime(value))throw error(e,"CONTRACT_TIME",key+" 需非负时长");
        int n;
        try { n=ticks(value); }
        catch(IllegalArgumentException | ArithmeticException invalid) {
            throw error(e,"CONTRACT_TIME",key+" 需整游戏刻，"+invalid.getMessage());
        }
        if(n<0)throw error(e,"CONTRACT_TIME",key+" 需非负时长");
        if(n==0 && Set.of("pulse","minPeriod","minHigh","minLow").contains(key))
            throw error(e,"CONTRACT_TIME",key+" 需正时长");
        return n;
    }

    private String property(Expr expr,String defaultValue) {
        if(expr==null)return defaultValue;
        if(expr instanceof Name n && !frame.vars.containsKey(n.name()))return n.name();
        Object value=frame.value(expr);
        if(value instanceof String s)return s;
        throw error(expr,"CONTRACT_PROPERTY","需要契约关系名");
    }

    private JsonObject sampled(Call c) {
        var args=args(c,"clock","setup","hold","validAfter","minPeriod","minHigh","minLow");
        var window=new LinkedHashMap<String,Integer>();
        for(String key:List.of("setup","hold","validAfter","minPeriod"))window.put(key,time(args,key,c));
        for(String key:List.of("minHigh","minLow"))if(args.containsKey(key))window.put(key,time(args,key,c));
        if(window.get("validAfter")>=window.get("minPeriod") ||
                (long)window.getOrDefault("minHigh",0)+window.getOrDefault("minLow",0)>window.get("minPeriod"))
            throw error(c,"TIMING_WINDOW","采样契约的输出建立时间或脉宽超出周期");
        return Json.obj("protocolId","sampled","clock",pin(args.get("clock"),"input",c,true),"windowGt",window);
    }

    private JsonObject transfer(Call c) {
        var args=args(c,"source","destination","relation","path","delay","earliest","pulse","maxSkew",
                "minPeriod","minHigh","minLow","maximumFanout","threshold","minimumPower","stable","capacity","clearance");
        var inputs=pins(args.get("source"),"input",c);
        var outputs=pins(args.get("destination"),"output",c);
        if(inputs.size()!=outputs.size())throw error(c,"PORT_WIDTH","传输关系两侧位宽不同");
        var a=inputs.getFirst();
        var b=outputs.getFirst();
        var protocol=PortContracts.contract(a,b,"auto");
        String relation=property(args.get("relation"),"identity");
        if(relation.equals("identity") && !a.type().equals(b.type()))
            throw error(c,"CONTRACT_RELATION","不同载荷不能隐式等值转换");
        if(relation.equals("threshold") && (!a.type().equals("Signal<Power>") || !b.type().equals("Signal<Bool>")))
            throw error(c,"CONTRACT_RELATION","阈值转换要求模拟输入和布尔输出");
        protocol.addProperty("protocolId","transfer");
        protocol.addProperty("relation",relation);
        protocol.addProperty("observation","boundary");
        protocol.add("sources",Json.GSON.toJsonTree(inputs.stream().map(p->child(frame.path,p.name())).toList()));
        protocol.add("destinations",Json.GSON.toJsonTree(outputs.stream().map(p->child(frame.path,p.name())).toList()));
        var path=args.get("path");
        if(path==null || path instanceof Name name && name.name().equals("combinational")) {
            protocol.addProperty("path","combinational");
        } else {
            var sampled=read(path);
            if(!kind(sampled,"sampled"))throw error(path,"CONTRACT_PATH","需声明组合路径或取样边界");
            protocol.addProperty("path","sampled");
            protocol.add("clock",sampled.get("clock"));
            protocol.add("windowGt",sampled.get("windowGt"));
            protocol.add("latestGt",sampled.getAsJsonObject("windowGt").get("validAfter"));
        }
        for(String key:List.of("delay","earliest","pulse","maxSkew","minPeriod","minHigh","minLow","stable"))
            if(args.containsKey(key))protocol.addProperty(key.equals("delay")?"latestGt":key+"Gt",time(args,key,c));
        if(protocol.has("minPeriodGt")) {
            long high=protocol.has("minHighGt")?protocol.get("minHighGt").getAsInt():0;
            long low=protocol.has("minLowGt")?protocol.get("minLowGt").getAsInt():0;
            if(args.containsKey("pulse"))high=Math.max(high,protocol.get("pulseGt").getAsInt());
            if(high+low>protocol.get("minPeriodGt").getAsInt())
                throw error(c,"TIMING_WINDOW","脉宽之和超出最小周期");
        }
        if(protocol.get("earliestGt").getAsInt()>protocol.get("latestGt").getAsInt())
            throw error(c,"TIMING_WINDOW","最早变化晚于最迟有效时刻");
        for(String key:List.of("maximumFanout","threshold","minimumPower"))if(args.containsKey(key)) {
            int n=integer(frame.value(args.get(key)));
            if(n<1 || !key.equals("maximumFanout") && n>15)throw error(args.get(key),"CONTRACT_LIMIT",key);
            protocol.addProperty(key.equals("maximumFanout")?"maxFanout":key,n);
        }
        for(String key:List.of("capacity","clearance"))if(args.containsKey(key)) {
            String expected=key.equals("capacity")?"ITEM":"SPACE";
            if(!expected.equals(protocol.get("medium").getAsString()) ||
                    !expected.equals(PortContracts.portType(b.type(),Map.of()).medium().name()))
                throw error(args.get(key),"CONTRACT_MEDIUM",key+" 只用于 "+expected+" 接口");
            int n=integer(frame.value(args.get(key)));
            if(n<1)throw error(args.get(key),"CONTRACT_LIMIT",key+" 需要正整数");
            protocol.addProperty(key,n);
        }
        if(relation.equals("threshold") && !protocol.has("threshold"))
            throw error(c,"CONTRACT_LIMIT","阈值转换需要 threshold");
        return protocol;
    }

    private JsonObject pulse(Call c) {
        var args=args(c,"port","width");
        int width=time(args,"width",c);
        if(width==0)throw error(c,"CONTRACT_TIME","启动脉冲必须有实际宽度");
        return Json.obj("protocolId","pulse","port",pin(args.get("port"),"input",c,false),"widthGt",width);
    }

    private JsonObject startup(Call c) {
        var args=args(c,"actions","ready","within");
        var actions=new JsonArray();
        for(var expr:items(args.get("actions"),c)) {
            var step=read(expr);
            if(!kind(step,"pulse"))throw error(expr,"STARTUP","需要启动脉冲");
            actions.add(step);
        }
        return Json.obj("protocolId","startup","actions",actions,
                "ready",pin(args.get("ready"),"output",c,false),"withinGt",time(args,"within",c));
    }
}
