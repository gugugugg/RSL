package dev.rsl.core;

import com.google.gson.*;
import java.math.BigInteger;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** One trial's sealed observations. Both live waits and report replay evaluate the same
 * expression against a boundary; a later boundary cannot change an earlier read. */
public final class AssertionRead extends ValueProgram {
    public record Result(String status,Object value,String gap,Set<String> ports,JsonObject edge,
                         Integer matchedSeq,Integer firstViolationGt,JsonArray queries) {}
    private static final class Missing extends RuntimeException {
        Missing(String message) { super(message); }
    }
    private static final class NoEvent extends RuntimeException {}
    private record Probe(long when,String part,Pos pos) {}
    private final Blueprint bp;
    private final ActionValues actions;
    private final Map<Long,Map<String,Integer>> samples=new HashMap<>();
    private final Map<Probe,JsonObject> spatial=new HashMap<>();
    private final List<JsonObject> events=new ArrayList<>();
    private final Map<Tag,JsonObject> edges=new IdentityHashMap<>();
    private final Set<String> seen=new LinkedHashSet<>();
    private boolean complete=true,continuity=true,unsatisfied;
    private Boolean setup;
    private int consumed,start,baseline;
    private Integer matched,heldViolation;
    private JsonObject edge;
    private JsonArray queries;
    private String gap;

    public AssertionRead(Blueprint bp,ActionValues values) { this.bp=bp; this.actions=values; }
    private static int n(JsonObject o,String k) { return o.get(k).getAsInt(); }
    private static String text(JsonObject o,String k) {
        return o.has(k)&&!o.get(k).isJsonNull()?o.get(k).getAsString():"";
    }
    private static long boundary(int gt,String phase) {
        return 2L*gt+(phase.equals("post")||phase.equals("action")?1:0);
    }
    public void sample(int gt,String phase,Map<String,Integer> values) {
        samples.put(boundary(gt,phase),Map.copyOf(values));
    }
    public void spatial(int gt,String phase,JsonObject sample) {
        spatial.put(probe(sample,gt,phase),sample);
    }
    private static Probe probe(JsonObject item,int gt,String phase) {
        return new Probe(boundary(gt,phase),text(item,"part"),Json.GSON.fromJson(item.get("pos"),Pos.class));
    }
    public void event(JsonObject e) {
        if (!e.has("seq") || n(e,"seq")!=events.size()+1 || !e.has("gt") ||
                !Set.of("action","tick").contains(text(e,"phase"))) continuity=false;
        if (continuity && !events.isEmpty()) {
            var prev=events.getLast();
            if (text(prev,"stage").equals(text(e,"stage")) &&
                    boundary(n(prev,"gt"),text(prev,"phase"))>boundary(n(e,"gt"),text(e,"phase"))) continuity=false;
            if (text(prev,"stage").equals("timeline") && text(e,"stage").equals("setup")) continuity=false;
        }
        events.add(e);
    }
    public void cursor(int seq) { consumed=seq; }
    public void start(int gt) { start=gt; }
    public void baseline(int gt) { baseline=gt; }
    public void setup(boolean setup) { this.setup=setup; }
    public void eventsComplete(boolean covered) { complete=covered; }
    public boolean eventsComplete() { return complete && continuity; }

    /** atEvent reads the value adjacent to each eligible event. An earlier
     * event whose value does not satisfy the expression cannot hide a later
     * matching one, even when both events fall in the same tick. */
    public Result evaluateEventually(JsonObject expression,int gt,String phase) {
        int baselineSeq=consumed;
        Result gap=null;
        try {
            while(true) {
                var current=evaluateAt(expression,gt,phase);
                if(current.status.equals("PASS") || current.status.equals("ERROR"))return current;
                if(current.status.equals("INCONCLUSIVE") && gap==null)gap=current;
                if(current.matchedSeq==null || current.queries.asList().stream()
                        .noneMatch(q->"atEvent".equals(text(q.getAsJsonObject(),"kind"))))
                    return gap==null?current:gap;
                consumed=current.matchedSeq;
            }
        } finally { consumed=baselineSeq; }
    }

    /** A direct time comparison requires an edge even under !. An explicit Ok(None)
     * comparison is an ordinary value comparison and has no such prerequisite. */
    public Result evaluateAt(JsonObject expression,int gt,String phase) {
        if("&&".equals(text(expression,"op"))) {
            // A conjunction is false as soon as its first failing clause is.
            // Retain that clause's edge and deadline; never read a skipped arm.
            var left=evaluateAt(expression.getAsJsonObject("left"),gt,phase);
            if(!left.status.equals("PASS")) {
                if(observer!=null)observer.branch(expression,"left","right");
                return left;
            }
            var right=evaluateAt(expression.getAsJsonObject("right"),gt,phase);
            var ports=new LinkedHashSet<>(left.ports);
            ports.addAll(right.ports);
            var reads=new JsonArray();
            reads.addAll(left.queries);reads.addAll(right.queries);
            return new Result(right.status,right.value,right.gap,Collections.unmodifiableSet(ports),
                    right.edge,right.matchedSeq!=null?right.matchedSeq:left.matchedSeq,right.firstViolationGt,reads);
        }
        seen.clear(); edges.clear(); queries=new JsonArray();
        matched=null; heldViolation=null; gap=null; edge=null; unsatisfied=false;
        Object value=null;
        String status;
        try {
            value=evaluate(expression,gt,phase);
            status=gap!=null?"INCONCLUSIVE":unsatisfied || Boolean.FALSE.equals(value)?"FAIL":"PASS";
        } catch (NoEvent none) {
            status=gap==null?"FAIL":"INCONCLUSIVE";
        } catch (Missing | ActionValues.Missing missing) {
            status="INCONCLUSIVE";
            if(gap==null) gap=missing.getMessage();
        } catch (IllegalArgumentException | ArithmeticException | UnsupportedOperationException | IndexOutOfBoundsException err) {
            status=gap==null?"ERROR":"INCONCLUSIVE";
            if(gap==null) gap=err.getMessage();
        }
        var top=expression;
        boolean negated=false;
        while (text(top,"op").equals("!") || text(top,"op").equals("unary") && text(top,"operator").equals("!")) {
            negated=!negated;
            top=top.getAsJsonObject("arg");
        }
        if (edges.size()!=1 || !Set.of("<","<=",">",">=","==","!=").contains(text(top,"op"))) edge=null;
        if (edge!=null && text(edge,"outcome").equals("GAP") && edge.has("earliestGt") && edge.has("expected")) {
            String op=negated?opposite(text(edge,"operator")):text(edge,"operator");
            boolean witnessed=edge.has("latestGt");
            int hi=witnessed?n(edge,"latestGt"):Integer.MAX_VALUE,lo=n(edge,"earliestGt"),expected=n(edge,"expected");
            boolean missed=lo>expected && Set.of("==","<","<=").contains(op) || lo==expected && op.equals("<");
            boolean impossible=switch(op) {
                case "==" -> hi<expected || lo>expected;
                case "!=" -> lo==hi && lo==expected;
                case ">=" -> hi<expected;
                case ">" -> hi<=expected;
                case "<=" -> lo>expected;
                case "<" -> lo>=expected;
                default -> false;
            };
            boolean certain=witnessed && "any".equals(text(edge,"requestedPhase")) && switch(op) {
                case "==" -> lo==hi && lo==expected;
                case "!=" -> hi<expected || lo>expected;
                case ">=" -> lo>=expected;
                case ">" -> lo>expected;
                case "<=" -> hi<=expected;
                case "<" -> hi<expected;
                default -> false;
            };
            if(missed) {
                status="FAIL";
                edge.addProperty("independentProof","DEADLINE_ELAPSED");
            } else if(witnessed && (impossible || certain)) {
                status=certain?"PASS":"FAIL";
                value=certain;
                edge.addProperty("independentProof","FIRST_EDGE_INTERVAL");
            }
        }
        Integer first=null;
        if (status.equals("FAIL")) {
            first=gt;
            if(heldViolation!=null && text(expression,"op").equals("held")) first=heldViolation;
            if(edge!=null) {
                String op=text(edge,"operator");
                if(negated) op=opposite(op);
                edge.addProperty("requiredComparison",op);
                if("DEADLINE_ELAPSED".equals(text(edge,"independentProof")))first=n(edge,"expected");
                else if(edge.has("independentProof"))first=null;
                else if(edge.has("gt")) first=n(edge,"gt");
                if(first!=null && edge.has("expected") && Set.of("==","<=","<").contains(op))
                    first=Math.min(first,n(edge,"expected"));
            }
        }
        return new Result(status,value,gap,Collections.unmodifiableSet(new LinkedHashSet<>(seen)),edge,matched,first,queries);
    }

    private static String opposite(String op) {
        return switch(op) {
            case "==" -> "!="; case "!=" -> "=="; case "<" -> ">="; case "<=" -> ">";
            case ">" -> "<="; case ">=" -> "<"; default -> op;
        };
    }
    private static String reverse(String op) {
        return switch (op) {
            case "<" -> ">"; case ">" -> "<"; case "<=" -> ">="; case ">=" -> "<="; default -> op;
        };
    }
    private int level(String port,int gt,String phase) {
        seen.add(port);
        var v=samples.getOrDefault(boundary(gt,phase),Map.of()).get(port);
        if(observer!=null)observer.sample(port,gt,phase,v);
        if (v==null || v<0 || v>15) throw new Missing(port+" @ "+gt+" "+phase);
        return v;
    }
    private Object signal(JsonObject e,int gt,String phase) {
        return Signals.read(bp,e,name->level(name,gt,phase));
    }
    @Override protected Object observation(JsonObject e,int t,String phase) {
        String op=text(e,"op");
        try {
            return switch(op) {
                case "slot" -> {
                    int i=n(e,"slot");
                    if(actions==null) throw new Missing("缺少动作记录 "+i);
                    if (gap==null) gap=actions.gap(i);
                    yield actions.value(i);
                }
                case "value" -> signal(e,t,phase);
                case "held","history","lastChange" -> SignalHistory.query(e,t-baseline,phase,(gt,at)->{
                    int relative=Math.addExact(gt,baseline);
                    if (boundary(relative,at)>boundary(t,phase)) throw new Missing("窗口超出已封存边界");
                    return signal(e,relative,at);
                },gt->heldViolation=Math.addExact(gt,baseline));
                case "firstRise","firstFall" -> first(e,t,phase);
                case "singleRise" -> singleRise(e,t);
                case "quantity","entityCount","stateAt","blockAt","loaded","blockTicking","entityTicking" -> spatialValue(e,t,phase);
                case "rise","fall","ordered","atEvent" -> eventValue(e,t,phase);
                default -> throw new IllegalArgumentException("OBSERVATION "+op);
            };
        } catch (Missing missing) {
            if (!Set.of("firstRise","firstFall","history","lastChange").contains(op)) throw missing;
            if(gap==null)gap=missing.getMessage();
            var query=obj("port",e.get("port"),"kind",op,"outcome","GAP","message",gap);
            queries.add(query);
            var result=SignalHistory.missing(missing.getMessage());
            if (op.equals("firstRise") || op.equals("firstFall")) {
                query.addProperty("requestedPhase",e.has("phase")?text(e,"phase"):"any");
                edges.put(result,query);
                bounds(e,t,phase,op.equals("firstRise"),query);
            }
            return result;
        }
    }
    // A low witness followed by a high witness proves an intervening rise even
    // when a gap prevents identifying the first rise. Keep the query itself Err.
    private void bounds(JsonObject expression,int end,String phase,boolean rise,JsonObject query) {
        boolean oppositeSeen=false;
        Integer earliest=null;
        for (long at=boundary(baseline,"pre");at<=boundary(end,phase);at++) {
            int gt=(int)Math.floorDiv(at,2);
            try {
                Object value=signal(expression,gt,(at&1)==0?"pre":"post");
                boolean high=value instanceof Boolean b?b:value instanceof Numbers.Bits bits?
                        bits.value().signum()!=0:Numbers.integer(value)!=0;
                if(high!=rise)oppositeSeen=true;
                else if(oppositeSeen) {
                    query.addProperty("earliestGt",earliest==null?gt:earliest);
                    query.addProperty("latestGt",gt);
                    return;
                }
            } catch (Missing missing) {
                if(earliest==null) {
                    earliest=gt;
                    query.addProperty("earliestGt",gt);
                }
            }
        }
    }
    private Tag first(JsonObject e,int t,String phase) {
        var port=text(e,"port");
        var kind=text(e,"op");
        var found=SignalHistory.first(kind.equals("firstRise"),baseline,t,phase,(tick,at)->signal(e,tick,at));
        String wanted=e.has("phase")?text(e,"phase"):"any";
        var query=obj("port",port,"kind",kind,"requestedPhase",wanted,"outcome",found==null?"NO_EDGE":"EDGE");
        if (found!=null) {
            query.addProperty("gt",found.gt()); query.addProperty("phase",found.phase());
            if(baseline!=0)query.addProperty("stageGt",found.gt()-baseline);
            var lanes=Signals.channels(bp,port);
            if (Signals.aggregate(port,lanes)) {
                if (e.has("lanes")) lanes=Signals.select(lanes,e.getAsJsonArray("lanes").asList().stream().map(JsonElement::getAsInt).toList());
                long at=boundary(found.gt(),found.phase());
                var before=samples.get(at-1); var after=samples.get(at);
                var changed=lanes.stream().map(Blueprint.Port::name).distinct().filter(name->
                        (before.get(name)==0)!=(after.get(name)==0)).toList();
                query.add("contacts",Json.GSON.toJsonTree(changed));
            }
        }
        var result=SignalHistory.result(found==null?null:new SignalHistory.Edge(found.gt()-baseline,found.phase()));
        edges.put(result,query);
        queries.add(query);
        return result;
    }
    @Override protected Object operate(String op,Object x,Object y) {
        if (x instanceof Tag left && Numbers.isTime(y)) return compare(edges.get(left),op,y);
        if (y instanceof Tag right && Numbers.isTime(x)) return compare(edges.get(right),reverse(op),x);
        return super.operate(op,x,y);
    }
    private boolean compare(JsonObject query,String op,Object limit) {
        if (query==null) {
            if(gap!=null) throw new Missing(gap);
            throw new IllegalArgumentException("只能将实际沿查询与时间直接比较");
        }
        edge=query;
        edge.addProperty("operator",op);
        if(limit instanceof Numbers.Quantity q && q.denominator().equals(BigInteger.ONE))
            edge.addProperty("expected",Math.addExact(Numbers.ticks(limit),baseline));
        if (text(edge,"outcome").equals("GAP")) throw new Missing(gap);
        String phase=text(query,"requestedPhase");
        if (!query.has("gt") || !phase.equals("any") && !phase.equals(text(query,"phase"))) {
            unsatisfied=true;
            edge.addProperty("prerequisite","FAIL");
            return false;
        }
        edge.addProperty("prerequisite","PASS");
        return Numbers.bool(Numbers.binary(op,Numbers.duration(n(edge,"gt")-baseline),limit));
    }
    /** Tick n ends at pre(n). Actions at n belong to the next interval. */
    private boolean singleRise(JsonObject request,int t) {
        if(observer!=null)observer.eventWindow(baseline,0,eventsComplete());
        if(!eventsComplete())throw new Missing("事件流未封存或顺序不完整");
        String port=text(request,"port");
        int end=Math.addExact(baseline,n(request,"tick"));
        if(end>t)throw new Missing(port+" 尚未推进至 pre("+end+")");
        boolean high=level(port,baseline,"pre")>0;
        int changes=0;
        Integer witness=null;
        long checked=boundary(baseline,"pre"),limit=boundary(end,"pre");
        for(var event:events) {
            int gt=n(event,"gt");
            if(setup!=null && setup!=(event.has("stage")?text(event,"stage").equals("setup"):gt<0))continue;
            long when=boundary(gt,text(event,"phase"));
            if(when<=boundary(baseline,"pre") || when>limit || !onContact(event,port)
                    || text(event,"kind").equals("drive") || text(event,"kind").equals("dispatch"))continue;
            if(observer!=null)observer.event(event);
            if(!event.has("before") || !event.has("after"))throw new Missing(port+" 缺少事件相邻电平");
            while(checked+1<when) {
                checked++;
                if((level(port,(int)Math.floorDiv(checked,2),(checked&1)==0?"pre":"post")>0)!=high)
                    throw new Missing(port+" 事件与边界不连续");
            }
            if((n(event,"before")!=0)!=high)throw new Missing(port+" 事件首尾不连续");
            boolean next=n(event,"after")!=0;
            if(next!=high) {
                changes++;
                if(next && when==limit)witness=n(event,"seq");
                high=next;
            }
        }
        while(checked<limit) {
            checked++;
            if((level(port,(int)Math.floorDiv(checked,2),(checked&1)==0?"pre":"post")>0)!=high)
                throw new Missing(port+" 事件与边界不连续");
        }
        queries.add(obj("kind","singleRise","port",port,"gt",end,"transitions",changes,"riseSeq",witness));
        return changes==1 && witness!=null;
    }
    /** Alternate signal views of one contact share the same native event and cursor. */
    private boolean onContact(JsonObject event,String port) {
        String actual=text(event,"port");
        if(port.equals(actual))return true;
        if(!event.has("contactAliases") || !event.getAsJsonArray("contactAliases").contains(new JsonPrimitive(port)))return false;
        Blueprint.Port observed=null,requested=null;
        for(var p:bp.ports()) {
            if(p.name().equals(actual))observed=p;
            if(p.name().equals(port))requested=p;
        }
        return observed!=null && requested!=null && observed.part().equals(requested.part()) && observed.pos().equals(requested.pos());
    }
    private boolean matches(JsonObject event,JsonObject request) {
        String port=text(request,"port");
        seen.add(port);
        if (!onContact(event,port) || !event.has("before") || !event.has("after") ||
                text(event,"kind").equals("drive")) return false;
        String kind=request.has("kind")?text(request,"kind"):text(request,"op");
        boolean before=n(event,"before")!=0,after=n(event,"after")!=0;
        return before!=after && after==kind.equals("rise");
    }

    private Object eventValue(JsonObject e,int t,String phase) {
        if(observer!=null)observer.eventWindow(start,consumed,eventsComplete());
        if(!eventsComplete()) throw new Missing("事件流未封存或顺序不完整");
        boolean at=text(e,"op").equals("atEvent");
        var requested=new JsonArray();
        if (e.has("events")) requested=e.getAsJsonArray("events");
        else requested.add(at?e.getAsJsonObject("event"):e);
        for (var request:requested) seen.add(text(request.getAsJsonObject(),"port"));
        int next=0;
        for (var event:events) {
            int gt=n(event,"gt");
            if (setup!=null && setup!=(event.has("stage")?text(event,"stage").equals("setup"):gt<0)) continue;
            if (n(event,"seq")<=consumed || gt<start) continue;
            if (boundary(gt,text(event,"phase"))>boundary(t,phase)) break;
            if (!matches(event,requested.get(next).getAsJsonObject())) continue;
            if(observer!=null)observer.event(event);
            if (++next!=requested.size()) continue;
            matched=n(event,"seq");
            queries.add(obj("kind",text(e,"op"),"matchedSeq",matched,"gt",gt,"phase",event.get("phase")));
            if(!at)return true;
            var after=event.getAsJsonObject("afterValues");
            var target=e.getAsJsonObject("signal");
            return Signals.read(bp,target,port->{
                seen.add(port);
                if (after==null || !after.has(port)) throw new Missing("事件 "+matched+" 后未订阅 "+port);
                return n(after,port);
            });
        }
        if (at) throw new NoEvent();
        return false;
    }

    Object capturedSpatial(JsonObject e,int t,String phase) {
        try { return spatialValue(e,t,phase); }
        catch(Missing missing) { throw new ActionValues.Missing(missing.getMessage()); }
    }
    private Object spatialValue(JsonObject e,int t,String phase) {
        if (e.has("positions")) {
            var one=e.deepCopy();
            var positions=one.remove("positions").getAsJsonArray();
            int total=0;
            for (var pos:positions) {
                one.add("pos",pos);
                total=Math.addExact(total,(Integer)spatialValue(one,t,phase));
            }
            return total;
        }
        var key=probe(e,t,phase);
        var row=spatial.get(key);
        if(observer!=null)observer.probe(key.part(),key.pos(),row);
        var fieldName=text(e,"op");
        if(Set.of("loaded","blockTicking","entityTicking").contains(fieldName)) {
            if(row==null || !row.has(fieldName))throw new Missing("缺少区块采样 "+fieldName+" "+key);
            return row.get(fieldName).getAsBoolean();
        }
        if (row==null || row.has("loaded")&&!row.get("loaded").getAsBoolean()) throw new Missing("缺少空间采样 "+key);
        return switch(text(e,"op")) {
            case "blockAt" -> {
                if(!row.has("block"))throw new Missing("缺少方块记录 "+key);
                yield text(row,"block");
            }
            case "stateAt" -> {
                String field=text(e,"property");
                var state=row.getAsJsonObject("state");
                if(state==null||!state.has(field))throw new Missing("缺少状态 "+field+" "+key);
                yield text(state,field);
            }
            case "quantity" -> {
                if(!row.has("quantity"))throw new Missing("缺少库存 "+key);
                if(!e.has("item"))yield n(row,"quantity");
                if(!row.has("stacks"))throw new Missing("缺少物品记录 "+key);
                int count=0;
                for(var item:row.getAsJsonArray("stacks")) {
                    var stack=item.getAsJsonObject();
                    if(text(stack,"id").equals(text(e,"item")))count+=n(stack,"count");
                }
                yield count;
            }
            case "entityCount" -> {
                var counts=row.getAsJsonObject("entityCounts");
                if(counts==null)throw new Missing("缺少实体记录 "+key);
                if(!e.has("entity"))yield counts.entrySet().stream().mapToInt(x->x.getValue().getAsInt()).sum();
                String type=text(e,"entity");
                yield counts.has(type)?n(counts,type):0;
            }
            default -> throw new IllegalArgumentException("未支持的空间断言");
        };
    }
}
