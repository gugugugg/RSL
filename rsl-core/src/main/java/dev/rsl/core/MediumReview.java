package dev.rsl.core;

import com.google.gson.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.core.ProtocolReview.*;

/** Reconstruct deliveries from measured local channels. Built-in media have distinct proof conditions. */
final class MediumReview {
    private record Interval(int start,int end,List<JsonObject> cells) {}
    private final List<Interval> intervals=new ArrayList<>();
    private final MediumCorridor channel;
    private final JsonObject protocol;
    private final JsonObject trial,raw;
    private final List<Pos> positions;
    private final Blueprint blueprint;
    private final boolean spatialEvidence;

    MediumReview(MediumCorridor channel,Installation site,JsonObject trial,JsonObject raw,JsonObject protocol,Blueprint blueprint) {
        if(channel==null || trial==null || !trial.has("contactEvidence"))throw gap(0,"缺少介质、端点或接收端观察");
        this.channel=channel;
        this.trial=trial;
        this.raw=raw;
        this.blueprint=blueprint;
        spatialEvidence=Semantics.isV3(Semantics.revision(blueprint.metadata()));
        this.protocol=protocol;
        positions=channel.points().stream().map(p->site.world(channel.part(),p)).toList();
        for(var item:trial.getAsJsonArray("contactEvidence")) {
            var record=item.getAsJsonObject();
            if(!channel.from().equals(text(record,"from")) || !channel.to().equals(text(record,"to")) ||
                    !channel.medium().equals(text(record,"medium")) || !channel.part().equals(text(record,"part")) ||
                    channel.connection()!=record.get("connection").getAsBoolean())continue;
            if(!site.dimension(channel.part()).equals(text(record,"dimension")) ||
                    !Json.GSON.toJsonTree(positions).equals(record.get("world")))
                throw new Finding(Verdict.ERROR,"CONTACT_LOCATION",0,"通道的实测位置或维度与安装记录不符");
            if(!intervals.isEmpty())throw gap(0,"同一通道有多条未归属的记录");
            int next=0;
            for(var row:record.getAsJsonArray("intervals")) {
                var interval=row.getAsJsonObject();
                int start=boundary(interval,"gt","phase");
                int end=boundary(interval,"throughGt","throughPhase");
                if(start!=next || end<start)throw gap(next,"传输记录未连续覆盖每个观察相位");
                var cells=interval.getAsJsonArray("cells").asList().stream().map(JsonElement::getAsJsonObject).toList();
                if(cells.size()!=positions.size())throw gap(start,"传输路径缺格");
                for(int i=0;i<cells.size();i++)if(!cells.get(i).get("loaded").getAsBoolean())
                    throw gap(start,"实测时未载入通道格 "+positions.get(i).key());
                intervals.add(new Interval(start,end,cells));
                next=end+1;
            }
            if(record.get("samples").getAsInt()!=next || next!=2L*(trial.get("duration").getAsInt()+1L))
                throw gap(Math.max(0,next-1),"介质记录未覆盖完整实验");
        }
        if(intervals.isEmpty())throw gap(0,"缺少接收端观察 "+channel.from()+" -> "+channel.to());
    }
    void measure(JsonArray evidence) {
        String relation=text(protocol,"relation");
        String expected=switch(channel.medium()) {
            case "ITEM" -> "conserveItems";
            case "ENTITY" -> "entityPassage";
            case "FLUID" -> "fluidFlow";
            case "SPACE" -> "clearance";
            case "MECHANICAL" -> "stroke";
            default -> "";
        };
        if(!Set.of("identity",expected).contains(relation) || "sampled".equals(text(protocol,"path")))
            throw gap(0,"所需传输关系缺少实测判据 "+relation);
        var coverage=obj("from",channel.from(),"to",channel.to(),"sites",positions,"intervals",intervals.size(),
                "observedThroughGt",intervals.getLast().end/2);
        if(spatialEvidence && Set.of("SPACE","ENTITY").contains(channel.medium()))
            coverage.addProperty("continuousPassage","UNKNOWN");
        evidence.add(coverage);
        switch(channel.medium()) {
            case "ITEM" -> items(evidence);
            case "ENTITY" -> entities(evidence);
            case "FLUID" -> fluid(evidence);
            case "SPACE" -> clearance(evidence);
            case "MECHANICAL" -> stroke(evidence,coverage);
            default -> throw gap(0,"没有介质实测判据");
        }
    }
    private static String text(JsonObject object,String key) {
        return object.has(key)?object.get(key).getAsString():"";
    }
    private static int boundary(JsonObject row,String gt,String phase) {
        return 2*row.get(gt).getAsInt()+switch(text(row,phase)) {
            case "pre" -> 0; case "post" -> 1; default -> throw gap(0,"缺少通道观察相位");
        };
    }
    private static Finding failure(int time,String code,String reason) {
        return new Finding(Verdict.FAIL,code,time,reason);
    }
    private static JsonObject at(int time) { return obj("gt",time/2,"phase",(time&1)==0?"pre":"post"); }
    private void timing(int start,int arrival) {
        long elapsed=(long)arrival-start;
        if(elapsed<2L*protocol.get("earliestGt").getAsInt())
            throw failure(arrival,"TRANSFER_EARLY","接收端过早改变");
        if(elapsed>2L*protocol.get("latestGt").getAsInt())
            throw failure(arrival,"TRANSFER_LATE","接收端到达超时");
    }
    private Finding missing(int start,String name) {
        long deadline=start+2L*protocol.get("latestGt").getAsInt();
        if(intervals.getLast().end>=deadline)
            return failure((int)deadline,"TRANSFER_TIMEOUT",name+" 自 "+at(start)+" 发出，至 "+at((int)deadline)+" 未到达");
        return gap(start,name+" 未观察到完整传输");
    }
    private JsonObject origin(int index) {
        var local=channel.points().get(index);
        var row=obj("part",channel.part(),"local",local,"world",positions.get(index));
        blueprint.cell(channel.part(),local).ifPresent(c->{
            row.addProperty("owner",c.owner());
            row.addProperty("plannedBlock",c.block());
            if(c.origin()!=null)row.add("source",Json.GSON.toJsonTree(c.origin()));
        });
        return row;
    }
    private JsonObject occupancy(Interval interval,int index) {
        int ordinal=intervals.indexOf(interval);
        var where=origin(index);
        if(ordinal>0)where.add("previous",intervals.get(ordinal-1).cells.get(index));
        where.add("observed",interval.cells.get(index));
        return obj("at",at(interval.start),"from",origin(0),"to",origin(channel.receiver()),
                "cell",where,"intervalIndex",ordinal,"cellIndex",index);
    }
    private Finding blocked(Interval interval,int index,String code,String reason) {
        var finding=failure(interval.start,code,reason+" "+positions.get(index).key());
        if(spatialEvidence)finding.obstruction=occupancy(interval,index);
        return finding;
    }
    private void clearance(JsonArray out) {
        int cells=channel.receiver()-1;
        if(protocol.has("clearance") && cells<protocol.get("clearance").getAsInt())
            throw failure(0,"CHANNEL_CLEARANCE","承诺至少 "+protocol.get("clearance")+" 个净空格，只有 "+cells+" 个");
        for(var row:intervals)for(int i=1;i<channel.receiver();i++)
            if(!row.cells.get(i).get("air").getAsBoolean())
                throw blocked(row,i,"CHANNEL_BLOCKED","净空被占用");
        if(!channel.connection() && !protocol.has("clearance"))throw gap(0,"手工空间未声明完整净空范围");
        out.add(obj("clearCells",channel.receiver()-1,"through",at(intervals.getLast().end)));
    }

    private static String pistonState(JsonObject actuator) {
        String body=text(actuator,"block");
        if(!body.equals("minecraft:piston") && !body.equals("minecraft:sticky_piston"))return "";
        return actuator.has("state")?text(actuator.getAsJsonObject("state"),"extended"):"";
    }

    /** Boundary samples establish a push. They do not establish continuous clearance between updates. */
    JsonObject motion() {
        var stages=new JsonArray();
        var missing=new LinkedHashSet<>(List.of("extend","hold","retract"));
        var chunks=new LinkedHashSet<List<Integer>>();
        for(var p:positions)chunks.add(List.of(Math.floorDiv(p.x(),16),Math.floorDiv(p.z(),16)));
        int n=channel.receiver();
        boolean extended=false;
        String previous="";
        for(int i=0;i<intervals.size();i++) {
            var interval=intervals.get(i);
            var cells=interval.cells;
            var actuator=cells.getFirst();
            String body=text(actuator,"block"),head=text(cells.get(1),"block");
            boolean moving=body.equals("minecraft:moving_piston");
            String state=pistonState(actuator);
            boolean deployed=state.equals("true");
            String stage="";
            if(deployed && head.equals("minecraft:moving_piston"))stage="extend";
            else if(deployed && head.equals("minecraft:piston_head"))stage="hold";
            else if(extended && moving)stage="retract";
            else if(previous.equals("retract") && state.equals("false") && !head.equals("minecraft:piston_head")) {
                var row=stages.get(stages.size()-1).getAsJsonObject();
                row.add("settledAt",at(interval.start));
                row.addProperty("afterIntervalIndex",i);
                row.add("after",motionState(cells,n));
            }
            if(!stage.isEmpty()) {
                JsonObject row;
                if(!stage.equals(previous)) {
                    missing.remove(stage);
                    row=obj("phase",stage,"at",at(interval.start),"intervalIndex",i);
                    if(i>0)row.add("before",motionState(intervals.get(i-1).cells,n));
                    stages.add(row);
                } else row=stages.get(stages.size()-1).getAsJsonObject();
                row.add("through",at(interval.end));
                row.addProperty("throughIntervalIndex",i);
                row.add("after",motionState(cells,n));
            }
            previous=stage;
            extended=deployed || extended && moving;
        }
        return obj("kind","motion","basis","contactEvidence","axis",channel.direction().axis(),
                "from",origin(0),"payload",origin(n),"target",origin(n+1),"chunks",chunks,
                "crossChunk",chunks.size()>1,"phases",stages,"missingPhases",missing,"safety","UNKNOWN");
    }

    private static JsonObject motionState(List<JsonObject> cells,int n) {
        return obj("actuator",cells.getFirst(),"head",cells.get(1),"load",cells.get(n),"target",cells.get(n+1));
    }

    private static boolean air(String block) {
        return block.equals(Blueprint.AIR) || block.equals("minecraft:cave_air") || block.equals("minecraft:void_air");
    }

    // On a one-cell push a block may still occupy its original site or have arrived from the
    // previous one. Moving piston placeholders carry no recoverable payload identity.
    private int unexpectedOccupant(Interval row) {
        int n=channel.receiver();
        var before=intervals.getFirst().cells;
        for(int i=channel.connection()?1:n+1;i<=n+1;i++) {
            String block=text(row.cells.get(i),"block");
            if(block.isEmpty())throw gap(row.start,"缺少行程格读数 "+positions.get(i).key());
            if(air(block) || block.equals("minecraft:moving_piston") ||
                    i==1 && block.equals("minecraft:piston_head"))continue;
            if(i<=n && block.equals(text(before.get(i),"block")))continue;
            if(i>1 && block.equals(text(before.get(i-1),"block")))continue;
            return i;
        }
        return -1;
    }

    private void inspectStroke(Interval row,JsonObject coverage,boolean started,boolean delivered) {
        var body=row.cells.getFirst();
        String state=pistonState(body);
        String head=text(row.cells.get(1),"block");
        boolean headInPlace=head.equals("minecraft:moving_piston") || head.equals("minecraft:piston_head");
        boolean ready=!started && state.equals("false") && (!channel.connection() || !headInPlace);
        boolean pushing=state.equals("true") && (!channel.connection() || headInPlace);
        boolean actuatorKnown=!state.isEmpty() && body.getAsJsonObject("state").has("facing");
        int obstacle=unexpectedOccupant(row);
        if(obstacle>=0) {
            if(!delivered && actuatorKnown && (ready || pushing))
                throw blocked(row,obstacle,"STROKE_CLEARANCE","行程出现额外占用");
            if(!coverage.has("unexpectedOccupancy")) {
                var observation=occupancy(row,obstacle);
                observation.addProperty("effect","UNKNOWN");
                coverage.add("unexpectedOccupancy",observation);
            }
            if(!delivered)throw gap(row.start,"行程格 "+positions.get(obstacle).key()+" 发生变化，运动阶段不明确");
        }
        if(delivered || text(body,"block").equals("minecraft:moving_piston"))return;
        if(!actuatorKnown || !(state.equals("true") || state.equals("false")))
            throw gap(row.start,"缺少活塞伸缩状态 "+positions.getFirst().key());
        if(state.equals("true") && !pushing)throw gap(row.start,"未辨认出活塞头的运动阶段");
    }

    private void stroke(JsonArray out,JsonObject coverage) {
        int n=channel.receiver();
        var initial=intervals.getFirst().cells;
        var payload=initial.get(n);
        String id=text(payload,"block");
        String target=text(initial.get(n+1),"block");
        boolean clear=spatialEvidence?air(target):target.equals(Blueprint.AIR);
        if(spatialEvidence) {
            if(channel.connection())out.add(motion());
            boolean alreadyAtTarget=!clear && blueprint.cell(channel.part(),channel.points().get(n))
                    .map(c->target.equals(c.block())).orElse(false);
            if(!pistonState(initial.getFirst()).equals("false") || alreadyAtTarget || target.isEmpty()
                    || target.equals("minecraft:moving_piston") || id.equals("minecraft:moving_piston"))
                throw gap(0,"未观察到伸出前的负载和净空");
            if(id.isEmpty() || air(id) || !payload.has("state"))throw gap(0,"没有可辨认的机械载荷");
        }
        if(!clear)
            throw blocked(intervals.getFirst(),n+1,"STROKE_CLEARANCE","初始行程被占用");
        if(id.equals("minecraft:air"))throw gap(0,"没有可辨认的机械载荷");
        String facing=switch(channel.direction().axis()) {
            case "+X" -> "east"; case "-X" -> "west"; case "+Y" -> "up"; case "-Y" -> "down";
            case "+Z" -> "south"; case "-Z" -> "north"; default -> throw gap(0,"未识别机械轴向");
        };
        Integer start=null;
        boolean delivered=false;
        for(var row:intervals) {
            var body=row.cells.getFirst();
            var actuator=body.getAsJsonObject("state");
            if(spatialEvidence) {
                inspectStroke(row,coverage,start!=null,delivered);
                if(delivered || text(body,"block").equals("minecraft:moving_piston"))continue;
            }
            if(!facing.equals(text(actuator,"facing")))throw failure(row.start,"STROKE_AXIS","活塞轴向与接收面不符");
            if(!"true".equals(text(actuator,"extended")))continue;
            if(start==null)start=row.start;
            var reached=row.cells.get(n+1);
            if(!id.equals(text(reached,"block")))continue;
            if(spatialEvidence && !reached.has("state"))throw gap(row.start,"未观察到实际到达的负载状态");
            if(!payload.get("state").equals(reached.get("state")))continue;
            if(channel.connection() && !text(row.cells.get(1),"block").equals("minecraft:piston_head"))continue;
            timing(start,row.start);
            out.add(obj("stroke",1,"payload",id,"actuation",at(start),"arrival",at(row.start),
                    "from",positions.get(n),"to",positions.get(n+1)));
            if(!spatialEvidence)return;
            delivered=true;
        }
        if(delivered)return;
        if(start==null)throw gap(0,"未见活塞实际伸出");
        throw missing(start,"机械载荷");
    }

    private static boolean water(JsonObject cell) {
        return Set.of("minecraft:water","minecraft:flowing_water").contains(text(cell,"fluid")) &&
                cell.get("amount").getAsInt()>0;
    }
    private void fluid(JsonArray out) {
        int receiver=channel.receiver();
        Integer start=null,arrival=null;
        for(var row:intervals) {
            var input=row.cells.getFirst();
            if(!water(input) || !input.get("source").getAsBoolean()) {
                if(start!=null)throw failure(row.start,"FLUID_INLET","入口流体丢失或被替换");
                continue;
            }
            if(start==null)start=row.start;
            if(!water(row.cells.get(receiver))) {
                if(arrival!=null)throw failure(row.start,"FLUID_INTERRUPTED","出口流体中断");
                continue;
            }
            int amount=input.get("amount").getAsInt();
            for(int i=1;i<=receiver;i++) {
                var cell=row.cells.get(i);
                if(!water(cell) || cell.get("source").getAsBoolean() || cell.get("amount").getAsInt()>=amount)
                    throw failure(row.start,"FLUID_DIRECTION","水渠断流、倒灌或出现新水源 "+positions.get(i).key());
                amount=cell.get("amount").getAsInt();
            }
            if(arrival==null) {
                arrival=row.start;
                timing(start,arrival);
                out.add(obj("fluid","minecraft:water","inlet",at(start),"outlet",at(arrival),
                        "sourceAmount",input.get("amount"),"outletAmount",amount));
            }
        }
        if(start==null)throw gap(0,"未见实际水源");
        if(arrival==null)throw missing(start,"水流");
        if(arrival==0)throw gap(0,"出口在观察前已充水，未见到达过程");
    }

    private void entities(JsonArray out) {
        var offered=new LinkedHashMap<String,Integer>();
        var types=new HashMap<String,String>();
        var arrivals=new HashSet<String>();
        for(var row:intervals) {
            var seen=new HashSet<String>();
            for(int i=0;i<=channel.receiver();i++)for(var entity:row.cells.get(i).getAsJsonObject("occupants").entrySet()) {
                String uuid=entity.getKey(),type=entity.getValue().getAsString();
                if(!seen.add(uuid))throw failure(row.start,"ENTITY_DUPLICATED","同一实体出现在两个通道位置 "+uuid);
                if(i==0) {
                    offered.putIfAbsent(uuid,row.start);
                    types.putIfAbsent(uuid,type);
                }
                if(!offered.containsKey(uuid))continue;
                if(!types.get(uuid).equals(type))throw failure(row.start,"ENTITY_CHANGED","实体种类改变 "+uuid);
                if(i==channel.receiver() && arrivals.add(uuid)) {
                    timing(offered.get(uuid),row.start);
                    out.add(obj("uuid",uuid,"type",type,"start",at(offered.get(uuid)),"arrival",at(row.start)));
                }
            }
        }
        if(offered.isEmpty())throw gap(0,"没有观察到入口实体");
        for(var item:offered.entrySet())if(!arrivals.contains(item.getKey()))throw missing(item.getValue(),item.getKey());
    }

    private static Map<JsonObject,Long> inventory(JsonObject cell,int time) {
        if(!cell.has("stacks"))throw failure(time,"ITEM_CONTAINER","传输端或漏斗不具备实际库存");
        var result=new LinkedHashMap<JsonObject,Long>();
        for(var value:cell.getAsJsonArray("stacks")) {
            var stack=value.getAsJsonObject().deepCopy();
            stack.remove("slot");
            long count=stack.has("count")?stack.remove("count").getAsLong():1;
            result.merge(stack,count,Long::sum);
        }
        return result;
    }
    private static void add(Map<JsonObject,Long> sum,Map<JsonObject,Long> values,long factor) {
        values.forEach((k,n)->sum.merge(k,factor*n,Long::sum));
        sum.values().removeIf(n->n==0);
    }
    private Map<JsonObject,Long> injected(int time) {
        var result=new LinkedHashMap<JsonObject,Long>();
        if((time&1)==0 || !raw.has("injections"))return result;
        for(var item:raw.getAsJsonArray("injections")) {
            var record=item.getAsJsonObject();
            if(!text(record,"trial").equals(text(trial,"id")) || !text(record,"part").equals(channel.part()) ||
                    !text(record,"kind").equals("stack") || record.get("gt").getAsInt()!=time/2 ||
                    !Json.GSON.toJsonTree(positions.getFirst()).equals(record.get("world")))continue;
            if(!record.has("before") || !record.has("after"))throw gap(time,"缺少注入前后库存");
            add(result,inventory(obj("stacks",record.get("after")),time),1);
            add(result,inventory(obj("stacks",record.get("before")),time),-1);
        }
        return result;
    }
    private record Batch(int time,long count) {}
    private void items(JsonArray out) {
        Map<JsonObject,Long> initial=null,previous=null;
        var balance=new LinkedHashMap<JsonObject,Long>();
        var issued=new LinkedHashMap<JsonObject,Long>();
        var delivered=new LinkedHashMap<JsonObject,Long>();
        var lastSent=new LinkedHashMap<JsonObject,Long>();
        var departures=new LinkedHashMap<JsonObject,ArrayDeque<Batch>>();
        int n=channel.receiver();
        int capacity=Integer.MAX_VALUE;
        for(var row:intervals) {
            if(protocol.has("capacity"))for(var endpoint:List.of(row.cells.getFirst(),row.cells.get(n))) {
                if(!endpoint.has("slots"))throw gap(row.start,"未记录通道端点的槽位容量");
                capacity=Math.min(capacity,endpoint.get("slots").getAsInt());
                if(capacity<protocol.get("capacity").getAsInt())
                    throw failure(row.start,"ITEM_CAPACITY","端点最少需要 "+protocol.get("capacity")+" 个槽位，实际 "+capacity);
            }
            var sum=new LinkedHashMap<JsonObject,Long>();
            for(var cell:row.cells)add(sum,inventory(cell,row.start),1);
            var source=inventory(row.cells.getFirst(),row.start);
            var destination=inventory(row.cells.get(n),row.start);
            if(initial==null) {
                initial=destination;
                previous=destination;
                add(balance,sum,1);
                add(issued,source,1);
            }
            var incoming=injected(row.start);
            add(balance,incoming,1);
            add(issued,incoming,1);
            if(channel.connection() && !balance.equals(sum))
                throw failure(row.start,"ITEM_BALANCE","通道内库存变化与已记录的注入不符");
            var sent=new LinkedHashMap<>(issued);
            add(sent,source,-1);
            var received=new LinkedHashMap<>(destination);
            add(received,initial,-1);
            var debit=new LinkedHashMap<>(sent);
            add(debit,lastSent,-1);
            for(var item:debit.entrySet()) {
                if(item.getValue()<0)throw failure(row.start,"ITEM_DIRECTION","存在未记录的反向运输 "+item.getKey());
                departures.computeIfAbsent(item.getKey(),k->new ArrayDeque<>()).addLast(new Batch(row.start,item.getValue()));
            }
            lastSent=sent;
            var delta=new LinkedHashMap<>(destination);
            add(delta,previous,-1);
            for(var item:delta.entrySet()) {
                var stack=item.getKey();
                if(item.getValue()<=0 || received.getOrDefault(stack,0L)>sent.getOrDefault(stack,0L))
                    throw failure(row.start,"ITEM_DIRECTION","出口的物品与输入扣减不符 "+stack);
                var queue=departures.get(stack);
                long remaining=item.getValue();
                while(remaining>0) {
                    if(queue==null || queue.isEmpty())throw failure(row.start,"ITEM_DIRECTION","出口缺少对应源端扣减 "+stack);
                    var batch=queue.removeFirst();
                    long count=Math.min(remaining,batch.count);
                    timing(batch.time,row.start);
                    out.add(obj("stack",stack,"count",count,"sourceDebit",at(batch.time),"arrival",at(row.start)));
                    if(count<batch.count)queue.addFirst(new Batch(batch.time,batch.count-count));
                    remaining-=count;
                }
                if(queue.isEmpty())departures.remove(stack);
            }
            delivered=received;
            previous=destination;
        }
        if(!departures.isEmpty())throw missing(departures.values().stream().mapToInt(q->q.getFirst().time).min().orElseThrow(),"在途物品");
        if(!channel.connection()) {
            var last=intervals.getLast();
            var sum=new LinkedHashMap<JsonObject,Long>();
            for(var cell:last.cells)add(sum,inventory(cell,last.start),1);
            if(!balance.equals(sum))throw failure(last.end,"ITEM_BALANCE","收尾库存变化与已记录的注入不符");
        }
        if(protocol.has("capacity"))out.add(obj("minSlots",capacity,"required",protocol.get("capacity")));
        if(delivered.isEmpty())throw gap(0,"未观察到源端扣减及接收端同类物品增加");
        out.add(obj("received",delivered.values().stream().mapToLong(Long::longValue).sum(),
                "observedGt",intervals.getLast().end/2,"balanced",true));
    }
}
