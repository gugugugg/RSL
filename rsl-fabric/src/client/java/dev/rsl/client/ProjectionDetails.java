package dev.rsl.client;

import com.google.gson.JsonObject;
import dev.rsl.core.*;
import dev.rsl.space.Transform;

final class ProjectionDetails {
    private ProjectionDetails() {}
    static String dependency(Blueprint.Cell c) { return c.state().isEmpty()?c.block():c.block()+" "+c.state(); }
    static boolean resolved(Blueprint.Cell c) { return !RslClient.missing.contains(dependency(c)); }
    static boolean inside(String owner,String root) {
        return root==null || root.isBlank() || owner!=null && (owner.equals(root) || owner.startsWith(root+".") || owner.startsWith(root+"["));
    }
    private static JsonObject named() {
        return dev.rsl.build.BuildPlan.anchors(RslClient.blueprint,RslClient.part.id());
    }
    static Pos anchor(String name) {
        if(name.isEmpty()) return RslClient.part.anchor();
        var named=named();
        if(!named.has(name)) throw new IllegalArgumentException("未知锚点 "+name+"。可选 "+named.keySet());
        return Json.GSON.fromJson(named.get(name),Pos.class);
    }
    static void overview() {
        var bp=RslClient.blueprint;
        var meta=bp.metadata();
        var dependencies=meta.get("dependencies");
        if(dependencies==null && meta.has("lock")) {
            var lock=meta.getAsJsonObject("lock");
            if(lock.has("packages")) dependencies=Json.GSON.toJsonTree(lock.getAsJsonObject("packages").keySet());
        }
        RslClient.say("锚点 "+named().keySet()+" / 依赖 "+(dependencies==null?"未记录":dependencies)
                +" / 关联测试 "+(meta.has("tests")?meta.get("tests"):"未记录"));
        RslClient.say("初始实体 "+bp.entities().size()+" / 方块实体 "+bp.blockEntities().size()
                +" / 分区 "+bp.parts().stream().map(Blueprint.Part::id).toList());
        var registry=dev.rsl.build.BuildPlan.registry(bp);
        RslClient.say("维度 "+registry.dimensions()+" / 实体类型 "+registry.entities()+" / 初装物品 "+registry.items());
        if(!RslClient.missing.isEmpty()) RslClient.say("只能查看轮廓，缺少 "+RslClient.missing);
    }
    static Pos local(Blueprint.Cell cell) {
        var rows=RslClient.blueprint.metadata().getAsJsonArray("instancePlacements");
        int length=-1;
        var local=cell.pos();
        if (rows!=null) for(var row:rows) {
            var r=row.getAsJsonObject();
            var pose=r.has("worldTransform")?r.get("worldTransform"):r.get("transform");
            if (!r.has("instance") || pose==null || r.has("part") && !cell.part().equals(r.get("part").getAsString())) continue;
            String id=r.get("instance").getAsString();
            if(id.length()<=length || !inside(cell.owner(),id)) continue;
            local=Json.GSON.fromJson(pose,Transform.class).inverse().at(cell.pos());
            length=id.length();
        }
        return local;
    }
    static String selection(Blueprint.Cell c) {
        var p=RslClient.worldPos(c);
        var row=BuildGuide.site(c.part(),p);
        var expected=row!=null && row.has("state")?row.get("state"):RslClient.states.get(c);
        return "实例 "+c.owner()+" / 实例局部 "+local(c).key()+" / 预期 "+(expected==null?c.block():expected)
                +" / 现场 "+(row==null?"未知，执行 /rsl refresh":row.get("actual")+" "+row.get("difference"));
    }
}
