package dev.rsl.core;

import com.google.gson.*;
import java.util.*;

import static dev.rsl.core.Json.obj;

/** Re-evaluate public and implementation transfer records against the receiver's actual boundary samples. */
public final class ProtocolReview {
    private ProtocolReview() {}

    enum Verdict { PASS, INCONCLUSIVE, FAIL, ERROR;
        Verdict and(Verdict other) { return ordinal()<other.ordinal()?other:this; }
    }
    static final class Finding extends RuntimeException {
        private static final long serialVersionUID=1;
        final Verdict status;
        final String code;
        final int tick;
        JsonObject obstruction;
        Finding(Verdict status,String code,int tick,String detail) {
            super(detail);this.status=status;this.code=code;this.tick=tick;
        }
    }
    static Finding gap(int tick,String message) {
        return new Finding(Verdict.INCONCLUSIVE,"PROTOCOL_MISSING",tick,message);
    }

    public static JsonObject evaluate(Blueprint bp,Scenario spec,JsonObject raw,JsonArray obligations) {
        var diagnostics=new JsonArray();
        var diagnosed=new HashMap<List<String>,JsonObject>();
        var checks=new JsonArray();
        var records=new LinkedHashMap<String,JsonObject>();
        if(raw.has("trials"))for(var t:raw.getAsJsonArray("trials")) {
            var trial=t.getAsJsonObject();
            records.put(trial.get("id").getAsString(),trial);
        }
        var aliases=new HashMap<String,List<String>>();
        var paths=bp.metadata().getAsJsonObject("traceData");
        if(paths!=null && paths.has("networks"))for(var element:paths.getAsJsonArray("networks")) {
            var row=element.getAsJsonObject();
            if(!"expose".equals(row.get("kind").getAsString()))continue;
            String from=row.get("from").getAsString(), to=row.get("to").getAsString();
            aliases.computeIfAbsent(from,k->new ArrayList<>()).add(to);
            aliases.computeIfAbsent(to,k->new ArrayList<>()).add(from);
        }
        var overall=Verdict.PASS;
        boolean channels=obligations.asList().stream().anyMatch(e->MediumCorridor.applies(e.getAsJsonObject()));
        var terminals=channels?MediumCorridor.terminals(bp):Map.<String,JsonObject>of();
        var installation=channels?Installation.of(bp,spec):null;
        var publicStartup=new HashSet<JsonElement>();
        for(var item:obligations) {
            var c=item.getAsJsonObject();
            if("startup".equals(c.get("operation").getAsString()))publicStartup.add(c.get("path"));
        }
        for(var item:obligations) {
            var check=item.getAsJsonObject();
            String op=check.get("operation").getAsString();
            // Native support can establish placement, but a block needs its own behavior rule.
            // Keep this outside the Boolean assertion count and the transfer evaluator.
            if(op.equals("behavior") && check.has("block") && !check.has("model")) {
                String block=text(check,"block"),instance=text(check,"instance"),rule=text(check,"rule");
                String message=(rule.equals("UNSUPPORTED")?"未适配方块行为 ":"缺少方块行为核验记录 ")+block+
                        "，实例 "+(instance.isEmpty()?"<root>":instance)+"，分区 "+text(check,"part")+
                        "，位置 "+check.get("position");
                check.addProperty("status","INCONCLUSIVE");
                check.addProperty("basis","targetProfile#blocks/"+block+"/rules/behavior");
                diagnostics.add(obj("code",rule.equals("UNSUPPORTED")?"UNSUPPORTED_RULE":"BLOCK_BEHAVIOR_UNVERIFIED",
                        "stage","evaluation","status","INCONCLUSIVE","responsibility","evidence",
                        "operation",op,"rule",rule,"block",block,"instance",instance,"part",check.get("part"),
                        "position",check.get("position"),"message",message,"basis",check.get("basis"),
                        "obligation",check.get("id"),"source",check.get("source")));
                continue;
            }
            boolean medium=MediumCorridor.applies(check);
            boolean initial=op.equals("timing") && check.has("model") && !publicStartup.contains(check.get("path"));
            if(!medium && !initial && !Set.of("transfer","startup","behavior").contains(op))continue;
            var promised=initial?directInitial(check.getAsJsonObject("model")):Map.<String,Boolean>of();
            if(initial && promised.isEmpty())continue;
            var rule=check.getAsJsonObject("protocol");
            var trials=new JsonArray();
            var result=spec.trials().isEmpty()?Verdict.INCONCLUSIVE:Verdict.PASS;
            Verdict cold=null;
            for(var plan:spec.trials()) {
                var trial=records.get(plan.id());
                var observations=new JsonArray();
                var summary=obj("trial",plan.id());
                var status=Verdict.PASS;
                boolean unassisted=initial && unassisted(plan,trial);
                try {
                    if(medium) {
                        var channel=MediumCorridor.bind(terminals,check);
                        new MediumReview(channel,installation,trial,raw,rule,bp).measure(observations);
                    } else {
                        var trace=new Trace(trial,aliases);
                        if(initial)trace.initial(check.get("clock").getAsString(),promised,unassisted,observations);
                        else if(op.equals("startup"))trace.startup(rule,observations);
                        else if(op.equals("behavior"))trace.behavior(check.getAsJsonObject("model"),plan,observations);
                        else trace.transfer(rule,observations);
                    }
                } catch(Finding f) {
                    status=f.status;
                    var message=obj("trial",plan.id(),"code",f.code,"gt",Math.floorDiv(f.tick,2),
                            "phase",Math.floorMod(f.tick,2)==0?"pre":"post","message",f.getMessage(),
                            "status",status.name(),"obligation",check.get("id"),"source",check.get("source"));
                    if(f.obstruction!=null)message.add("obstruction",f.obstruction);
                    String live=check.get(check.has("candidateCheckId")?"candidateCheckId":"id").getAsString();
                    var key=List.of(plan.id(),live,f.code,Integer.toString(f.tick));
                    var existing=diagnosed.putIfAbsent(key,message);
                    if(existing==null)diagnostics.add(message);
                    else {
                        if(!existing.has("relatedObligations"))existing.add("relatedObligations",new JsonArray());
                        existing.getAsJsonArray("relatedObligations").add(check.get("id"));
                    }
                    summary.add("finding",message);
                }
                summary.addProperty("status",status.name());
                if(initial) {
                    summary.addProperty("coldStart",unassisted?status.name():"NOT_RUN");
                    if(unassisted)cold=cold==null?status:cold.and(status);
                }
                summary.add("observations",observations);
                trials.add(summary);
                result=result.and(status);
            }
            if(initial) {
                check.add("initialState",obj("status",result.name(),"trials",trials,
                        "coldStart",cold==null?"NOT_RUN":cold.name(),
                        "basis","observations.json#trials/samples"));
                if(result!=Verdict.PASS && !"ERROR".equals(text(check,"status")) &&
                        !"FAIL".equals(text(check,"status")))check.addProperty("status",result.name());
                checks.add(obj("id",check.get("id"),"operation","initialState","status",result.name(),"trials",trials));
                overall=overall.and(result);
                continue;
            }
            if(medium && op.equals("connection")) {
                check.add("layoutStatus",check.get("status"));
                check.add("receiverProof",obj("status",result.name(),"trials",trials));
                if(!"PASS".equals(check.get("layoutStatus").getAsString()))
                    result=result.and(Verdict.INCONCLUSIVE);
            }
            check.addProperty("status",result.name());
            check.addProperty("basis",medium?"observations.json#trials/contactEvidence":"observations.json#trials/samples");
            check.add("trials",trials);
            checks.add(obj("id",check.get("id"),"operation",op,"status",result.name(),"trials",trials));
            overall=overall.and(result);
        }
        return obj("checks",checks,"diagnostics",diagnostics,"status",overall.name());
    }

    private static String text(JsonObject object,String key) {
        return object.has(key)?object.get(key).getAsString():"";
    }
    private static boolean unassisted(Scenario.Trial plan,JsonObject trial) {
        if(plan.actions().stream().anyMatch(a->a.gt()<0 &&
                Set.of("drive","inject","use","interact","take","drop").contains(a.kind())))return false;
        if(trial!=null && trial.has("driveReadbacks"))for(var entry:trial.getAsJsonArray("driveReadbacks")) {
            var drive=entry.getAsJsonObject();
            if("setup".equals(text(drive,"stage")) || drive.has("gt") && drive.get("gt").getAsInt()<0)return false;
        }
        return true;
    }
    private static Map<String,Boolean> directInitial(JsonObject model) {
        var result=new LinkedHashMap<String,Boolean>();
        var initial=new HashMap<Integer,Boolean>();
        for(var entry:model.getAsJsonArray("registers")) {
            var reg=entry.getAsJsonObject();
            initial.put(reg.get("read").getAsInt(),reg.get("initial").getAsBoolean());
        }
        for(var bind:model.getAsJsonObject("outputBits").entrySet()) {
            var value=initial.get(bind.getValue().getAsInt());
            if(value!=null)result.put(bind.getKey(),value);
        }
        return result;
    }
    private static final class Trace {
        private final NavigableMap<Integer,JsonObject> rows=new TreeMap<>();
        private final Map<String,List<String>> aliases;
        private final Map<String,String> resolved=new HashMap<>();
        private final int first,last;
        Trace(JsonObject trial,Map<String,List<String>> aliases) {
            this.aliases=aliases;
            if(trial==null || !trial.has("samples"))throw gap(0,"缺少用例的端口采样");
            for(var item:trial.getAsJsonArray("samples")) {
                var sample=item.getAsJsonObject();
                if(!sample.has("gt") || !sample.has("phase"))throw gap(0,"采样未注明时刻或相位");
                int t=2*sample.get("gt").getAsInt();
                switch(sample.get("phase").getAsString()) {
                    case "post" -> t++;
                    case "pre" -> { }
                    default -> throw gap(t,"未知观察相位");
                }
                if(rows.putIfAbsent(t,sample)!=null)throw gap(t,"同一观察边界重复");
            }
            if(rows.isEmpty())throw gap(0,"没有端口样本");
            first=rows.firstKey();last=rows.lastKey();
            if((long)last-first+1!=rows.size())throw gap(first,"原生传输记录缺少观察边界");
        }

        private String resolve(String name,JsonObject values) {
            if(values.has(name))return name;
            var seen=new HashSet<String>();
            var todo=new ArrayDeque<String>();todo.add(name);
            while(!todo.isEmpty()) {
                var step=todo.remove();
                if(!seen.add(step))continue;
                if(values.has(step))return step;
                todo.addAll(aliases.getOrDefault(step,List.of()));
            }
            return name;
        }
        private int value(String name,int t) {
            var sample=rows.get(t);
            if(sample==null || !sample.has("values"))throw gap(t,"缺少观察边界 "+name);
            var values=sample.getAsJsonObject("values");
            if(!values.has(name) && sample.has("contacts") && sample.getAsJsonObject("contacts").has(name))
                values=sample.getAsJsonObject("contacts");
            String key=resolved.get(name);
            if(key==null) {
                key=resolve(name,values);
                resolved.put(name,key);
            }
            if(!values.has(key) || !values.get(key).isJsonPrimitive())throw gap(t,"缺少接触面读数 "+name);
            var raw=values.getAsJsonPrimitive(key);
            if(!raw.isNumber() || raw.getAsInt()<0 || raw.getAsInt()>15)throw gap(t,"无效强度 "+name);
            return raw.getAsInt();
        }
        private Finding premise(String pin,String code,int t,String message) {
            var sample=rows.get(t);
            String key=resolved.getOrDefault(pin,pin);
            boolean external=sample!=null && sample.has("drivers") &&
                    sample.getAsJsonObject("drivers").has(resolve(key,sample.getAsJsonObject("drivers")));
            return new Finding(external?Verdict.ERROR:Verdict.FAIL,code,t,pin+" "+message);
        }
        private static long after(int t,int gt) { return (long)t+2L*gt; }
        private int transition(String name,int t,boolean high) {
            for(int i=Math.max(first+1,t);i<=last;i++)
                if((value(name,i)>0)==high && (value(name,i-1)>0)!=high)return i;
            return Integer.MAX_VALUE;
        }
        private void initial(String clock,Map<String,Boolean> required,boolean unassisted,JsonArray checks) {
            // Before any sampling edge, even an edge injected during preparation. A preparation
            // pulse cannot stand in for power-on state. Record genuinely unassisted trials separately.
            int edge=transition(clock,first+1,true);
            int t=Math.min(0,edge-1);
            if(t<first || t>last || value(clock,first)>0)throw gap(first,"未看到首次采样前的初值");
            var ready=levels(new ArrayList<>(required.keySet()),t);
            checks.add(obj("at",boundary(t),"initial",required,"observed",ready,"unassisted",unassisted,
                    "firstRise",edge==Integer.MAX_VALUE?null:boundary(edge)));
            if(!ready.equals(required))throw new Finding(Verdict.FAIL,"INITIAL_STATE",t,
                    "首次采样前寄存器应为 "+required+"，实测 "+ready);
        }
        private void startup(JsonObject protocol,JsonArray checks) {
            int next=first+1, start=first;
            for(var item:protocol.getAsJsonArray("actions")) {
                var pulse=item.getAsJsonObject();
                String pin=pulse.get("port").getAsString();
                int width=pulse.get("widthGt").getAsInt();
                int rise=transition(pin,next,true);
                if(rise==Integer.MAX_VALUE)throw gap(next,"未见启动脉冲 "+pin);
                if(checks.isEmpty())start=rise;
                int fall=transition(pin,rise+1,false);
                if(fall==Integer.MAX_VALUE && last<after(rise,width))throw gap(last,"启动脉冲未结束 "+pin);
                if(fall!=after(rise,width))throw premise(pin,"STARTUP_WIDTH",rise,"启动脉冲宽度不符，要求 "+width+"gt");
                checks.add(obj("port",pin,"riseGt",Math.floorDiv(rise,2),"widthGt",width));
                next=fall;
            }
            String ready=protocol.get("ready").getAsString();
            long limit=after(start,protocol.get("withinGt").getAsInt());
            for(int i=start;i<=Math.min(last,limit);i++)if(value(ready,i)>0) {
                checks.add(obj("ready",ready,"gt",Math.floorDiv(i,2)));return;
            }
            if(limit>last)throw gap(last,"就绪观察窗口不完整 "+ready);
            throw new Finding(Verdict.FAIL,"STARTUP_TIMEOUT",(int)limit,"到期未就绪 "+ready);
        }

        private List<Integer> vector(List<String> names,int t,boolean power) {
            var values=new ArrayList<Integer>();
            for(String name:names) {
                int level=value(name,t);
                values.add(power?level:level==0?0:1);
            }
            return values;
        }
        private static List<String> names(JsonObject rule,String key) {
            return rule.getAsJsonArray(key).asList().stream().map(JsonElement::getAsString).toList();
        }
        private Map<String,Boolean> levels(List<String> pins,int time) {
            var result=new LinkedHashMap<String,Boolean>();
            for(var pin:pins)result.put(pin,value(pin,time)>0);
            return result;
        }
        private static JsonObject boundary(int index) {
            return obj("gt",Math.floorDiv(index,2),"phase",(index&1)==0?"pre":"post");
        }

        /** No latency is invented for combinational HDL. Measure the common stable suffix on each
         *  stimulus with a test observation and report the covered inputs, including internal pins. */
        private void behavior(JsonObject model,Scenario.Trial trial,JsonArray checks) {
            if(model==null)throw gap(first,"缺少待核对的组合逻辑关系");
            var reference=new LogicReference(model);
            var inputs=names(model,"inputs");
            var outputs=names(model,"outputs");
            var observations=new TreeSet<Integer>();
            for(var check:trial.checks()) {
                int gt=check.gt()+check.window();
                observations.add(Math.min(last,2*gt+1));
            }
            observations.add(last);
            int start=Math.max(0,first);
            if(start>last)throw gap(last,"缺少正式观察时刻");
            var data=levels(inputs,start);
            for(int end=start;end<=last;end++) {
                var next=end==last?null:levels(inputs,end+1);
                if(data.equals(next))continue;
                if(!observations.subSet(start,true,end,true).isEmpty()) {
                    var expected=reference.outputs(data);
                    var measured=levels(outputs,end);
                    int stable=end;
                    while(stable>start && levels(outputs,stable-1).equals(measured))stable--;
                    checks.add(obj("from",boundary(start),"inputs",data,"expected",expected,"actual",measured,
                            "stableFrom",boundary(stable),"through",boundary(end)));
                    if(!expected.equals(measured))throw new Finding(Verdict.FAIL,"LOGIC_OUTPUT",end,
                            "按实到输入 "+data+" 应为 "+expected+"，实测 "+measured);
                }
                start=end+1;
                data=next;
            }
            if(checks.isEmpty())throw gap(last,"没有完整观察到组合逻辑的输入和输出");
        }

        private static int limit(JsonObject rule,String field) {
            return rule.has(field)?rule.get(field).getAsInt():0;
        }
        private void checkEdges(String pin,JsonObject rule,boolean sampledClock,boolean requireEdge) {
            String suffix=sampledClock?"":"Gt";
            int period=limit(rule,"minPeriod"+suffix);
            int high=limit(rule,"minHigh"+suffix);
            int low=limit(rule,"minLow"+suffix);
            int pulse=limit(rule,"pulseGt");
            if(pulse!=Integer.MAX_VALUE)high=Math.max(high,pulse);
            int power=limit(rule,"minimumPower");
            boolean level=value(pin,first)>0;
            Integer start=null,rise=null;
            for(int t=first;t<=last;t++) {
                int v=value(pin,t);
                if(v>0 && v<power)throw premise(pin,"INPUT_POWER",t,"强度 "+v+" 低于下限 "+power);
                if((v>0)==level)continue;
                if(start!=null && t<after(start,level?high:low))
                    throw premise(pin,level?"PULSE_HIGH":"PULSE_LOW",t,"电平保持不足 "+(level?high:low)+"gt");
                if(!level) {
                    if(rise!=null && t<after(rise,period))
                        throw premise(pin,"CLOCK_PERIOD",t,"相邻上升沿不足 "+period+"gt");
                    rise=t;
                }
                start=t;
                level=!level;
            }
            if(requireEdge && rise==null)throw gap(first,"缺少脉冲或时钟上升沿 "+pin);
            if(start!=null && last<after(start,level?high:low))
                throw gap(last,"末次电平维持时长尚不能核实 "+pin);
        }
        private List<Integer> changes(String name,int baseline) {
            var transitions=new ArrayList<Integer>();
            boolean high=value(name,baseline)>0;
            for(int t=baseline+1;t<=last;t++)if((value(name,t)>0)!=high) {
                transitions.add(t);
                high=!high;
            }
            return transitions;
        }

        /** Pair both polarities on a delayed wire. A later launch can precede an earlier arrival. */
        private void edgeTransfer(JsonObject rule,String source,String receiver,JsonArray checks) {
            var launches=changes(source,first);
            if(launches.isEmpty())throw gap(first,"未观察到输入边沿 "+source);
            int baseline=launches.getFirst()-1;
            boolean invert="inverted".equals(rule.get("relation").getAsString());
            if(((value(source,baseline)>0)^invert)!=(value(receiver,baseline)>0))
                throw gap(baseline,"首个输入边沿前的接收端尚未稳定 "+receiver);
            var arrivals=changes(receiver,baseline);
            int earliest=limit(rule,"earliestGt"),latest=limit(rule,"latestGt");
            int lowerHigh=limit(rule,"minHighGt"),lowerLow=limit(rule,"minLowGt");
            if(limit(rule,"pulseGt")!=Integer.MAX_VALUE)lowerHigh=Math.max(lowerHigh,limit(rule,"pulseGt"));
            if(invert) { int n=lowerHigh;lowerHigh=lowerLow;lowerLow=n; }
            int previousRise=-1;
            boolean pulse="PULSE".equals(rule.get("medium").getAsString());
            for(int i=0;i<launches.size();i++) {
                int start=launches.get(i);
                long ceiling=after(start,latest);
                if(i>=arrivals.size()) {
                    if(last<ceiling)throw gap(last,"尚未观察到完整的边沿响应期 "+receiver);
                    throw new Finding(Verdict.FAIL,"TRANSFER_EDGE_MISSING",start,"缺少接收端边沿 "+receiver);
                }
                int end=arrivals.get(i);
                boolean high=(value(source,start)>0)^invert;
                if(end<after(start,earliest))throw new Finding(Verdict.FAIL,"TRANSFER_EARLY",end,"边沿提前 "+receiver);
                if(end>ceiling)throw new Finding(Verdict.FAIL,"TRANSFER_LATE",end,"边沿超时 "+receiver);
                if((value(receiver,end)>0)!=high)
                    throw new Finding(Verdict.FAIL,"TRANSFER_EDGE",end,"边沿方向不符 "+receiver);
                if(high) {
                    if(previousRise>=0 && end<after(arrivals.get(previousRise),limit(rule,"minPeriodGt")))
                        throw new Finding(Verdict.FAIL,"TRANSFER_PERIOD",end,"接收端周期不足 "+receiver);
                    previousRise=i;
                } else if(pulse && previousRise>=0 && end-arrivals.get(previousRise)!=start-launches.get(previousRise))
                    throw new Finding(Verdict.FAIL,"TRANSFER_WIDTH",end,"接收端脉宽与输入不符 "+receiver);
                int required=Math.max(high?lowerHigh:lowerLow,limit(rule,"stableGt"));
                if(i+1<arrivals.size() && arrivals.get(i+1)<after(end,required))
                    throw new Finding(Verdict.FAIL,"TRANSFER_WIDTH",end,"接收端稳定期不足 "+receiver);
                if(i+1==arrivals.size() && (last<after(end,required) || pulse && high))
                    throw gap(last,"末次输出脉冲尚未观察完整 "+receiver);
                checks.add(obj("source",source,"destination",receiver,"edge",high?"rising":"falling",
                        "launch",boundary(start),"arrival",boundary(end)));
            }
            if(arrivals.size()>launches.size())
                throw new Finding(Verdict.FAIL,"TRANSFER_EDGE_EXTRA",arrivals.get(launches.size()),"接收端多出边沿 "+receiver);
        }
        private void transfer(JsonObject rule,JsonArray checks) {
            var sources=names(rule,"sources");
            var destinations=names(rule,"destinations");
            String relation=rule.get("relation").getAsString();
            String medium=rule.get("medium").getAsString();
            if(!Set.of("DIGITAL","ANALOG","PULSE","CLOCK").contains(medium) ||
                    !Set.of("identity","inverted","threshold").contains(relation))
                throw gap(first,"该介质需要对应的原生传输记录 "+medium+"/"+relation);
            boolean power=medium.equals("ANALOG");
            boolean sampled="sampled".equals(rule.get("path").getAsString());
            int latest=rule.get("latestGt").getAsInt(), earliest=rule.get("earliestGt").getAsInt();
            if(latest==Integer.MAX_VALUE)throw gap(first,"契约未给最迟有效界限");
            for(String pin:sources)checkEdges(pin,rule,false,medium.equals("PULSE") || medium.equals("CLOCK"));
            if(!sampled && !power && sources.size()==1 &&
                    (medium.equals("PULSE") || medium.equals("CLOCK") || limit(rule,"pulseGt")<latest &&
                            !changes(sources.getFirst(),first).isEmpty())) {
                edgeTransfer(rule,sources.getFirst(),destinations.getFirst(),checks);
                return;
            }
            var starts=new ArrayList<Integer>();
            if(sampled) {
                String clock=rule.get("clock").getAsString();
                checkEdges(clock,rule.getAsJsonObject("windowGt"),true,true);
                for(int t=transition(clock,first+1,true);t<=last;t=transition(clock,t+1,true))starts.add(t);
            } else {
                starts.add(first);
                var old=vector(sources,first,power);
                for(int t=first+1;t<=last;t++) {
                    var current=vector(sources,t,power);
                    if(!current.equals(old))starts.add(t);
                    old=current;
                }
            }
            for(int i=0;i<starts.size();i++) {
                int t=starts.get(i);
                int until=i+1<starts.size()?starts.get(i+1):last+1;
                var expected=vector(sources,t,power);
                if(sampled) {
                    var window=rule.getAsJsonObject("windowGt");
                    long begin=after(t,-window.get("setup").getAsInt()),end=after(t,window.get("hold").getAsInt());
                    if(begin<first || end>last)throw gap(t,"缺少采样前后的数据窗口");
                    for(int j=(int)begin;j<=end;j++)if(!vector(sources,j,power).equals(expected))
                        throw premise(sources.getFirst(),j<t?"SETUP":"HOLD",j,"采样窗口内载荷变化");
                }
                if(relation.equals("inverted"))expected.replaceAll(n->power?15-n:1-n);
                if(relation.equals("threshold"))expected.replaceAll(n->n>=rule.get("threshold").getAsInt()?1:0);
                long due=after(t,latest);
                if(due>=until) {
                    if(i==0 && !sampled && until<=1)continue;
                    if(until==last+1)throw gap(t,"最后一组输入的输出观察窗口不完整");
                    throw gap(t,"输入保持不足以观察整组输出");
                }
                boolean exact=power && !relation.equals("threshold");
                if(t>first && earliest>0) {
                    var prior=vector(destinations,t-1,exact);
                    for(int j=t;j<after(t,earliest);j++)if(!vector(destinations,j,exact).equals(prior))
                        throw new Finding(Verdict.FAIL,"TRANSFER_EARLY",j,"早于允许时刻变化 "+destinations);
                }
                long heldUntil=after((int)due,limit(rule,"stableGt"));
                if(heldUntil>last)throw gap(last,"末组输出稳定时间尚不能核实 "+destinations);
                int stop=Math.max(until,(int)heldUntil+1);
                for(int j=(int)due;j<stop;j++) {
                    var actual=vector(destinations,j,exact);
                    if(!expected.equals(actual))
                        throw new Finding(Verdict.FAIL,"TRANSFER_VALUE",j,destinations+" 要求 "+expected+"，实测 "+actual);
                }
                int firstStable=(int)due,lastStable=t;
                String slowest=null;
                for(int k=0;k<destinations.size();k++) {
                    int arrival=(int)due;
                    while(arrival>t && vector(List.of(destinations.get(k)),arrival-1,exact).getFirst().equals(expected.get(k)))arrival--;
                    if(arrival==t && (t==first || vector(List.of(destinations.get(k)),t-1,exact).getFirst().equals(expected.get(k))))continue;
                    firstStable=Math.min(firstStable,arrival);
                    if(arrival>=lastStable) {
                        lastStable=arrival;
                        slowest=destinations.get(k);
                    }
                }
                if(lastStable-firstStable>2L*rule.get("maxSkewGt").getAsInt())
                    throw new Finding(Verdict.FAIL,"BUS_SKEW",lastStable,"最慢位 "+slowest+" 于 "+boundary(lastStable)+
                            " 有效，最快位于 "+boundary(firstStable)+" 有效，超出 "+rule.get("maxSkewGt")+"gt 偏斜上限");
                checks.add(obj("fromGt",Math.floorDiv(t,2),"validGt",Math.floorDiv(lastStable,2),
                        "untilGt",Math.floorDiv(stop-1,2),"expected",expected,"destinations",destinations));
            }
            if(checks.isEmpty())throw gap(first,"未观察到可核对的传输窗口");
        }
    }
}
