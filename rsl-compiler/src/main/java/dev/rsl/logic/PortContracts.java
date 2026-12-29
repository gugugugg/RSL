package dev.rsl.logic;

import com.google.gson.JsonObject;
import dev.rsl.core.Json;
import dev.rsl.core.Blueprint.Port;
import dev.rsl.core.Pos;
import dev.rsl.lang.Ast;
import dev.rsl.lang.Eval;
import dev.rsl.lang.Parser;
import dev.rsl.lang.Values;

import java.math.BigInteger;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/** An ordered bundle is expanded before geometry is transformed. Index zero is the least significant bit. */
public final class PortContracts {
    private PortContracts() {}

    public enum Medium { DIGITAL, ANALOG, PULSE, CLOCK, ITEM, ENTITY, FLUID, MECHANICAL, SPACE, CUSTOM }
    public record Type(String name, Medium medium, int width, boolean bundle) {
        public String lane() { return bundle ? "Signal<Bit>" : name; }
        public boolean bus() { return name.startsWith("Bus<"); }
        public String payload() {
            if(bus())return "Bits<"+width+">";
            return name.startsWith("Signal<") ? name.substring(7,name.length()-1) : name;
        }
        public boolean electrical() {
            return switch (medium) {
                case DIGITAL, ANALOG, PULSE, CLOCK -> true;
                default -> false;
            };
        }
        public String label(String base, int bit) { return bundle ? base+"["+bit+"]" : base; }
    }

    record Channel(String direction,Type declaration,int index,boolean readonly) {
        Port place(String name,String part,Pos at,String face,String owner) {
            return new Port(name,direction,declaration.lane(),part,at,face,owner,
                    declaration.bundle()?declaration.name():null,declaration.bundle()?index:null,readonly);
        }
    }

    private static final Pattern VECTOR = Pattern.compile("(Bits|Bus)<(.+)>");
    private static final Pattern SCALAR = Pattern.compile("(?:U?Int(?:8|16|32|64)?|Float(?:32|64)?|BigInt|Char|String|"+
            "PositiveInt|Power|Bool|Bit|Duration|WallDuration|Length|Angle|Frequency|ItemCount)(?:\\[.*])?");
    private static final Set<String> DIRECTIONS = Set.of("input","output","inout");

    /** Only total operations on integer literals may establish a bound on an unselected branch. */
    private static BigInteger exact(Ast.Expr expr) {
        if(expr instanceof Ast.Literal l && l.kind().equals("int") && l.unit().isEmpty())
            return ((Values.IntLiteral)Values.literal(l)).value();
        if(expr instanceof Ast.Unary u && Set.of("+","-").contains(u.op())) {
            var v=exact(u.value());
            return v!=null && u.op().equals("-") ? v.negate() : v;
        }
        if(expr instanceof Ast.Binary b) {
            BigInteger a=exact(b.left()),z=exact(b.right());
            if(a!=null && z!=null)return switch(b.op()) {
                case "+" -> a.add(z);
                case "-" -> a.subtract(z);
                case "*" -> a.multiply(z);
                case "div" -> z.signum()==0?null:a.divide(z);
                case "%" -> z.signum()==0?null:a.remainder(z);
                default -> null;
            };
        }
        return null;
    }

    public static Integer staticInteger(Ast.Expr expr) {
        var value=exact(expr);
        return value==null || value.bitLength()>31 ? null : value.intValueExact();
    }

    private static void bound(int width,BigInteger index,Ast.Expr expr,String code) {
        if(index!=null && (index.signum()<0 || width>=0 && index.compareTo(BigInteger.valueOf(width))>=0))
            throw Synthesizer.error(expr,code+" "+index+" 超出合法范围 "+(width<0?"0..":"0..<"+width));
    }

    public static void checkStaticShift(int width,Ast.Expr expr) {
        checkStaticShift(width,expr,exact(expr));
    }
    public static void checkStaticShift(int width,Ast.Expr expr,BigInteger amount) {
        bound(width,amount,expr,"LOGIC_SHIFT");
    }

    /** Return the actual number of selected positions, including a possibly non-unit final step. */
    public static int checkStaticIndex(int width,Ast.Expr expr) {
        return checkStaticIndex(width,expr,PortContracts::exact);
    }
    public static int checkStaticIndex(int width,Ast.Expr expr,Function<Ast.Expr,BigInteger> known) {
        Ast.Binary stepped=expr instanceof Ast.Binary b && b.op().equals("step")?b:null;
        var sequence=stepped==null?expr:stepped.left();
        if(!(sequence instanceof Ast.Binary range) || !Set.of("..<","..=").contains(range.op())) {
            var index=known.apply(expr);
            bound(width,index,expr,"LOGIC_INDEX");
            return index==null?-1:1;
        }
        BigInteger lo=known.apply(range.left()),hi=known.apply(range.right());
        bound(width,lo,range.left(),"LOGIC_INDEX");
        BigInteger step=stepped==null?BigInteger.ONE:known.apply(stepped.right());
        if(step!=null && step.signum()==0)throw Synthesizer.error(expr,"LOGIC_INDEX 位切片步长不能为零");
        if(lo==null || hi==null)return -1;
        BigInteger delta=hi.subtract(lo);
        boolean inclusive=range.op().equals("..=");
        if(!inclusive && delta.signum()==0)throw Synthesizer.error(expr,"LOGIC_INDEX 空切片不能形成位组");
        if(step==null)return -1;
        if(delta.signum()!=0 && delta.signum()!=step.signum())
            throw Synthesizer.error(expr,stepped==null?"LOGIC_INDEX 降序切片需要显式负步长，如 step -1":"LOGIC_INDEX 步长必须指向切片终点");
        BigInteger distance=inclusive?delta.abs():delta.abs().subtract(BigInteger.ONE);
        BigInteger count=distance.divide(step.abs()).add(BigInteger.ONE);
        bound(width,lo.add(count.subtract(BigInteger.ONE).multiply(step)),expr,"LOGIC_INDEX");
        if(count.bitLength()>31)throw Synthesizer.error(expr,"PORT_WIDTH 位序列过长 "+count);
        return count.intValueExact();
    }

    public static Type portType(String source,Map<String,Object> params) {
        Type resolved=type(source,params);
        if(SCALAR.matcher(resolved.name()).matches() || resolved.name().startsWith("Bits<"))
            throw new IllegalArgumentException("PORT_TYPE "+resolved.name()+" 是普通值，电气接口须声明 Signal<载荷>");
        return resolved;
    }

    public static Type type(String source, Map<String,Object> params) {
        String t=source.strip().replaceAll("\\s*([<>,])\\s*","$1");
        if(t.equals("Signal<Int[0..=15]>") || t.equals("Signal<Int64[0..=15]>"))t="Signal<Power>";
        boolean signal=t.startsWith("Signal<") && t.endsWith(">");
        String payload=signal ? t.substring(7,t.length()-1) : t;
        var vector=VECTOR.matcher(payload);
        if(vector.matches()) {
            if(signal && vector.group(1).equals("Bus"))
                throw new IllegalArgumentException("PORT_TYPE Bus 是物理总线，不能作为 Signal 载荷");
            var key=vector.group(2);
            int n;
            if(params.containsKey(key)) n=Values.integer(params.get(key));
            else if(key.matches("-?[0-9]+")) n=Values.integer(new BigInteger(key));
            else if(key.startsWith("(") && key.endsWith(")"))
                n=Values.integer(new Eval(Map.of(),"<width>").eval(Parser.parseExpression("<width>",key),params));
            else throw new IllegalArgumentException("PORT_WIDTH 未绑定的位宽 "+key);
            if(n<1) throw new IllegalArgumentException("PORT_WIDTH 位宽必须为正数 "+n);
            String resolved=vector.group(1)+"<"+n+">";
            return new Type(signal?"Signal<"+resolved+">":resolved,Medium.DIGITAL,n,true);
        }
        String base=payload.split("<",2)[0];
        if(signal && !Set.of("Bool","Bit","Power").contains(payload))
            throw new IllegalArgumentException("PORT_ENCODING "+t+" 需要已知的载荷上界和通道编码");
        if(!signal && Set.of("Array","List","Map","Set","Range","String","BigInt").contains(base))
            throw new IllegalArgumentException("PORT_ENCODING "+t+" 缺少物理编码和通道映射");
        var medium=switch(base) {
            case "Bool","Bit" -> Medium.DIGITAL;
            case "Power" -> Medium.ANALOG;
            case "Pulse" -> Medium.PULSE;
            case "Clock" -> Medium.CLOCK;
            case "Item","ItemStack","Items","ItemFlow","Hopper" -> Medium.ITEM;
            case "Entity","EntityFlow","Rail" -> Medium.ENTITY;
            case "Fluid","Water","FluidFlow" -> Medium.FLUID;
            case "Mechanical","Motion","Piston" -> Medium.MECHANICAL;
            case "Space","Region" -> Medium.SPACE;
            case "Signal","Bits","Bus","" -> throw new IllegalArgumentException("PORT_TYPE 缺少载荷或位宽 "+t);
            default -> Medium.CUSTOM;
        };
        return new Type(t,medium,1,false);
    }

    public static void validate(Port port) {
        Pos.dir(port.face());
        logicalPort(port);
    }

    private static void logicalPort(Port port) {
        if(!DIRECTIONS.contains(port.direction())) throw new IllegalArgumentException("PORT_DIRECTION "+port.name());
        portType(port.type(),Map.of());
        if(port.aggregate()!=null) {
            Type declaration=portType(port.aggregate(),Map.of());
            if(!declaration.bundle() || !port.type().equals(declaration.lane())
                    || port.lane()==null || port.lane()<0 || port.lane()>=declaration.width())
                throw new IllegalArgumentException("PORT_ENCODING "+port.name()+" 与 "+port.aggregate()+" 通道不匹配");
        } else if(port.lane()!=null)throw new IllegalArgumentException("PORT_ENCODING "+port.name()+" 缺少原始位组类型");
    }

    public static void check(Port from, Port to) {
        check(from,to,false);
    }

    public static void check(Port from, Port to, boolean explicitMapping) {
        check(from,to,explicitMapping,"auto");
    }

    public static void check(Port from, Port to, boolean explicitMapping,String using) {
        validate(from);
        validate(to);
        checkLogical(from,to,explicitMapping,using);
    }

    /** A logical lane has a direction and payload even before a template assigns its contact face. */
    public static void checkLogical(Port from,Port to,boolean explicitMapping) {
        checkLogical(from,to,explicitMapping,"auto");
    }

    public static void checkLogical(Port from,Port to,boolean explicitMapping,String using) {
        logicalPort(from);
        logicalPort(to);
        checkConnector(from,using);
        String names=from.name()+" -> "+to.name();
        if(to.readonly())throw new IllegalArgumentException("READONLY "+to.name()+" 是只读触点");
        if(from.direction().equals("input") || to.direction().equals("output"))
            throw new IllegalArgumentException("PORT_DIRECTION "+names+" ("+from.direction()+" -> "+to.direction()+")");
        var a=type(from.type(),Map.of());
        var b=type(to.type(),Map.of());
        if(a.width()!=b.width()) throw new IllegalArgumentException("PORT_WIDTH "+names+" "+a.width()+" -> "+b.width());
        if(threshold(using)) {
            if(a.medium()!=Medium.ANALOG || !b.name().equals("Signal<Bool>"))
                throw new IllegalArgumentException("CONNECTOR_TYPE Threshold 需要 Signal<Power> -> Signal<Bool>，实际 "+names);
        } else if(a.medium()!=b.medium() || !a.name().equals(b.name()))
            throw new IllegalArgumentException("PORT_TYPE "+names+" "+a.name()+" -> "+b.name());
        if(!explicitMapping && isBus(from)!=isBus(to))
            throw new IllegalArgumentException("PORT_MAPPING "+names+" 总线与位组须以显式下标或有序切片声明通道映射");
        if(!explicitMapping && from.lane()!=null && to.lane()!=null && !from.lane().equals(to.lane()))
            throw new IllegalArgumentException("PORT_MAPPING "+names+" 改变通道顺序须显式选择下标或切片");
    }

    /** Native selectors have transport requirements of their own, even for two otherwise identical pins. */
    public static void checkConnector(Port from,String using) {
        if(using==null || using.equals("auto"))return;
        var type=portType(from.type(),Map.of());
        String name=using.strip().toLowerCase(Locale.ROOT).split("[<(]",2)[0];
        boolean accepted=switch(name) {
            case "space","region" -> type.medium()==Medium.SPACE;
            case "item","items","itemstack","itemflow","hopper" -> type.medium()==Medium.ITEM;
            case "entity","entityflow","rail","portallink" -> type.medium()==Medium.ENTITY;
            case "fluid","water","fluidflow" -> type.medium()==Medium.FLUID;
            case "mechanical","motion","piston" -> type.medium()==Medium.MECHANICAL;
            case "redstone","signal" -> type.electrical();
            case "clock" -> type.medium()==Medium.CLOCK;
            case "pulse" -> type.medium()==Medium.PULSE;
            case "threshold" -> type.medium()==Medium.ANALOG;
            default -> true;
        };
        if(!accepted)throw new IllegalArgumentException("CONNECTOR_TYPE "+using+" 无法传输 "+from.name()+" 的 "+from.type());
    }

    private static boolean isBus(Port p) {
        return p.aggregate()!=null && p.aggregate().startsWith("Bus<");
    }

    private static boolean threshold(String using) {
        if(using==null)return false;
        String id=using.replaceAll("\\s+","").toLowerCase(Locale.ROOT);
        if(id.startsWith("threshold(") && !id.equals("threshold()") && !id.equals("threshold(1)"))
            throw new IllegalArgumentException("CONNECTOR_MISSING "+using+" 需要对应参考强度的比较器");
        return id.equals("threshold") || id.equals("threshold()") || id.equals("threshold(1)");
    }

    /** The receiver's predicate, expressed independently of a particular path through the layout. */
    public static JsonObject contract(Port from,Port to,String using) {
        var kind=type(from.type(),Map.of()).medium();
        var conversion=threshold(using);
        var relation=conversion?"threshold":switch(kind) {
            case DIGITAL -> from.aggregate()==null?"level":"orderedBits";
            case ANALOG -> "equalPower";
            case CLOCK -> "clockEdges";
            case PULSE -> "pulseEdges";
            case ITEM -> "conserveItems";
            case FLUID -> "fluidFlow";
            case ENTITY -> "entityPassage";
            case MECHANICAL -> "stroke";
            case SPACE -> "clearance";
            case CUSTOM -> "declared";
        };
        var connector=using==null || using.equals("auto")?switch(kind) {
            case DIGITAL,ANALOG,CLOCK,PULSE -> "redstone";
            case ITEM -> "hopper";
            case ENTITY -> "passage";
            case FLUID -> "water";
            case MECHANICAL -> "push";
            case SPACE -> "space";
            case CUSTOM -> from.type();
        }:using;
        var contract=Json.obj("medium",kind.name(),"sourceType",from.type(),"destinationType",to.type(),
                "sourceAggregate",from.aggregate(),"destinationAggregate",to.aggregate(),
                "sourceLane",from.lane(),"destinationLane",to.lane(),"connectorId",connector,
                "version","1.2","protocolId","rsl/"+relation+"/1","relation",relation,"pairing","FIFO",
                "earliestGt",conversion?2:0,"latestGt",Integer.MAX_VALUE,"pulseGt",Integer.MAX_VALUE,
                "minimumPower",1,"maxSkewGt",Integer.MAX_VALUE,"maxFanout",Integer.MAX_VALUE,
                "environment",List.of(),"boundary","receiver");
        contract.addProperty("observation","boundary");
        contract.add("criteria",Json.GSON.toJsonTree(switch(kind) {
            case ITEM -> List.of("stackIdentity","direction","inventoryBalance","arrival","observedThroughput");
            case FLUID -> List.of("fluidType","continuousChannel","flowDirection","outlet");
            case MECHANICAL -> List.of("axis","stroke","payload","clearance");
            case SPACE -> List.of("opposedFaces","clearance");
            case ENTITY -> List.of("type","uuid","direction","arrival","clearance");
            case DIGITAL -> from.aggregate()==null?List.of("level","stability"):List.of("laneMap","level","stability","skew");
            case PULSE,CLOCK -> List.of("edges","high","low","period");
            case ANALOG -> List.of(conversion?"threshold":"equalPower","stability");
            case CUSTOM -> List.of("declaredRelation");
        }));
        if(kind==Medium.ENTITY) {
            contract.addProperty("pairing","KEYED");
            contract.addProperty("matchKey","uuid");
        }
        if(conversion)contract.addProperty("threshold",1);
        return contract;
    }

    public static JsonObject crossPartition(Port from,Port to,String using) {
        if(using==null || using.equals("auto"))
            throw new IllegalArgumentException("CROSS_PART 不同分区之间需要显式物理连接器");
        if(!using.equals("PortalLink"))
            throw new IllegalArgumentException("CONNECTOR_MISSING 没有登记跨分区连接器 "+using);
        if(type(from.type(),Map.of()).medium()!=Medium.ENTITY || type(to.type(),Map.of()).medium()!=Medium.ENTITY)
            throw new IllegalArgumentException("CONNECTOR_TYPE PortalLink 只接受实体通道 "+from.type()+" -> "+to.type());
        var rule=contract(from,to,using);
        rule.addProperty("protocolId","rsl/entityPortal/1");
        rule.addProperty("relation","entityPortal");
        rule.addProperty("pairing","KEYED");
        rule.addProperty("matchKey","uuid");
        rule.add("environment",Json.GSON.toJsonTree(List.of("compatibleDimensions","pairedGates","loadedEndpoints")));
        return rule;
    }

    /** The same sink can have several public aliases. Its local pin identity survives placement. */
    public record Pin(String part, String owner, Pos pos, Pos face) {
        static Pin of(Port p) { return new Pin(p.part(),p.owner(),p.pos(),Pos.dir(p.face())); }
    }

    public static void connection(Port from, Port to, Map<Pin,String> drivers) {
        connection(from,to,drivers,false);
    }

    public static void connection(Port from, Port to, Map<Pin,String> drivers, boolean explicitMapping) {
        connection(from,to,drivers,explicitMapping,"auto");
    }

    public static void connection(Port from, Port to, Map<Pin,String> drivers, boolean explicitMapping,String using) {
        check(from,to,explicitMapping,using);
        Pin sink=Pin.of(to);
        if(sink.equals(Pin.of(from))) throw new IllegalArgumentException("PORT_LOOP "+from.name()+" -> "+to.name());
        String old=drivers.putIfAbsent(sink,from.name());
        if(old!=null) throw new IllegalArgumentException("MULTI_DRIVER "+old+" 和 "+from.name()+" 同时驱动 "+to.name());
    }
}
