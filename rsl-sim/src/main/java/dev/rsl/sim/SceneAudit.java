package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.core.Scenario.Action;
import dev.rsl.sim.Judge.Status;

import java.util.*;

/** Bind environmental requests to this trial's ordered native events and independent readbacks. */
final class SceneAudit {
    private SceneAudit() {}
    private static JsonArray array(JsonObject obj,String key) {
        return obj.has(key) && obj.get(key).isJsonArray()?obj.getAsJsonArray(key):new JsonArray();
    }
    private static String text(JsonObject obj,String key) {
        return obj.has(key) && obj.get(key).isJsonPrimitive()?obj.get(key).getAsString():"";
    }
    private static boolean is(JsonObject row,String field,Object value) {
        return Objects.equals(row.get(field),Json.GSON.toJsonTree(value));
    }
    private static List<JsonObject> rows(JsonObject source,String key,String trial) {
        var list=new ArrayList<JsonObject>();
        for(var element:array(source,key))if(is(element.getAsJsonObject(),"trial",trial))list.add(element.getAsJsonObject());
        return list;
    }
    private static boolean position(JsonObject data,JsonObject row) {
        var p=data.getAsJsonObject("pos");
        var at=array(row,"position");
        return at.size()==3 && at.get(0).equals(p.get("x")) && at.get(1).equals(p.get("y")) && at.get(2).equals(p.get("z"))
                && (!data.has("dimension") || is(row,"dimension",data.get("dimension")));
    }
    private static boolean inventory(JsonObject data,JsonObject row) {
        for(var item:array(data,"inventory")) {
            var wanted=item.getAsJsonObject();
            boolean found=false;
            for(var observed:array(row,"inventory")) {
                var stack=observed.getAsJsonObject();
                if(!is(stack,"slot",wanted.get("slot")) || !is(stack,"id",wanted.get("id")))continue;
                int count=stack.has("count")?stack.get("count").getAsInt():1;
                if(!is(wanted,"count",count))return false;
                if(wanted.has("components") && !is(stack,"components",wanted.get("components")))return false;
                found=true;
            }
            if(!found)return false;
        }
        return true;
    }
    static void verify(Blueprint bp,Scenario spec,Scenario.Trial trial,JsonObject actual,JsonObject raw,List<Action> issued,
                       long t0,InputAudit.Findings findings) {
        if(!spec.timingSemantics())return;
        try {
            supportFixtures(bp,spec,actual,findings);
            actors(spec,trial,actual,raw,issued,t0,findings);
            portals(bp,spec,trial,raw,t0,findings,null);
        } catch(IllegalStateException|NumberFormatException|NullPointerException invalid) {
            findings.record(Status.INCONCLUSIVE,"MISSING_READBACK","环境实读证据缺失 "+trial.id()+" "+invalid.getMessage());
        }
    }
    private static void supportFixtures(Blueprint bp,Scenario spec,JsonObject trial,InputAudit.Findings findings) {
        var requested=array(bp.metadata(),"supportFaces");
        var observed=array(trial,"supportFixtures");
        if(requested.size()!=observed.size()) {
            findings.record(observed.size()>requested.size()?Status.ERROR:Status.INCONCLUSIVE,
                    "SUPPORT_FIXTURE","声明的外接支撑和现场记录条数不符");
            return;
        }
        if(requested.isEmpty())return;
        var installation=Installation.of(bp,spec);
        for(var item:requested) {
            var declaration=item.getAsJsonObject();
            var part=text(declaration,"part");
            var local=Json.GSON.fromJson(declaration.get("pos"),Pos.class);
            var exterior=local.add(Pos.dir(text(declaration,"face")));
            var world=installation.world(part,exterior);
            var match=new ArrayList<JsonObject>();
            for(var entry:observed)if(is(entry.getAsJsonObject(),"declaration",item))match.add(entry.getAsJsonObject());
            if(match.size()!=1 || is(match.getFirst(),"status","UNLOADED")) {
                findings.record(Status.INCONCLUSIVE,"SUPPORT_FIXTURE","缺少支撑面复测 "+world);
                continue;
            }
            var row=match.getFirst();
            if(!is(row,"world",world) || !is(row,"dimension",installation.dimension(part))
                    || !is(row,"contactWorld",installation.world(part,local)) || !row.has("canSurviveAfter")
                    || !(is(row,"temporary",true) && is(row,"status","RESTORED")
                    && is(row,"before",row.get("after")) && text(row,"installed").contains("minecraft:stone")
                    || is(row,"temporary",false) && is(row,"status","RETAINED") && is(row,"before",row.get("installed"))))
                findings.record(Status.ERROR,"SUPPORT_FIXTURE","外接支撑安装或撤除读回不符 "+world);
        }
    }
    private static void actors(Scenario spec,Scenario.Trial trial,JsonObject actual,JsonObject raw,List<Action> issued,
                               long t0,InputAudit.Findings findings) {
        var requests=new ArrayList<Action>();
        var players=rows(raw,"players",trial.id());
        var names=new LinkedHashSet<String>();
        for(var key:Scenario.playerKeys(spec.conditions())) {
            String name=key.substring("player.".length());
            names.add(name);
            var config=spec.conditions().getAsJsonObject(key);
            var attached=players.stream().filter(r->is(r,"action","attach") && is(r,"name",name)).toList();
            var detached=players.stream().filter(r->is(r,"action","detach") && is(r,"name",name)).toList();
            if(attached.size()!=1 || detached.size()!=1)
                findings.record(Status.INCONCLUSIVE,"MISSING_READBACK","玩家加入或离开记录不完整 "+name);
            else {
                var row=attached.getFirst();
                if(!position(config,row) || !is(row,"mode",config.get("mode")) || !inventory(config,row)
                        || !is(row,"nativeTime",t0-trial.warmup()) || !is(detached.getFirst(),"uuid",row.get("uuid")))
                    findings.record(Status.ERROR,"PLAYER_READBACK","玩家绑定与环境声明不一致 "+name);
            }
            for(var step:array(config,"actions")) {
                var action=Json.GSON.fromJson(step,Action.class);
                if(action.gt()<=trial.duration())requests.add(action);
            }
        }
        for(var action:issued)if(action.kind().equals("chunk") || action.kind().equals("take"))requests.add(action);
        requests.sort(Comparator.comparingInt(Action::gt));
        var events=new ArrayList<JsonObject>();
        for(var e:array(actual,"events")) {
            var row=e.getAsJsonObject();
            if(is(row,"kind","player") || is(row,"kind","chunk") || is(row,"kind","take"))events.add(row);
        }
        var chunks=rows(raw,"chunkCommands",trial.id());
        var readbacks=players.stream().filter(r->r.has("request")).toList();
        var takes=array(actual,"slotRequests");
        int player=0,chunk=0,take=0;
        if(events.size()!=requests.size() || chunks.size()+readbacks.size()+takes.size()!=requests.size())
            findings.record(Status.INCONCLUSIVE,"MISSING_READBACK",trial.id()+" 玩家和区块请求、事件、实读数量不符");
        for(int i=0;i<requests.size() && i<events.size();i++) {
            var action=requests.get(i);
            boolean control=action.kind().equals("chunk");
            boolean slot=action.kind().equals("take");
            var event=events.get(i);
            if(control?chunk>=chunks.size():slot?take>=takes.size():player>=readbacks.size()) {
                findings.record(Status.INCONCLUSIVE,"MISSING_READBACK",trial.id()+" 缺少 "+action.kind()+" 实读");
                continue;
            }
            var row=control?chunks.get(chunk++):slot?takes.get(take++).getAsJsonObject():readbacks.get(player++);
            var data=action.data();
            long start=t0+action.gt();
            boolean confirmed=is(event,"kind",control?"chunk":slot?"take":"player") && is(event,"phase","action")
                    && is(event,"gt",action.gt()) && is(event,"nativeTime",start) && is(event,"data",data)
                    && is(row,"gt",action.gt()) && is(row,"nativeTime",start) && is(row,"request",data)
                    && is(row,"accepted",true) && (!row.has("requestSeq") || is(row,"requestSeq",event.get("seq")))
                    && (!row.has("actionSeq") || is(row,"actionSeq",event.get("actionSeq")));
            if(slot) {
                confirmed &= is(row,"name",action.port()) && is(event,"world",data.get("pos"))
                        && is(row,"requestSeq",event.get("seq")) && is(row,"actionSeq",event.get("actionSeq"))
                        && is(row,"dimension",event.get("dimension")) && (!data.has("dimension") || is(row,"dimension",data.get("dimension")))
                        && (action.port().isEmpty()?is(row,"recipient","fixture")
                        :is(row,"recipient","player") && is(event,"player",action.port())
                        && players.stream().anyMatch(p->is(p,"action","attach") && is(p,"name",action.port()) && is(p,"uuid",row.get("uuid"))))
                        && transfer(row,data.get("slot").getAsInt());
            } else if(control) {
                confirmed &= is(row,"forced",data.get("loaded")) && is(row,"dimension",event.get("dimension"))
                        && (!data.has("dimension") || is(row,"dimension",data.get("dimension")));
                if(row.has("effectiveGt")) {
                    int at=row.get("effectiveGt").getAsInt();
                    confirmed &= at>=action.gt() && is(row,"effectiveNativeTime",t0+at) && is(row,"effectiveLoaded",data.get("loaded"));
                }
                for(String key:List.of("blockTicking","entityTicking"))if(row.has(key+"Gt")) {
                    int at=row.get(key+"Gt").getAsInt();
                    confirmed &= at>=action.gt() && is(row,key,data.get("loaded"));
                    if(row.has(key+"NativeTime"))confirmed &= is(row,key+"NativeTime",t0+at);
                }
            } else {
                confirmed &= is(row,"action",action.kind()) && is(row,"name",action.port()) && is(event,"player",action.port())
                        && is(row,"requestedNativeTime",start) && is(row,"effectiveGt",action.gt()) && is(row,"effectiveNativeTime",start)
                        && switch(action.kind()) {
                    case "move" -> position(data,row);
                    case "mode" -> is(row,"mode",data.get("mode"));
                    case "inventory" -> inventory(data,row);
                    case "use" -> is(row,"pos",data.get("pos")) && is(row,"face",data.get("face"))
                            && (!row.has("selectedSlot") || !data.has("slot") || is(row,"selectedSlot",data.get("slot")))
                            && is(row,"consumed",true) && row.has("before") && row.has("after");
                    default -> false;
                };
            }
            if(!confirmed)findings.record(Status.ERROR,control?"CHUNK_READBACK":slot?"TAKE_READBACK":"PLAYER_READBACK",
                    trial.id()+" "+action.kind()+" @ "+action.gt()+"gt 请求或实读不符");
        }
        if(players.stream().anyMatch(r->!names.contains(text(r,"name"))))
            findings.record(Status.ERROR,"PLAYER_READBACK",trial.id()+" 存在未声明的夹具玩家");
    }

    private static Map<JsonObject,Integer> inventoryCounts(JsonArray inventory) {
        var totals=new HashMap<JsonObject,Integer>();
        for(var element:inventory) {
            var item=element.getAsJsonObject().deepCopy();
            item.remove("slot");
            int count=item.remove("count").getAsInt();
            totals.merge(item,count,Integer::sum);
        }
        return totals;
    }
    private static boolean transfer(JsonObject row,int slot) {
        for(var key:List.of("before","after","recipientBefore","recipientAfter"))
            if(!row.has(key) || !row.get(key).isJsonArray())return false;
        var before=array(row,"before").deepCopy();
        int index=-1;
        for(int i=0;i<before.size();i++)if(is(before.get(i).getAsJsonObject(),"slot",slot))index=i;
        if(!is(row,"outcome","TRANSFERRED")) {
            return (is(row,"outcome","EMPTY") && index<0 || is(row,"recipient","player") &&
                    (is(row,"outcome","FULL") && index>=0 || is(row,"outcome","UNREACHABLE")))
                    && !row.has("item") && before.equals(row.get("after")) && row.get("recipientBefore").equals(row.get("recipientAfter"));
        }
        if(index<0 || !row.has("item"))return false;
        var selected=before.get(index).getAsJsonObject();
        var unit=selected.deepCopy();
        unit.remove("slot");
        unit.addProperty("count",1);
        if(!unit.equals(row.get("item")))return false;
        int remaining=selected.get("count").getAsInt()-1;
        if(remaining==0)before.remove(index);
        else selected.addProperty("count",remaining);
        if(!before.equals(row.get("after")))return false;
        var expected=inventoryCounts(array(row,"recipientBefore"));
        unit.remove("count");
        expected.merge(unit,1,Integer::sum);
        return expected.equals(inventoryCounts(array(row,"recipientAfter")));
    }
    static void connections(Blueprint bp,Scenario spec,JsonObject raw,JsonArray obligations) {
        for(var entry:obligations) {
            var rule=entry.getAsJsonObject();
            if(!is(rule,"operation","connection") || !is(rule,"connector","PortalLink"))continue;
            var proof=new JsonArray();
            var failures=new JsonArray();
            String from=text(rule,"sourcePath"),to=text(rule,"destinationPath");
            for(var trial:spec.trials()) {
                var actual=array(raw,"trials").asList().stream().map(JsonElement::getAsJsonObject)
                        .filter(row->is(row,"id",trial.id())).findFirst().orElse(null);
                if(actual==null || !actual.has("nativeT0")) {
                    failures.add(Json.obj("trial",trial.id(),"status","INCONCLUSIVE","code","MISSING_TICK_USAGE"));
                    continue;
                }
                try {
                    portals(bp,spec,trial,raw,actual.get("nativeT0").getAsLong(),(status,code,message)->
                            failures.add(Json.obj("trial",trial.id(),"status",status.name(),"code",code,"message",message)),rule);
                    var times=new HashMap<String,Integer>();
                    for(var row:rows(raw,"portalLinks",trial.id())) {
                        if(!is(row,"from",from) || !is(row,"to",to))continue;
                        var id=text(row,"uuid");
                        int at=row.get("gt").getAsInt();
                        if(is(row,"event","entered"))times.put(id,at);
                        if(!is(row,"event","arrived") || !times.containsKey(id))continue;
                        int entered=times.remove(id),delay=at-entered;
                        var protocol=rule.getAsJsonObject("protocol");
                        if(protocol!=null && (protocol.has("latestGt") && delay>protocol.get("latestGt").getAsInt()
                                || protocol.has("earliestGt") && delay<protocol.get("earliestGt").getAsInt()))
                            failures.add(Json.obj("trial",trial.id(),"status","FAIL","code","PORTAL_WINDOW","elapsedGt",delay));
                        if(is(row,"insideDestination",false))continue;
                        proof.add(Json.obj("trial",trial.id(),"uuid",id,"enteredGt",entered,"arrivedGt",at,
                                "elapsedGt",delay,"receiver",to,"dimension",row.get("dimension"),"world",row.get("world")));
                    }
                } catch(IllegalStateException|NumberFormatException|NullPointerException missing) {
                    failures.add(Json.obj("trial",trial.id(),"status","INCONCLUSIVE","code","MISSING_READBACK"));
                }
            }
            Status status=proof.isEmpty()?Status.INCONCLUSIVE:Status.PASS;
            for(var fail:failures)status=status.merge(Status.valueOf(text(fail.getAsJsonObject(),"status")));
            rule.addProperty("status",status.name());
            rule.addProperty("basis","observations.json#portalLinks");
            rule.add("receiverProof",proof);
            if(!failures.isEmpty())rule.add("diagnostics",failures);
        }
    }
    private static boolean ticking(JsonObject raw,String trial,JsonObject event) {
        var world=Json.GSON.fromJson(event.get("world"),Pos.class);
        int gt=event.get("gt").getAsInt();
        boolean witnessed=false;
        for(var row:rows(raw,"chunkActivity",trial)) {
            if(!is(row,"dimension",event.get("dimension")) || !row.has("gt"))continue;
            int when=row.get("gt").getAsInt();
            if(when>gt || when==gt && is(row,"phase","post"))continue;
            for(var item:array(row,"chunks")) {
                var chunk=item.getAsJsonObject();
                if(is(chunk,"x",world.x()>>4) && is(chunk,"z",world.z()>>4))
                    witnessed=is(chunk,"loaded",true) && is(chunk,"entityTicking",true);
            }
        }
        return witnessed;
    }

    private static void portals(Blueprint bp,Scenario spec,Scenario.Trial trial,JsonObject raw,long t0,InputAudit.Findings findings,
                                JsonObject only) {
        var links=rows(raw,"portalLinks",trial.id());
        var passages=rows(raw,"transfers",trial.id());
        var injections=rows(raw,"injections",trial.id());
        var install=Installation.of(bp,spec);
        for(var value:array(bp.metadata(),"connections")) {
            var connection=value.getAsJsonObject();
            if(!is(connection,"using","PortalLink"))continue;
            var from=text(connection,"from");
            var to=text(connection,"to");
            if(only!=null && (!is(only,"sourcePath",from) || !is(only,"destinationPath",to)))continue;
            String channel=trial.id()+" "+from+" -> "+to;
            var frames=links.stream().filter(r->is(r,"event","installed") && is(r,"connection",connection)).toList();
            if(frames.size()!=1) {
                findings.record(Status.INCONCLUSIVE,"MISSING_READBACK","缺少编译的双端门框 "+channel);
                continue;
            }
            var source=frames.getFirst().getAsJsonObject("from");
            var target=frames.getFirst().getAsJsonObject("to");
            if(!frame(bp,install,source,from,text(connection,"part")) || !frame(bp,install,target,to,text(connection,"toPart"))
                    || is(source,"dimension",target.get("dimension"))) {
                findings.record(Status.ERROR,"PORTAL_FRAME","实体门端点、挂载或维度不一致 "+channel);
                continue;
            }
            var attempts=links.stream().filter(r->is(r,"from",from) && is(r,"to",to)).toList();
            for(var injection:injections)if(injection.has("uuid") && is(injection,"dimension",source.get("dimension"))
                    && array(source,"inside").contains(injection.get("world"))
                    && attempts.stream().noneMatch(r->is(r,"uuid",injection.get("uuid")) && is(r,"event","pairing")))
                findings.record(Status.INCONCLUSIVE,"MISSING_READBACK","缺少实体配对查询 "+channel);
            var pending=new LinkedHashMap<String,JsonObject>();
            for(var event:attempts) {
                String id=text(event,"uuid");
                int gt=event.get("gt").getAsInt();
                if(!is(event,"nativeTime",t0+gt))findings.record(Status.ERROR,"PORTAL_READBACK","时基不符 "+channel);
                var step=pending.get(id);
                switch(text(event,"event")) {
                    case "pairing" -> {
                        if(!is(event,"bothFramesActive",true) || !event.has("selectedPortal"))
                            findings.record(Status.INCONCLUSIVE,"MISSING_READBACK","未查到两端活动门 "+channel);
                        else if(!array(target,"inside").contains(event.get("selectedPortal")))
                            findings.record(Status.FAIL,"PORTAL_PAIRING","原生寻门选中其他门 "+channel+
                                    "，目标 "+target.get("contact")+"，实际选中 "+event.get("selectedPortal"));
                        pending.put(id,event);
                    }
                    case "entered","left","arrived" -> {
                        if(step==null) {
                            findings.record(Status.INCONCLUSIVE,"MISSING_READBACK","无法对应实体 "+channel+" "+id);
                            continue;
                        }
                        String kind=text(event,"event");
                        boolean arrival=kind.equals("arrived");
                        var gate=arrival?target:source;
                        if((arrival || kind.equals("entered")) && !ticking(raw,trial.id(),event))
                            findings.record(Status.INCONCLUSIVE,"MISSING_READBACK","缺少两端区块实体推进证据 "+channel+" "+id);
                        String prior=switch(kind) { case "entered" -> "pairing"; case "left" -> "entered"; default -> "left"; };
                        if(!is(step,"event",prior))findings.record(Status.INCONCLUSIVE,"MISSING_READBACK","跨维顺序缺失 "+channel);
                        if(step.get("gt").getAsInt()>gt || !is(event,"dimension",gate.get("dimension"))
                                || !Objects.equals(step.get("entityType"),event.get("entityType"))
                                || !Objects.equals(step.get("item"),event.get("item")) || !Objects.equals(step.get("count"),event.get("count"))
                                || kind.equals("entered") && !array(source,"inside").contains(event.get("portalCell"))
                                || kind.equals("left") && !is(event,"reason","CHANGED_DIMENSION")
                                || arrival && !is(event,"sourceAbsent",true))
                            findings.record(Status.ERROR,"PORTAL_READBACK","实体来源、数量或目标门不一致 "+channel+" "+id);
                        if(arrival) {
                            boolean inside=array(target,"inside").contains(event.get("world"));
                            if(event.has("insideDestination") && !is(event,"insideDestination",inside))
                                findings.record(Status.ERROR,"PORTAL_READBACK","到达标志与实际位置不同 "+channel+" "+id);
                            if(passages.stream().noneMatch(r->is(r,"gt",gt) && is(r,"uuid",id)
                                    && is(r.getAsJsonObject("before"),"dimension",source.get("dimension"))
                                    && is(r.getAsJsonObject("before"),"uuid",id)
                                    && is(r.getAsJsonObject("after"),"dimension",target.get("dimension"))
                                    && is(r.getAsJsonObject("after"),"uuid",id)
                                    && is(r.getAsJsonObject("after"),"world",event.get("world"))))
                                findings.record(Status.INCONCLUSIVE,"MISSING_READBACK","跨维相邻边界未记录 "+channel+" "+id);
                            else if(!inside)
                                findings.record(Status.FAIL,"PORTAL_DESTINATION","同一实体抵达目标门外 "+channel+" "+id+
                                        "，实际位置 "+event.get("world"));
                            pending.remove(id);
                        } else pending.put(id,event);
                    }
                }
            }
            if(!pending.isEmpty())findings.record(Status.INCONCLUSIVE,"MISSING_READBACK","缺少目标门到达证明 "+channel+" "+pending.keySet());
        }
    }
    private static boolean frame(Blueprint bp,Installation install,JsonObject gate,String name,String part) {
        if(!is(gate,"name",name) || !is(gate,"part",part) || !is(gate,"dimension",install.dimension(part))
                || !array(gate,"inside").contains(gate.get("contact")) || array(gate,"frame").isEmpty())return false;
        var material=new HashSet<Pos>();
        for(var cell:bp.cells())if(cell.part().equals(part) && cell.block().equals("minecraft:obsidian"))material.add(install.world(part,cell.pos()));
        for(var p:array(gate,"frame"))if(!material.contains(Json.GSON.fromJson(p,Pos.class)))return false;
        var trace=bp.metadata().getAsJsonObject("traceData");
        if(trace!=null)for(var item:array(trace,"ports")) {
            var port=item.getAsJsonObject();
            if(is(port,"name",name) && is(port,"part",part))
                return is(gate,"contact",install.world(part,Json.GSON.fromJson(port.get("pos"),Pos.class)));
        }
        return bp.ports().stream().anyMatch(p->p.name().equals(name) && p.part().equals(part) && is(gate,"contact",install.world(part,p.pos())));
    }
}
