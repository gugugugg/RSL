package dev.rsl.client;

import com.google.gson.*;
import dev.rsl.core.Pos;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.gizmos.GizmoStyle;
import net.minecraft.world.phys.AABB;

/** Displays the next server-provided build step for the active candidate and placement. */
final class BuildGuide {
    private record Hint(String candidate, String placement, int revision, int step, String part,
                        Pos world, Pos stand, String block, String face, String item, String difference,
                        String orientation,String interactions,String kind) {}
    private static Hint hint;
    private record SiteKey(String part,Pos pos) {}
    private static final java.util.Map<SiteKey,JsonObject> differences=new java.util.HashMap<>();
    private static String diffCandidate="";
    private static int conflictIndex=-1;
    private static String diffPlacement="";
    private static int diffRevision=-1;
    private static String deployment="";
    private static int pageRequest;
    private static boolean polling;
    private static boolean interacting;
    static JsonObject site(String part,Pos pos) { return differences.get(new SiteKey(part,pos)); }
    static String deployment() { return deployment; }
    static void clearDiff() {
        differences.clear(); diffCandidate=""; diffPlacement=""; diffRevision=-1; conflictIndex=-1;
        deployment=""; pageRequest=0; polling=false; hint=null;
    }
    static void changedDimension() {
        String active=deployment;
        clearDiff();
        if (!active.isEmpty()) {
            deployment=active;
            refresh();
        }
    }
    static int refresh() {
        if(deployment.isEmpty()) { RslClient.say("请先锁定所有分区并执行 /rsl deploy，或用 /rslbuild status <部署号> 关联现场"); return 0; }
        pageRequest=1; polling=true; return 1;
    }
    static void tick(net.minecraft.client.Minecraft mc) {
        if(mc.getConnection()==null || deployment.isEmpty()) return;
        boolean using=mc.options.keyUse.isDown() || mc.options.keyAttack.isDown();
        if(interacting && !using && (hint!=null || RslClient.differencesOnly)) {
            mc.getConnection().sendCommand("rslbuild status "+deployment);
        }
        interacting=using;
        if(pageRequest>0) {
            mc.getConnection().sendCommand("rslbuild diff "+deployment+" "+pageRequest);
            pageRequest=0;
        }
    }
    static String testDifference(String part,Pos p) { var row=differences.get(new SiteKey(part,p)); return row==null?"":str(row,"difference"); }
    static boolean hasDiff() { return RslClient.blueprint!=null && !differences.isEmpty() && diffCandidate.equals(RslClient.blueprint.candidateId()); }
    static int color(String part,Pos p) {
        if(RslClient.blueprint==null || !diffCandidate.equals(RslClient.blueprint.candidateId())) return 0xff38d8ff;
        JsonObject row=differences.get(new SiteKey(part,p));
        return switch(row==null?"":str(row,"difference")) {
            case "MISSING" -> 0xff55e57b;
            case "MATCH" -> 0xff91aaa4;
            case "STATE", "STATE_DIFFERENT" -> 0xffffc24a;
            case "OCCUPIED" -> 0xffff5959;
            case "UNKNOWN" -> 0xffba98e3;
            default -> 0xff38d8ff;
        };
    }
    private BuildGuide() {}
    static void register() {
        ClientReceiveMessageEvents.MODIFY_GAME.register((message,overlay)->{
            var text=message.getString();
            if (!text.startsWith("[RSL] {")) return message;
            accept(text);
            try {
                var answer=JsonParser.parseString(text.substring(6)).getAsJsonObject();
                var summary=describe(answer);
                return summary==null?message:net.minecraft.network.chat.Component.literal("[RSL] "+summary);
            } catch(RuntimeException ignored) { return message; }
        });
    }
    private static String describe(JsonObject o) {
        String status=str(o,"status"), id=str(o,"placementId");
        if(status.equals("MATERIALS") || status.equals("CHANGES")) {
            boolean stock=status.equals("MATERIALS");
            var out=new StringBuilder(stock?"材料与迁移":"逐步变更").append(" · 第 ").append(o.get("page"))
                    .append(" / ").append(o.get("pages")).append(" 页 · 共 ").append(o.get("total")).append(" 项");
            for(var item:o.getAsJsonArray("entries")) {
                var entry=item.getAsJsonObject();
                var row=entry.getAsJsonObject("row");
                out.append("\n");
                switch(str(entry,"section")) {
                    case "materials" -> {
                        var line=row.getAsJsonObject("line");
                        out.append(str(line,"part")).append(" ").append(str(line,"use")).append(" ").append(str(line,"id"))
                                .append(" · 需 ").append(row.get("needed")).append(" · 可用 ").append(row.get("inStock"))
                                .append(" · 缺 ").append(row.get("shortage"));
                        if(line.has("components"))out.append(" ").append(line.get("components"));
                    }
                    case "migrations" -> out.append(str(row,"from")).append(" #").append(row.get("slot")).append(" ")
                            .append(str(row,"reason")).append(" ").append(str(row,"item")).append(" × ").append(row.get("count"))
                            .append(" → ").append(str(row,"destination"));
                    case "recipe" -> out.append(str(row,"item")).append(" · 用余料 ").append(row.get("usedSpare"))
                            .append(" · 批次 ").append(row.get("batches")).append(" × ").append(row.get("perBatch"))
                            .append(" · 消耗 ").append(row.get("ingredients")).append(" · 返还 ").append(row.get("returns"));
                    case "required","spare","returns" -> out.append(switch(str(entry,"section")) {
                                case "required" -> "原料 "; case "spare" -> "余料 "; default -> "返还 ";
                            }).append(str(row,"id")).append(" × ").append(row.get("count"));
                    case "changes" -> {
                        out.append("#").append(row.get("step")).append(" ").append(str(row,"part")).append(" ")
                                .append(pos(row.getAsJsonObject("world")).key()).append(" ").append(str(row,"operation"))
                                .append(" · ").append(row.get("before")).append(" → ").append(row.get("after"));
                        if(row.has("dependsOn"))out.append(" · 前序 ").append(row.get("dependsOn"));
                    }
                    case "issues" -> out.append("冲突 ").append(row);
                    case "initialLoad" -> out.append("初装 #").append(row.get("step")).append(" ").append(str(row,"difference"))
                            .append(" · 缺 ").append(row.get("missing")).append(" · ").append(row.get("expected"));
                    case "entities" -> out.append("实体 #").append(row.get("step")).append(" ").append(str(row,"difference"))
                            .append(" · 实际 ").append(row.get("actual")).append(" · 目标 ").append(row.get("expected"));
                }
            }
            int next=o.get("page").getAsInt()+1;
            if(next<=o.get("pages").getAsInt()) out.append("\n/rslbuild ").append(stock?"materials ":"changes ")
                    .append(id).append(" ").append(next);
            return out.toString();
        }
        if (status.equals("DIFF")) return "差异第 "+str(o,"page")+" / "+str(o,"pages")+" 页 · /rsl conflict 定位冲突";
        if (status.equals("OUTLINE")) return "依赖不全，仅显示轮廓 "+o.get("missing");
        if (o.has("error") && !id.isEmpty()) return status+" · "+str(o,"error")+" · "+id;
        if (!o.has("counts") || !o.has("delivery")) return null;
        var delivery=o.getAsJsonObject("delivery");
        int match=o.getAsJsonObject("counts").has("MATCH")?o.getAsJsonObject("counts").get("MATCH").getAsInt():0;
        int remaining=o.has("diffCount")?o.get("diffCount").getAsInt():0;
        String header=status.equals("PREVIEW")?"预览":"部署 "+id+" · 修订 "+str(o,"planRevision");
        var message=new StringBuilder(header).append("\n").append(status).append(" · 匹配 ").append(match)
                .append(" · 差异 ").append(remaining).append(" · 初装 ").append(str(delivery,"initialLoad"))
                .append("\n启动 ").append(str(delivery,"startup")).append(" · 功能 ").append(str(delivery,"function"));
        if (delivery.has("priorProfileReadings"))
            message.append("\n旧档案的 ").append(delivery.getAsJsonArray("priorProfileReadings").size())
                    .append(" 项观测已单独保存，请在当前档案重新测量。");
        if (o.has("deploymentCompatibility")) {
            var compatibility=o.getAsJsonObject("deploymentCompatibility");
            if (compatibility.has("compatible") && !compatibility.get("compatible").getAsBoolean())
                message.append("\n施工需复核 · ").append(str(compatibility,"status"))
                        .append(" · ").append(compatibility.get("conflicts")).append(" ").append(compatibility.get("missing"));
        }
        if(o.has("reconciliation")) {
            var rec=o.getAsJsonObject("reconciliation");
            String operation=switch(str(rec,"state")) {
                case "PLACED_ONLY" -> "debit";
                case "DEBITED_ONLY" -> "place";
                case "COMPLETE","NOT_EXECUTED" -> "confirm";
                default -> "";
            };
            message.append("\n未决步骤 ").append(rec.get("step")).append(" · ").append(str(rec,"state"))
                    .append("\n现场 ").append(rec.get("siteNow")).append(" · 物料 ").append(rec.get("stockNow"));
            if(!operation.isEmpty()) message.append("\n核实后 /rslbuild settle ").append(id).append(" ")
                    .append(str(o,"planRevision")).append(" ").append(str(rec,"sequence")).append(" ").append(operation);
        }
        if(o.has("next")) {
            var n=o.getAsJsonObject("next");
            message.append("\n下一步 ").append(n.get("step")).append(" · ").append(str(n,"part")).append(" ")
                    .append(pos(n.getAsJsonObject("world")).key()).append(" · ").append(str(n,"block")).append(" ").append(str(n,"difference"));
            if ("BIND_REQUIRED".equals(str(n,"difference"))) {
                message.append("\n/rslbuild inspect ").append(id).append(" ").append(n.get("step"))
                        .append(" 查看候选实体，交由部署所有者 bind");
            } else if (!"UNKNOWN".equals(str(n,"difference"))) {
                if(n.has("stand")&&n.get("stand").isJsonObject())
                    message.append("\n站位 ").append(pos(n.getAsJsonObject("stand")).key());
                if(!str(n,"item").isBlank())message.append(" · 手持 ").append(str(n,"item"));
                if(!str(n,"orientation").isBlank())message.append(" · 朝向 ").append(str(n,"orientation"));
                message.append(" · ").append(str(n,"face")).append(" 面 · ").append(str(n,"interactions")).append(" 次");
            }
        }
        if(o.has("issues") && !o.getAsJsonArray("issues").isEmpty()) message.append("\n现场冲突 ").append(o.getAsJsonArray("issues").get(0));
        if(o.has("migrations")) message.append("\n待迁移 ").append(o.get("migrations"));
        if(o.has("rehearsalStatus")) message.append("\n副本演练 ").append(o.get("rehearsalStatus"));
        if(o.has("materials")) for(var value:o.getAsJsonArray("materials")) {
            var row=value.getAsJsonObject();
            if(row.get("shortage").getAsInt()>0) message.append("\n").append(str(row.getAsJsonObject("line"),"use")).append(" ")
                    .append(str(row.getAsJsonObject("line"),"id")).append(" · 尚缺 ").append(row.get("shortage"));
        }
        if (!status.equals("PREVIEW") && !id.isEmpty() && (remaining>0 || o.has("migrations")))
            message.append("\n/rslbuild materials ").append(id).append(" 1")
                    .append("\n/rslbuild changes ").append(id).append(" 1");
        if(o.has("links")) message.append("\n跨维配对 ").append(str(o.getAsJsonObject("links"),"pairing"))
                .append(" · 转移 ").append(str(o.getAsJsonObject("links"),"transfer"));
        return message.toString();
    }
    static void accept(String text) {
        if(!text.startsWith("[RSL] {")) return;
        try {
            JsonObject o=JsonParser.parseString(text.substring(6)).getAsJsonObject();
            if (polling && "FORBIDDEN".equals(str(o,"status"))) clearDiff();
            if(!o.has("placementId") || !o.has("candidateId") || !o.has("planRevision")) return;
            if(RslClient.blueprint!=null && RslClient.part!=null && str(o,"candidateId").equals(RslClient.blueprint.candidateId()) && o.has("mounts")) {
                if(RslClient.applyServerMounts(o.getAsJsonObject("mounts"))) RslClient.say("已同步建设计划中的分区落点、方向和镜像；/rsl parts all 可查看当前维度的已部署分区");
            }
            if(!diffPlacement.isEmpty() && str(o,"placementId").equals(diffPlacement) && o.get("planRevision").getAsInt()!=diffRevision) clearDiff();
            boolean same=RslClient.blueprint!=null && str(o,"candidateId").equals(RslClient.blueprint.candidateId());
            if(!same) return;
            if(!"PREVIEW".equals(str(o,"status")) && o.has("mounts") && !str(o,"placementId").isBlank()) {
                String id=java.util.UUID.fromString(str(o,"placementId")).toString();
                if(!deployment.isEmpty() && !deployment.equals(id)) clearDiff();
                deployment=id;
            }
            if("DIFF".equals(str(o,"status")) && o.has("cells")) {
                String placement=str(o,"placementId"); int revision=o.get("planRevision").getAsInt();
                if(!placement.equals(diffPlacement)||revision!=diffRevision || !str(o,"candidateId").equals(diffCandidate)) { differences.clear(); diffPlacement=placement; diffRevision=revision; diffCandidate=str(o,"candidateId"); conflictIndex=-1; }
                if(RslClient.blueprint!=null && str(o,"candidateId").equals(RslClient.blueprint.candidateId())) {
                    for(JsonElement entry:o.getAsJsonArray("cells")) { JsonObject row=entry.getAsJsonObject(); differences.put(new SiteKey(str(row,"part"),pos(row.getAsJsonObject("world"))),row.deepCopy()); }
                    if(polling && o.has("pages") && o.has("page")) {
                        int page=o.get("page").getAsInt();
                        if(page<o.get("pages").getAsInt()) pageRequest=page+1;
                        else polling=false;
                    }
                }
                return;
            }
            if(!deployment.isEmpty() && deployment.equals(str(o,"placementId")) && o.has("counts")
                    && (hasDiff() || RslClient.differencesOnly || str(o,"status").equals("PLANNED"))) refresh();
            if(!o.has("next") || o.get("next").isJsonNull()) { hint=null; return; }
            JsonObject n=o.getAsJsonObject("next");
            hint=new Hint(str(o,"candidateId"),str(o,"placementId"),o.get("planRevision").getAsInt(),n.get("step").getAsInt(),
                    str(n,"part"),pos(n.getAsJsonObject("world")),n.has("stand")&&n.get("stand").isJsonObject()?pos(n.getAsJsonObject("stand")):null,
                    str(n,"block"),str(n,"face"),str(n,"item"),str(n,"difference"),str(n,"orientation"),str(n,"interactions"),str(n,"kind"));
        } catch(RuntimeException failure) { hint=null; RslClient.say("建设提示无法对齐："+failure.getMessage()); }
    }
    private static String str(JsonObject o,String key) { return o.has(key)&&!o.get(key).isJsonNull()?o.get(key).getAsString():""; }
    private static Pos pos(JsonObject o) { return new Pos(o.get("x").getAsInt(),o.get("y").getAsInt(),o.get("z").getAsInt()); }
    private static boolean belongs(Hint h) {
        if (!RslClient.isMounted(h.part) || !RslClient.inCurrentDimension(h.part)) return false;
        if ("ENTITY".equals(h.kind) || "TEMP".equals(h.kind) || "REMOVE_TEMP".equals(h.kind))
            return h.placement.equals(deployment);
        return RslClient.blueprint.cells().stream().anyMatch(c->c.part().equals(h.part)&&RslClient.worldPos(c).equals(h.world));
    }
    static java.util.Optional<Pos> activeWorld() {
        Hint h=hint;
        if(h==null || RslClient.blueprint==null || RslClient.part==null || !h.candidate.equals(RslClient.blueprint.candidateId()) || !h.part.equals(RslClient.part.id())) return java.util.Optional.empty();
        return belongs(h)?java.util.Optional.of(h.world):java.util.Optional.empty();
    }
    static void nextConflict() {
        if(RslClient.blueprint==null || RslClient.part==null || !diffCandidate.equals(RslClient.blueprint.candidateId())) { RslClient.say("请先请求 /rslbuild diff <部署号> <页码>"); return; }
        var conflicts=differences.entrySet().stream().filter(e->java.util.Set.of("OCCUPIED","STATE","STATE_DIFFERENT","UNKNOWN").contains(str(e.getValue(),"difference")))
                .filter(e->RslClient.inCurrentDimension(e.getKey().part()) && (RslClient.showAllParts || e.getKey().part().equals(RslClient.part.id())))
                .sorted(java.util.Comparator.<java.util.Map.Entry<SiteKey,JsonObject>,String>comparing(e->e.getKey().part()).thenComparing(e->e.getKey().pos())).toList();
        if(conflicts.isEmpty()) { RslClient.say("已接收的差异页没有当前维度冲突"); return; }
        conflictIndex=(conflictIndex+1)%conflicts.size(); var row=conflicts.get(conflictIndex); Pos world=row.getKey().pos(); String part=row.getKey().part();
        if(!RslClient.isMounted(part)) { RslClient.say("差异分区尚未部署："+part); return; }
        var cell=RslClient.blueprint.cells().stream().filter(c->c.part().equals(part)&&RslClient.worldPos(c).equals(world)).findFirst();
        if(cell.isEmpty()) { RslClient.say("差异格不属于当前投影："+world.key()); return; }
        if(!part.equals(RslClient.part.id())) RslClient.activatePlacement(part);
        RslClient.sliceY=null; RslClient.isolatedOwner=null; RslClient.selected=cell.get(); RslClient.eventWorld=world;
        RslClient.say("差异 "+(conflictIndex+1)+"/"+conflicts.size()+"："+part+" / "+world.key()+" "+str(row.getValue(),"difference")+"，预期 "+str(row.getValue(),"block")+"，实际 "+row.getValue().get("actual"));
        if(row.getValue().has("source") && row.getValue().get("source").isJsonObject()) { var source=row.getValue().getAsJsonObject("source"); RslClient.say("来源 "+str(source,"file")+":"+str(source,"line")+":"+str(source,"column")+"  "+str(source,"path")); }
    }
    static void draw() {
        Hint h=hint;
        if(h==null || RslClient.blueprint==null || RslClient.part==null || !h.candidate.equals(RslClient.blueprint.candidateId()) || (!RslClient.showAllParts && !h.part.equals(RslClient.part.id()))) return;
        if(!belongs(h)) return;
        Pos p=h.world;
        Gizmos.cuboid(new AABB(p.x(),p.y(),p.z(),p.x()+1,p.y()+1,p.z()+1).inflate(.03),GizmoStyle.stroke(0xff4dff75,3));
        String direction=h.orientation.isEmpty()?"":" · 朝向 "+h.orientation;
        String item=h.item.isEmpty()?h.block:h.item;
        String action=switch(h.difference) {
            case "UNKNOWN" -> "现场未知";
            case "BIND_REQUIRED" -> "请检查实体并绑定 UUID";
            case "OCCUPIED" -> "受阻，请确认现场";
            case "SHORT","MIGRATE","SURPLUS" -> "核对容器";
            default -> h.face+" 面"+direction+" · "+h.interactions+" 次";
        };
        Gizmos.billboardTextOverBlock("步骤 "+h.step+" · "+item+" · "+action,new BlockPos(p.x(),p.y(),p.z()),0xff4dff75,0,1);
        if(h.stand!=null) {
            Pos s=h.stand;
            Gizmos.cuboid(new AABB(s.x(),s.y(),s.z(),s.x()+1,s.y()+.08,s.z()+1),GizmoStyle.stroke(0xff4dff75,2));
            Gizmos.billboardTextOverBlock("站位",new BlockPos(s.x(),s.y(),s.z()),0xff4dff75,0,1);
        }
    }
}
