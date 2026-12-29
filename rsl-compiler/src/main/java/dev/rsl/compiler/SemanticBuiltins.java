package dev.rsl.compiler;

import dev.rsl.compiler.SemanticChecks.Scope;
import dev.rsl.compiler.SemanticChecks.Phase;
import dev.rsl.lang.Ast.*;
import dev.rsl.logic.PortContracts;
import java.util.*;

import static dev.rsl.compiler.SemanticType.*;
import static dev.rsl.compiler.SemanticType.Stage.*;
import static dev.rsl.compiler.Sources.error;

/** Source signatures for the prelude and the build, site and trial primitives. */
final class SemanticBuiltins {
    private final SemanticChecks check;
    SemanticBuiltins(SemanticChecks check) { this.check=check; }

    boolean method(String name) {
        return switch (name) {
            case "len","size","count","keys","values","contains","map","filter","fold","slice","at",
                 "insert","append","put","remove","union","difference","intersection","intersect","subtract",
                 "inflate","translate","history" -> true;
            default -> false;
        };
    }

    private final class Arguments {
        final Scope scope;
        final Call site;
        final String name;
        final List<Arg> args;
        final SemanticType[] paramTypes;
        List<String> formals=List.of();
        SemanticType dependencies=HOLE;
        Arguments(Scope scope, Call site, String name, Expr receiver) {
            this.scope=scope;
            this.site=site;
            this.name=name;
            args=new ArrayList<>();
            if (receiver!=null) args.add(new Arg(null,receiver,receiver.span()));
            args.addAll(site.args());
            paramTypes=new SemanticType[args.size()];
            var named=new HashSet<String>();
            for (Arg a:args) {
                if (a.name()==null && !named.isEmpty()) throw error(a,"ARGUMENT","位置参数必须在具名参数之前");
                if (a.name()!=null && !named.add(a.name())) throw error(a,"DUPLICATE_ARGUMENT",a.name());
            }
        }
        int size() { return args.size(); }
        Expr expr(int i) { return args.get(i).value(); }
        String formal(int i) { return args.get(i).name()==null?formals.get(i):args.get(i).name(); }
        void count(int n) { count(n,n); }
        void count(int min, int max) {
            if (size()<min || size()>max) throw error(site,"ARGUMENT_COUNT",name+" 的实参数量不正确，需要 "+
                    (min==max?String.valueOf(min):min+" 至 "+max)+" 个");
        }
        void names(String... names) {
            formals=List.of(names);
            Set<String> valid=Set.of(names), seen=new HashSet<>();
            for (int i=0;i<size();i++) {
                Arg arg=args.get(i);
                if (arg.name()==null && i>=names.length) continue;
                String key=arg.name()==null?names[i]:arg.name();
                if (!valid.contains(key)) throw error(arg,"UNKNOWN_PARAMETER",name+"."+key);
                if (!seen.add(key)) throw error(arg,"DUPLICATE_ARGUMENT",name+"."+key);
            }
        }
        SemanticType track(SemanticType t) {
            dependencies=dependencies.depend(t);
            return t;
        }
        SemanticType get(int i) { return paramTypes[i]=track(check.expression(scope,expr(i))); }
        SemanticType expect(int i, SemanticType target) {
            SemanticType t=track(check.expect(scope,expr(i),target));
            paramTypes[i]=target;
            return t;
        }
        SemanticType ref(int i) { return paramTypes[i]=check.reference(scope,expr(i)); }
        SemanticType endpoint(int i) { return paramTypes[i]=check.endpoint(scope,expr(i)); }
        void all() { for (int i=0;i<size();i++) get(i); }
        SemanticType intArg(int i) {
            SemanticType t=get(i);
            if (!t.integer()) throw mismatch(expr(i),t,INT);
            return t;
        }
        void durationRange(int i) { expect(i,type("Range",TIME)); }
        SemanticType finish(SemanticType result, List<String> types) {
            if (dependencies.line() && !Set.of("Bool","Bit","Bits","addWide","addWrap","addCarry","addSaturate","slice").contains(name))
                throw error(site,"PHASE","普通操作 "+name+" 不接受线路实参");
            List<SemanticType> generics=types.isEmpty() ? List.of() : switch(name) {
                case "Bits" -> List.of(length(result.width()));
                case "tryAs" -> List.of(result.arg(0));
                default -> result.args;
            };
            var params=new SemanticType[Math.max(size(),formals.size())];
            for (int i=0;i<size();i++) {
                String key=args.get(i).name();
                int index=key==null || formals.isEmpty()?i:formals.indexOf(key);
                params[index]=paramTypes[i];
            }
            check.callType(scope,site,generics,Arrays.asList(params),result);
            return result.depend(dependencies);
        }
    }

    SemanticType call(Scope s, Call c, String name, List<String> types, Expr receiver) {
        var a=new Arguments(s,c,name,receiver);
        if (!types.isEmpty() && !Set.of("Bits","tryAs","List","Map","Set").contains(name))
            throw error(c,"GENERIC","此调用不接受泛型实参 "+name);
        switch(name) {
            case "Pos","Size","Point","Vec" -> a.names("x","y","z");
            case "world" -> a.names("pos");
            case "orientationSensitive" -> a.names("up","forward");
            case "repeater" -> a.names("output","delay");
            case "Crossbar" -> a.names("lanes","pitch","margin","delay");
            case "firstRise","firstFall" -> a.names("signal","phase");
            case "singleRise" -> a.names("signal","tick");
            case "uncovered" -> a.names("tag","minimum");
            case "effective" -> a.names("marker");
            case "entered","killedIn" -> a.names("source","region","by");
            case "naturalSpawns" -> a.names("entity","region","by");
            case "deathDrops" -> a.names("source","item");
            case "newDeliveries" -> a.names("region","item","source");
            case "deliveredOnce" -> a.names("source","region");
            case "rate" -> a.names("source");
            case "latency" -> a.names("source","destination","from","to","pairing","requestKey","responseKey");
            case "movePlayer" -> a.names("at","dimension");
            case "setPlayerMode" -> a.names("mode");
            case "setPlayerSlot" -> a.names("slot","stack");
            case "useBlock" -> a.names("at","face","slot");
            case "takeSlot" -> a.names("at","slot","dimension");
            case "loadChunk","unloadChunk" -> a.names("x","z","dimension");
            case "overlay" -> a.names("region","block","dimension");
            case "assumeSite" -> a.names("id");
            case "supportFace" -> a.names("cell","face");
            case "transfer" -> a.names("source","destination","relation","path","delay","earliest","pulse",
                    "maxSkew","minPeriod","minHigh","minLow","maximumFanout","threshold","minimumPower","stable",
                    "capacity","clearance");
            case "contracts" -> a.names("records");
            case "sampled" -> a.names("clock","setup","hold","validAfter","minPeriod","minHigh","minLow");
            case "pulse" -> a.names("port","width");
            case "startSequence" -> a.names("actions","ready","within");
            case "block","blockState","blockEntity","fluid","stack","spawn","entity","sharedRegion","atEvent" -> {}
            default -> a.names();
        }
        SemanticType result=switch(name) {
            case "None" -> { a.count(0); yield type("Optional",HOLE); }
            case "Some","Ok","Err" -> {
                a.count(1);
                SemanticType value=a.get(0);
                yield switch(name) {
                    case "Some" -> type("Optional",value);
                    case "Ok" -> type("Result",value,HOLE);
                    default -> type("Result",HOLE,value);
                };
            }
            case "Bit","Bool","Bits","Int","Int8","Int16","Int32","Int64","UInt8","UInt16","UInt32","UInt64",
                 "BigInt","Float","Float32","Float64","tryAs" -> {
                a.count(1);
                if ((name.equals("Bits") || name.equals("tryAs")) && types.size()!=1)
                    throw error(c,"GENERIC",name+" 需要一个显式泛型实参");
                String target=name.equals("tryAs")?types.getFirst():name.equals("Bits")?"Bits<"+types.getFirst()+">":name;
                SemanticType to=check.resolve(s,target,c);
                SemanticType from=a.get(0);
                if (name.equals("tryAs")) yield type("Result",to,STRING);
                yield SemanticChecks.cast(c,from,to);
            }
            case "addWide","addCarry","addSaturate","addWrap" -> {
                a.count(2);
                yield SemanticChecks.bitOperation(c,name,a.get(0),a.get(1));
            }
            case "abs","ceil","floor","trunc","round" -> {
                a.count(1);
                SemanticType t=a.get(0);
                if (!t.number() && !t.quantity()) throw error(c,"NUMERIC_TYPE",name+" 需要数值");
                yield t.integer() || t.quantity() || name.equals("abs") ? t.restricted("") : INT;
            }
            case "min","max","floorDiv","floorMod","ceilDiv" -> {
                a.count(2);
                if (name.equals("min") || name.equals("max")) {
                    SemanticType t=merge(c,a.get(0),a.get(1));
                    if (!t.number() && !t.quantity()) throw error(c,"NUMERIC_TYPE",name+" 需要数值");
                    yield t;
                }
                yield merge(c,a.intArg(0),a.intArg(1)).restricted("");
            }
            case "array" -> {
                a.count(2);
                a.intArg(0);
                var value=a.track(check.callback(s,a.expr(1),List.of(INT.stage(VALUE)),true));
                Integer size=StaticValues.index(s,a.expr(0));
                yield type("Array",value,length(size==null?"?":size.toString())).checkedShape(c);
            }
            case "list","List","set","Set","Map" -> collection(a,types);
            case "map","filter","fold" -> {
                boolean fold=name.equals("fold");
                a.count(fold?3:2);
                var item=a.get(0).element(c).materialize();
                var seed=fold?a.get(1).materialize():null;
                var params=fold?List.of(seed,item):List.of(item);
                var resultType=a.track(check.callback(s,a.expr(a.size()-1),params,false));
                if (fold) { require(c,resultType,seed); yield seed.viewOf(resultType); }
                if (name.equals("filter")) { require(c,resultType,BOOL); yield type("List",item); }
                yield type("List",resultType);
            }
            case "len","size","count" -> {
                a.count(1);
                var t=a.get(0);
                if (!t.bits() && !t.oneOf("Array","List","Map","Set","String","Tuple","Range","Region","Cell","Batch","Stream"))
                    throw error(c,"COLLECTION","不支持 "+t+" 的长度");
                yield INT;
            }
            case "keys","values" -> {
                a.count(1);
                var m=a.get(0);
                if (!m.is("Map")) throw error(c,"COLLECTION","需要 Map");
                yield type("List",name.equals("keys")?m.arg(0):m.indexed(null)).readonly(m.readonly);
            }
            case "contains","union","difference","intersection","intersect","subtract","inflate","translate" -> {
                a.count(2);
                var left=a.get(0);
                if (name.equals("contains")) {
                    a.expect(1,left.oneOf("Region","Cell")?POS:left.element(c));
                    yield BOOL;
                }
                if (left.oneOf("Region","Cell")) {
                    if (name.equals("inflate")) a.intArg(1);
                    else if (name.equals("translate")) {
                        SemanticType right=a.get(1);
                        if (!right.is("Pos")) require(a.expr(1),right,type("Vec"));
                    } else {
                        SemanticType right=a.expect(1,REGION);
                        yield REGION.readonly(left.readonly || right.readonly);
                    }
                    yield REGION.readonly(left.readonly);
                }
                if (!left.oneOf("Set","Map") || !Set.of("union","difference","intersection").contains(name))
                    throw error(c,"COLLECTION",name+" 不接受 "+left);
                yield merge(c,left,a.get(1));
            }
            case "slice" -> {
                a.count(3);
                SemanticType t=a.get(0);
                if (a.intArg(1).line() || a.intArg(2).line()) throw error(c,"PHASE","切片范围必须是生成期值");
                if (t.bits()) {
                    var range=new Binary("..<",a.expr(1),a.expr(2),c.span());
                    int width=PortContracts.checkStaticIndex(SemanticChecks.knownWidth(t),range,e -> StaticValues.integer(s,e));
                    Integer lo=StaticValues.index(s,a.expr(1)), hi=StaticValues.index(s,a.expr(2));
                    if (lo!=null && hi!=null && hi<=lo) throw error(c,"WIDTH","位组切片需要正位宽");
                    yield bits(width<0?"?":String.valueOf(width));
                }
                yield type("List",t.element(c)).readonly(t.readonly);
            }
            case "insert","remove","append","put" -> update(a);
            case "Pos","Vec","Point","Size" -> {
                a.count(3);
                for(int i=0;i<3;i++) {
                    SemanticType t=a.get(i);
                    if (name.equals("Point")?!t.number():!t.integer()) throw error(a.expr(i),"COORDINATE",name+" 坐标类型错误");
                }
                yield type(name);
            }
            case "box" -> {
                a.count(2);
                a.expect(0,POS); a.expect(1,POS);
                yield REGION;
            }
            case "at" -> {
                a.count(2);
                var target=a.ref(0);
                if (!target.is("Instance")) throw error(c,"INSTANCE","at 需要实例");
                a.expect(1,POS);
                yield CELL.inherit(target);
            }
            case "block","blockState","blockEntity","fluid","repeater","stack","entity","spawn","Crossbar" -> physical(a);
            case "movePlayer","setPlayerMode","setPlayerSlot","useBlock","takeSlot","loadChunk","unloadChunk","overlay" -> {
                if(name.equals("overlay"))s.need(c,Phase.ENVIRONMENT);
                else if(name.equals("takeSlot"))s.need(c,Phase.PLAYER,Phase.TIMELINE);
                else if(name.equals("loadChunk") || name.equals("unloadChunk"))s.trial(c);
                else s.need(c,Phase.PLAYER);
                switch(name) {
                    case "movePlayer" -> a.count(1,2);
                    case "setPlayerMode" -> a.count(1);
                    case "setPlayerSlot" -> a.count(2);
                    default -> a.count(2,3);
                }
                var offered=new HashSet<String>();
                for(int i=0;i<a.size();i++) {
                    offered.add(a.formal(i));
                    switch(a.formal(i)) {
                        case "dimension" -> a.expect(i,type("Dimension"));
                        case "region" -> a.expect(i,REGION);
                        case "block" -> check.materialValue(s,a.expr(i));
                        case "at" -> a.expect(i,name.equals("movePlayer")?type("Point"):POS);
                        case "mode" -> a.expect(i,type("Mode"));
                        case "stack" -> a.expect(i,type("ItemStack"));
                        case "face" -> a.expect(i,DIR);
                        default -> a.intArg(i);
                    }
                }
                int required=switch(name) {case "movePlayer","setPlayerMode" -> 1; default -> 2;};
                for(var formal:a.formals.subList(0,required))
                    if(!offered.contains(formal))throw error(c,"MISSING_ARGUMENT",name+"."+formal);
                yield type("Effect");
            }
            case "assumeSite" -> {
                s.need(c,Phase.ENVIRONMENT);
                a.count(1);
                a.expect(0,STRING);
                yield type("Effect");
            }
            case "supportFace" -> {
                s.need(c,Phase.BUILD);
                a.count(2);
                for(int i=0;i<2;i++)a.expect(i,a.formal(i).equals("cell")?CELL:DIR);
                yield type("Effect");
            }
            case "empty","copy","seed" -> {
                s.need(c,Phase.ENVIRONMENT);
                a.count(1);
                a.expect(0,name.equals("empty")?type("Dimension"):name.equals("copy")?STRING:INT);
                yield type("World");
            }
            case "transfer","contracts","sampled","pulse","startSequence" -> {
                s.need(c,Phase.BUILD);
                switch(name) {
                    case "transfer" -> a.count(2,a.formals.size());
                    case "contracts" -> a.count(1);
                    case "pulse" -> a.count(2);
                    case "sampled" -> a.count(5,7);
                    case "startSequence" -> a.count(3);
                }
                for(int i=0;i<a.size();i++)switch(a.formal(i)) {
                    case "source","destination","clock","port","ready","relation","path","records","actions" -> a.ref(i);
                    case "maximumFanout","threshold","minimumPower","capacity","clearance" -> a.intArg(i);
                    default -> a.expect(i,TIME);
                }
                yield type("Contract");
            }
            case "latency","volume","materials","wireLength","footprint","height","area","sum","sharedCell","replacesCell","sharedRegion" -> goal(a);
            case "loaded","blockTicking","entityTicking" -> {
                if(s.phase==Phase.REQUIRE) { a.count(1); a.all(); yield BOOL; }
                s.trial(c);
                a.count(1);
                a.ref(0);
                yield BOOL;
            }
            case "world" -> {
                s.need(c,Phase.SETUP,Phase.TIMELINE,Phase.TEARDOWN,Phase.REQUIRE);
                a.count(1);
                if (a.expr(0) instanceof Tuple) a.expect(0,POS);
                else {
                    var argument=a.ref(0);
                    if (!argument.oneOf("Pos","Cell") && !argument.port())
                        throw error(a.expr(0),"WORLD_POSITION","world 需要分区中的一个格位或位置");
                }
                yield POS;
            }
            case "orientationSensitive" -> {
                s.need(c,Phase.REQUIRE);
                a.count(2);
                a.expect(0,DIR);
                a.expect(1,DIR);
                yield BOOL;
            }
            case "everyChunk","during","isSlimeChunk","inBiome","isLoaded" -> {
                s.need(c,Phase.REQUIRE);
                a.all();
                yield BOOL;
            }
            case "rise","fall","effective","ordered","firstRise","firstFall","singleRise","heldAt","heldHigh","heldLow","history",
                 "quantity","entityCount","blockAt","stateAt","naturalSpawns","newDeliveries","deathDrops",
                 "rate","deliveredOnce","entered","killedIn","uncovered","atEvent" -> trial(a);
            default -> throw error(c.callee(),"UNKNOWN_OR_PRIVATE","未定义或不可见的调用 "+name);
        };
        return a.finish(result,types);
    }

    private SemanticType collection(Arguments a, List<String> types) {
        String kind=switch(a.name) {
            case "list" -> "List";
            case "set" -> "Set";
            default -> a.name;
        };
        var elements=new ArrayList<Candidate>();
        var values=new ArrayList<Candidate>();
        for (int i=0;i<a.size();i++) {
            SemanticType item=a.get(i);
            if (kind.equals("Map")) {
                if (!item.is("Tuple") || item.args.size()!=2) throw error(a.expr(i),"MAP_ENTRY","需要 (键,值)");
                elements.add(new Candidate(a.expr(i),item.arg(0)));
                values.add(new Candidate(a.expr(i),item.arg(1)));
            } else {
                if (kind.equals("Set") && item.oneOf("Array","List","Range","Set") && a.size()==1) item=item.arg(0);
                elements.add(new Candidate(a.expr(i),item));
            }
        }
        SemanticType element=mergeAll(elements);
        SemanticType result=kind.equals("Map")?type(kind,element,mergeAll(values)):type(kind,element);
        if (types.isEmpty()) return result;
        SemanticType target=check.resolve(a.scope,kind+"<"+String.join(",",types)+">",a.site);
        require(a.site,result,target);
        return target.viewOf(result);
    }
    private SemanticType update(Arguments a) {
        a.count(2,3);
        SemanticType input=a.get(0);
        switch(a.name) {
            case "append" -> {
                a.count(2);
                if (!input.is("List")) throw error(a.site,"LIST","append 需要 List");
                input=input.withField("*",a.expect(1,input.arg(0)));
            }
            case "put" -> {
                a.count(3);
                if (!input.is("Map")) throw error(a.site,"MAP","put 需要 Map");
                a.expect(1,input.arg(0));
                input=input.withField("*",a.expect(2,input.arg(1)));
            }
            case "insert" -> {
                if (input.is("List")) {
                    a.count(3);
                    a.intArg(1);
                    input=input.withField("*",a.expect(2,input.arg(0)));
                } else if (input.is("Set")) {
                    a.count(2);
                    input=input.withField("*",a.expect(1,input.arg(0)));
                } else throw error(a.site,"COLLECTION","insert 需要 List 或 Set");
            }
            case "remove" -> {
                a.count(2);
                if (input.is("List")) a.intArg(1);
                else if (input.oneOf("Set","Map")) a.expect(1,input.arg(0));
                else throw error(a.site,"COLLECTION","remove 需要 List、Set 或 Map");
            }
        }
        return input;
    }

    private SemanticType physical(Arguments a) {
        Scope s=a.scope;
        Call c=a.site;
        switch(a.name) {
            case "Crossbar" -> {
                s.need(c,Phase.BUILD);
                a.count(0,4);
                for (int i=0;i<a.size();i++) {
                    if ("delay".equals(a.args.get(i).name()) || i==3 && a.args.get(i).name()==null) a.expect(i,TIME);
                    else a.intArg(i);
                }
                return type("Instance",type("Crossbar"));
            }
            case "repeater" -> {
                a.count(2);
                for (int i=0;i<2;i++) {
                    String key=a.args.get(i).name();
                    a.expect(i,"delay".equals(key) || key==null && i==1 ? TIME : DIR);
                }
                return type("BlockState");
            }
            case "spawn" -> s.need(c,Phase.BUILD,Phase.SETUP,Phase.TIMELINE,Phase.TEARDOWN,Phase.PLAYER);
        }
        if (a.size()==0) throw error(c,"ARGUMENT_COUNT",a.name+" 需要资源名");
        SemanticType first=a.get(0);
        boolean accepted=first.oneOf("Resource","String") || switch(a.name) {
            case "stack" -> first.is("Item");
            case "entity","spawn" -> first.is("Entity");
            case "blockEntity" -> first.oneOf("Block","BlockState");
            case "fluid" -> first.is("Fluid");
            default -> first.is("Block");
        };
        if (!accepted)throw error(a.expr(0),"RESOURCE",a.name+" 不能使用 "+first+" 资源");
        if(a.name.equals("stack") && a.size()<2)throw error(c,"ARGUMENT_COUNT","stack 需要物品和数量");
        for (int i=1;i<a.size();i++) {
            String key=a.args.get(i).name();
            if (a.name.equals("stack") && (key==null || key.equals("count")) || a.name.equals("entity") && "size".equals(key))
                a.intArg(i);
            else if (a.name.equals("spawn") && "at".equals(key)) {
                SemanticType pos=a.get(i);
                if (!pos.oneOf("Pos","Cell")) require(a.expr(i),pos,type("Point"));
            } else if (a.name.equals("spawn") && "velocity".equals(key)) a.expect(i,type("Vec"));
            else a.get(i);
        }
        return switch(a.name) {
            case "stack" -> type("ItemStack");
            case "spawn","entity" -> type("Entity");
            case "blockEntity" -> type("BlockEntity");
            case "fluid" -> type("Fluid");
            default -> type("BlockState");
        };
    }

    private SemanticType goal(Arguments a) {
        a.scope.need(a.site,Phase.GOAL);
        return switch(a.name) {
            case "latency" -> {
                if(a.size()<4)throw error(a.site,"MISSING_ARGUMENT","latency 需要起点、终点和 from、to 两个边沿");
                a.count(4,7);
                var present=new HashSet<String>();
                String pairing="fifo";
                SemanticType keyType=null;
                for(int i=0;i<a.size();i++) {
                    if(i>=4 && a.args.get(i).name()==null)
                        throw error(a.expr(i),"LATENCY_PAIRING","配对关系与标识端口使用具名参数");
                    present.add(a.formal(i));
                    switch(a.formal(i)) {
                        case "source","destination" -> a.endpoint(i);
                        case "from","to" -> a.expect(i,type("EdgeKind"));
                        case "pairing" -> {
                            if(!(a.expr(i) instanceof Name mode) || !Set.of("fifo","merge","broadcast","keyed").contains(mode.name()))
                                throw error(a.expr(i),"LATENCY_PAIRING","pairing 应为 fifo、merge、broadcast 或 keyed");
                            pairing=mode.name();
                            a.paramTypes[i]=type("Pairing");
                        }
                        case "requestKey","responseKey" -> {
                            var payload=a.endpoint(i).payload();
                            boolean power=payload.is("Power") || payload.is("Int") && "[0..=15]".equals(payload.range);
                            if(!power && !(payload.is("Bits") && !payload.width().equals("1")))
                                throw error(a.expr(i),"LATENCY_KEY","配对标识需要强度口或多位数字口，布尔口不能唯一标识请求");
                            if(keyType!=null && (!keyType.name.equals(payload.name) ||
                                    payload.is("Bits") && !payload.width().equals(keyType.width())))
                                throw error(a.expr(i),"LATENCY_KEY","两端标识类型和位宽必须相同");
                            keyType=payload;
                        }
                    }
                }
                if(!present.containsAll(List.of("source","destination","from","to")))
                    throw error(a.site,"MISSING_ARGUMENT","latency 需要起点、终点和 from、to 两个边沿");
                if(pairing.equals("keyed")) {
                    if(!present.containsAll(List.of("requestKey","responseKey")))
                        throw error(a.site,"LATENCY_KEY","keyed 需要 requestKey 和 responseKey 两个实测标识端口");
                } else if(keyType!=null) {
                    throw error(a.site,"LATENCY_KEY","只有 pairing = keyed 接受标识端口");
                }
                yield TIME;
            }
            case "sharedCell","replacesCell","sharedRegion" -> {
                a.count(2,a.name.equals("sharedRegion")?3:2);
                for(int i=0;i<2;i++) {
                    SemanticType region=a.expect(i,REGION);
                    if (region.readonly) throw error(a.expr(i),"READONLY","共享或替换需要双方写权");
                }
                if (a.size()==3) a.expect(2,BOOL);
                yield BOOL;
            }
            default -> {
                a.all();
                yield INT;
            }
        };
    }

    private SemanticType trial(Arguments a) {
        a.scope.trial(a.site);
        SemanticType value=switch (a.name) {
            case "effective" -> {
                a.count(1);
                var marker=a.get(0);
                if(!marker.oneOf("Event","Bool"))throw error(a.site,"INPUT_EFFECT","生效标志需要事件或布尔条件");
                yield BOOL;
            }
            case "firstRise","firstFall" -> {
                a.count(1,2);
                if (a.size()==1 && a.formal(0).equals("phase"))
                    throw error(a.site,"MISSING_ARGUMENT",a.name+".signal");
                for (int i=0;i<a.size();i++) {
                    if (a.formal(i).equals("phase")) a.expect(i,type("SamplePhase"));
                    else a.endpoint(i);
                }
                yield EDGE_RESULT;
            }
            case "rise","fall" -> {
                a.count(1);
                a.endpoint(0);
                yield type("Event");
            }
            case "singleRise" -> {
                a.count(2);
                for(int i=0;i<2;i++) {
                    if(a.formal(i).equals("signal"))a.endpoint(i);
                    else a.expect(i,TIME);
                }
                yield BOOL;
            }
            case "ordered" -> {
                if (a.size()<2) throw error(a.site,"EVENT","ordered 需要至少两个事件");
                for (int i=0;i<a.size();i++) a.expect(i,type("Event"));
                yield BOOL;
            }
            case "heldHigh","heldLow","heldAt","history" -> {
                boolean at=a.name.equals("heldAt");
                a.count(at?3:2);
                SemanticType payload=a.endpoint(0).payload();
                if (at) a.expect(1,payload);
                a.durationRange(a.size()-1);
                yield a.name.equals("history")?type("Result",type("List",payload),type("EvidenceGap")):BOOL;
            }
            case "quantity","entityCount","blockAt","stateAt" -> {
                a.count(a.name.equals("stateAt")?2:1,a.name.equals("blockAt")?1:2);
                a.ref(0);
                if (a.size()>1) a.get(1);
                yield switch (a.name) {
                    case "blockAt" -> type("Block");
                    case "stateAt" -> STRING;
                    default -> INT;
                };
            }
            case "uncovered" -> {
                a.count(1,2);
                if (a.size()==1 && a.formal(0).equals("minimum"))
                    throw error(a.site,"MISSING_ARGUMENT",a.name+".tag");
                for(int i=0;i<a.size();i++)a.expect(i,a.formal(i).equals("minimum")?INT:STRING);
                yield type("Effect");
            }
            case "atEvent" -> {
                a.count(2);
                a.get(0);
                yield a.endpoint(1).payload();
            }
            default -> {
                a.count(a.name.equals("rate")?1:2,a.formals.size());
                for(int i=0;i<a.size();i++) {
                    if(a.formal(i).equals("by") && a.expr(i) instanceof Name n &&
                            Set.of("point","overlap","contained").contains(n.name()))
                        a.paramTypes[i]=type("RegionMatch");
                    else a.ref(i);
                }
                yield switch(a.name) {
                    case "naturalSpawns","newDeliveries" -> type("Stream");
                    case "deathDrops" -> type("Batch");
                    case "rate" -> type("Float");
                    case "deliveredOnce" -> INT;
                    case "entered","killedIn" -> BOOL;
                    default -> throw error(a.site,"UNKNOWN_BUILTIN",a.name);
                };
            }
        };
        return value.stage(OBSERVED);
    }
}
