package dev.rsl.client;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.rsl.core.Blueprint;
import dev.rsl.core.BlueprintIO;
import dev.rsl.core.Pos;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.gizmos.GizmoStyle;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import com.mojang.blaze3d.platform.InputConstants;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.*;

/** Read-only client-side blueprint projection; no blocks are placed in the world. */
public final class RslClient implements ClientModInitializer {
    static Blueprint blueprint;
    static Map<Blueprint.Cell, net.minecraft.world.level.block.state.BlockState> states = Map.of();
    static Blueprint.Part part;
    static Pos target = Pos.ZERO;
    static String up="+Y", forward="+Z", mirror=null;
    static dev.rsl.space.Transform transform=dev.rsl.space.Transform.IDENTITY;
    private record Placement(Pos anchor,dev.rsl.space.Transform transform,String up,String forward,String mirror) {}
    private static Map<String,Placement> placements=Map.of();
    static Set<String> missing=Set.of();
    static boolean differencesOnly;
    static boolean showAllParts;
    private static String lastDimension;
    private static final Set<String> lockedParts=new HashSet<>();
    static Blueprint.Cell selected;
    static Pos eventWorld;
    static Path input;
    static boolean visible = true;
    static Integer sliceY=null;
    static String isolatedOwner=null;
    private static final List<java.util.function.Consumer<Selection>> selectionListeners = new ArrayList<>();
    public record Selection(String candidateId, String part, Pos local, Pos world, String block, Map<String,String> state, String owner, Map<String,Blueprint.Source> sources) {}
    public static Optional<Blueprint> currentBlueprint() { return Optional.ofNullable(blueprint); }
    public static Optional<Selection> currentSelection() {
        if(selected==null || blueprint==null || part==null) return Optional.empty();
        return Optional.of(new Selection(blueprint.candidateId(),selected.part(),selected.pos(),worldPos(selected),selected.block(),selected.state(),selected.owner(),selected.sources()));
    }
    public static void onSelection(java.util.function.Consumer<Selection> listener) { selectionListeners.add(Objects.requireNonNull(listener)); }
    private static KeyMapping pickKey, cycleKey;

    @Override public void onInitializeClient() {
        ProjectionModels.register();
        BuildGuide.register();
        net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents.DISCONNECT.register((connection,mc)->{
            lastDimension=null;
            BuildGuide.clearDiff();
            selected=null;
            eventWorld=null;
        });
        pickKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.rsl_probe.select", InputConstants.KEY_K, KeyMapping.Category.MISC));
        cycleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.rsl_probe.next", InputConstants.KEY_O, KeyMapping.Category.MISC));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player == null || client.level == null) return;
            String dimension=client.level.dimension().identifier().toString();
            if(lastDimension!=null && !lastDimension.equals(dimension)) {
                BuildGuide.changedDimension();
                selected=null;
                eventWorld=null;
                if (part!=null && !inCurrentDimension(part.id()))
                    blueprint.parts().stream().filter(p->p.dimension().equals(dimension) && isMounted(p.id()))
                            .findFirst().ifPresent(p->activatePlacement(p.id()));
            }
            lastDimension=dimension;
            BuildGuide.tick(client);
            while (pickKey.consumeClick()) selectFromView(client);
            while (cycleKey.consumeClick()) cycle(client);
            if (visible && ((blueprint != null && part != null) || eventWorld != null)) {
                try (var ignored = client.collectPerTickGizmos()) { draw(); }
            }
        });
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registry) -> dispatcher.register(literal("rsl")
            .executes(c -> { say("/rsl list、load <文件>、aim [锚点名]、origin <x> <y> <z>、nudge <dx> <dy> <dz>、part <名称>、parts <all|one>、lock、deploy <assist|survival|creative>、differences、refresh、conflict、select、show、hide、info、slice、isolate、orient <上> <前> <X/Y/Z/none>。K 选格，O 下一个候选"); return 1; })
            .then(literal("aim").executes(c -> aim(c.getSource().getClient(),""))
                .then(argument("anchor",StringArgumentType.word()).executes(c -> aim(c.getSource().getClient(),StringArgumentType.getString(c,"anchor")))))
            .then(literal("deploy").then(argument("mode",StringArgumentType.word()).executes(c -> deploy(StringArgumentType.getString(c,"mode")))))
            .then(literal("differences").executes(c -> {
                differencesOnly=!differencesOnly;
                if(differencesOnly) BuildGuide.refresh();
                say(differencesOnly?"只显示差异与未知格":"显示全部投影格"); return 1;
            }))
            .then(literal("refresh").executes(c -> BuildGuide.refresh()))
            .then(literal("list").executes(c -> { list(c.getSource().getClient()); return 1; }))
            .then(literal("load").then(argument("file", StringArgumentType.greedyString()).executes(c -> { loadNamed(c.getSource().getClient(), StringArgumentType.getString(c,"file")); return 1; })))
            .then(literal("origin").then(argument("x", IntegerArgumentType.integer()).then(argument("y", IntegerArgumentType.integer()).then(argument("z", IntegerArgumentType.integer()).executes(c -> {
                try { setTarget(new Pos(IntegerArgumentType.getInteger(c,"x"),IntegerArgumentType.getInteger(c,"y"),IntegerArgumentType.getInteger(c,"z"))); say("投影锚点："+target.key()); return 1; }
                catch(IllegalArgumentException e) { say("无法调整锚点："+e.getMessage()); return 0; }
            })))))
            .then(literal("nudge").then(argument("dx", IntegerArgumentType.integer()).then(argument("dy", IntegerArgumentType.integer()).then(argument("dz", IntegerArgumentType.integer()).executes(c -> {
                try { setTarget(target.add(IntegerArgumentType.getInteger(c,"dx"),IntegerArgumentType.getInteger(c,"dy"),IntegerArgumentType.getInteger(c,"dz"))); say("投影锚点："+target.key()); return 1; }
                catch(IllegalArgumentException e) { say("无法微调锚点："+e.getMessage()); return 0; }
            })))))
            .then(literal("part").then(argument("name", StringArgumentType.word()).executes(c -> { selectPart(StringArgumentType.getString(c,"name")); return 1; })))
            .then(literal("parts").then(argument("view", StringArgumentType.word()).executes(c -> { String v=StringArgumentType.getString(c,"view"); if(!v.equals("all")&&!v.equals("one")) { say("请输入 all 或 one"); return 0; } showAllParts=v.equals("all"); say(showAllParts?"显示当前维度所有已部署分区":"只显示当前分区"); return 1; })))
            .then(literal("orient").then(argument("up", StringArgumentType.word()).then(argument("forward", StringArgumentType.word()).then(argument("mirror", StringArgumentType.word()).executes(c -> {
                if(part==null) { say("请先加载候选"); return 0; }
                String u=StringArgumentType.getString(c,"up"), f=StringArgumentType.getString(c,"forward"), m=StringArgumentType.getString(c,"mirror");
                try { configure(target,u,f,m.equalsIgnoreCase("none")?null:m.toUpperCase(Locale.ROOT)); say("已调整投影方向和镜像"); return 1; }
                catch(IllegalArgumentException e) { say("无法应用方向："+e.getMessage()); return 0; }
            })))))
            .then(literal("lock").executes(c -> { if(part==null) { say("请先加载候选"); return 0; } if(!lockedParts.add(part.id())) { lockedParts.remove(part.id()); say("已解锁分区 "+part.id()); } else say("已锁定分区 "+part.id()+" 的落点和方向"); return 1; }))
            .then(literal("info").executes(c -> { info(); return 1; }))
            .then(literal("conflict").executes(c -> { BuildGuide.nextConflict(); return 1; }))
            .then(literal("slice").then(argument("y", StringArgumentType.word()).executes(c -> {
                String value=StringArgumentType.getString(c,"y");
                try { sliceY=value.equalsIgnoreCase("all")?null:Integer.valueOf(value); say(sliceY==null?"显示全部高度":"显示世界 Y="+sliceY); return 1; }
                catch(NumberFormatException e) { say("请输入世界 Y 整数或 all"); return 0; }
            })))
            .then(literal("isolate").then(argument("owner", StringArgumentType.greedyString()).executes(c -> {
                String value=StringArgumentType.getString(c,"owner"); isolatedOwner=value.equalsIgnoreCase("all")?null:value; say(isolatedOwner==null?"显示全部元件":"隔离元件 "+isolatedOwner); return 1;
            })))
            .then(literal("select").executes(c -> { selectFromView(c.getSource().getClient()); return 1; }))
            .then(literal("show").executes(c -> { visible=true; say("已显示投影"); return 1; }))
            .then(literal("hide").executes(c -> { visible=false; say("已隐藏投影"); return 1; }))));
    }
    static Path root(Minecraft mc) { return mc.gameDirectory.toPath().resolve("config").resolve("rsl"); }
    static List<Path> candidates(Minecraft mc) throws IOException {
        Path dir=root(mc).toAbsolutePath().normalize(); Files.createDirectories(dir);
        try(var files=Files.list(dir)) { return files.filter(Files::isRegularFile).filter(p->p.getFileName().toString().endsWith(".rsbp")).sorted().toList(); }
    }
    static void list(Minecraft mc) {
        try { var files=candidates(mc); say(files.isEmpty()?"config/rsl 下没有 .rsbp 候选":"候选："+String.join("、", files.stream().map(p->p.getFileName().toString()).toList())); }
        catch(IOException e) { say("无法读取候选目录："+e.getMessage()); }
    }
    static void cycle(Minecraft mc) {
        try { var files=candidates(mc); if(files.isEmpty()) { list(mc); return; } int i=files.indexOf(input); load(files.get((i+1)%files.size())); }
        catch(Exception e) { say("无法切换候选："+e.getMessage()); }
    }
    static void loadNamed(Minecraft mc, String name) {
        try {
            Path base=root(mc).toAbsolutePath().normalize(), path=base.resolve(name).normalize();
            if(!path.getParent().equals(base)) throw new IOException("请填写 config/rsl 内的文件名");
            load(path);
        } catch(Exception e) { say("加载失败："+e.getMessage()); }
    }
    public static void load(Path path) throws IOException {
        Blueprint loaded=BlueprintIO.read(path);
        var resolved = new HashMap<Blueprint.Cell, net.minecraft.world.level.block.state.BlockState>();
        var unresolved=new TreeSet<String>();
        for(var c:loaded.cells()) if(c.material()) {
            try { resolved.put(c,dev.rsl.engine.NativeBlocks.decode(c)); }
            catch(IllegalArgumentException e) { unresolved.add(ProjectionDetails.dependency(c)); }
        }
        var required=dev.rsl.build.BuildPlan.registry(loaded);
        for(String id:required.entities())
            if(net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getOptional(net.minecraft.resources.Identifier.parse(id)).isEmpty())
                unresolved.add("实体 "+id);
        for(String id:required.items())
            if(net.minecraft.core.registries.BuiltInRegistries.ITEM.getOptional(net.minecraft.resources.Identifier.parse(id)).isEmpty())
                unresolved.add("物品 "+id);
        if(loaded.parts().isEmpty()) throw new IOException("候选没有部件");
        Blueprint.Part p=loaded.parts().stream().filter(x->x.id().equals(Blueprint.MAIN)).findFirst().orElse(loaded.parts().getFirst());
        BuildGuide.clearDiff(); blueprint=loaded; states=Map.copyOf(resolved); part=p; up="+Y"; forward="+Z"; mirror=null;
        missing=Set.copyOf(unresolved); differencesOnly=false;
        transform=dev.rsl.space.Transform.placement(p.anchor(),target,up,forward,mirror);
        placements=Map.of(p.id(),new Placement(p.anchor(),transform,up,forward,mirror)); lockedParts.clear();
        showAllParts=false; input=path.toAbsolutePath().normalize(); selected=null; eventWorld=null; sliceY=null; isolatedOwner=null; visible=true;
        say("已加载 " + loaded.name()+"，候选 " + loaded.candidateId()+"，部件 "+p.id()+"。用 /rsl aim [锚点名] 对齐准星，/rsl info 查看概览。");
        if(!missing.isEmpty()) say("仅供查看轮廓，缺少方块或状态 "+missing);
    }
    static Pos anchor() {
        return placements.containsKey(part.id())?placements.get(part.id()).anchor():part.anchor();
    }
    static int aim(Minecraft mc,String name) {
        if(part==null || !inCurrentDimension(part.id())) { say("请切换至所在维度的分区"); return 0; }
        if(!(mc.hitResult instanceof net.minecraft.world.phys.BlockHitResult hit)
                || hit.getType()!=net.minecraft.world.phys.HitResult.Type.BLOCK) { say("请将准星指向落点的支撑面"); return 0; }
        try {
            var local=ProjectionDetails.anchor(name);
            var world=dev.rsl.engine.NativeBlocks.pos(hit.getBlockPos().relative(hit.getDirection()));
            configure(world,up,forward,mirror,local);
            say("分区 "+part.id()+" · 锚点 "+(name.isBlank()?"默认":name)+" "+local.key()+" → "+world.key());
            return 1;
        } catch(IllegalArgumentException e) { say(e.getMessage()); return 0; }
    }
    static int deploy(String mode) {
        var mc=Minecraft.getInstance();
        if(blueprint==null || mc.getConnection()==null || !Set.of("creative","survival","assist").contains(mode)) {
            say("请加载候选并指定 assist、survival 或 creative"); return 0;
        }
        if(!missing.isEmpty()) { say("尚有未解析方块 "+missing); return 0; }
        var command=new StringBuilder("rslbuild plan ").append(input.getFileName()).append(" - - - ").append(mode)
                .append(" candidate=").append(blueprint.candidateId());
        for(var p:blueprint.parts()) {
            var m=placements.get(p.id());
            if(m==null || !lockedParts.contains(p.id())) { say("请先对齐并锁定分区 "+p.id()); return 0; }
            command.append(" ").append(p.id()).append("=").append(m.transform().at(m.anchor()).key()).append("/")
                    .append(m.up()).append("/").append(m.forward()).append("/").append(m.mirror()==null?"-":m.mirror())
                    .append("/").append(m.anchor().key());
        }
        mc.getConnection().sendCommand(command.toString());
        return 1;
    }
    static void selectPart(String id) {
        if(blueprint==null) { say("请先加载候选"); return; }
        var found=blueprint.parts().stream().filter(p->p.id().equals(id)).findFirst();
        if(found.isEmpty()) { say("没有此部件。可用："+blueprint.parts().stream().map(Blueprint.Part::id).toList()); return; }
        part=found.get();
        if(placements.containsKey(id)) activatePlacement(id); else configure(target,"+Y","+Z",null);
        selected=null; eventWorld=null; say("当前部件："+id+"；锚点为 "+part.anchor().key()+"，维度 "+part.dimension());
    }
    public static void setTarget(Pos pos) { if(part==null) { target=pos; return; } configure(pos,up,forward,mirror); }
    static void configure(Pos pos,String newUp,String newForward,String newMirror) {
        configure(pos,newUp,newForward,newMirror,anchor());
    }
    private static void configure(Pos pos,String newUp,String newForward,String newMirror,Pos anchor) {
        if(lockedParts.contains(part.id())) throw new IllegalArgumentException("分区已锁定，请先 /rsl lock 解锁");
        var next=dev.rsl.space.Transform.placement(anchor,pos,newUp,newForward,newMirror);
        var resolved=new HashMap<>(states);
        for(var c:blueprint.cells()) if(c.material() && states.containsKey(c) && c.part().equals(part.id())) resolved.put(c,ProjectionTransform.state(dev.rsl.engine.NativeBlocks.decode(c),next));
        var mounted=new HashMap<>(placements); mounted.put(part.id(),new Placement(anchor,next,newUp,newForward,newMirror));
        BuildGuide.clearDiff(); target=pos; up=newUp; forward=newForward; mirror=newMirror; transform=next; states=Map.copyOf(resolved); placements=Map.copyOf(mounted); selected=null; eventWorld=null;
    }
    static void activatePlacement(String id) {
        part=blueprint.part(id); var p=placements.get(id); transform=p.transform(); up=p.up(); forward=p.forward(); mirror=p.mirror(); target=transform.at(p.anchor());
    }
    static boolean applyServerMounts(com.google.gson.JsonObject mounts) {
        var mounted=new LinkedHashMap<String,Placement>(); var resolved=new HashMap<Blueprint.Cell,net.minecraft.world.level.block.state.BlockState>();
        for(var entry:mounts.entrySet()) {
            Blueprint.Part p=blueprint.part(entry.getKey()); var m=entry.getValue().getAsJsonObject();
            if(!p.dimension().equals(m.get("dimension").getAsString())) throw new IllegalArgumentException("部署维度与候选不一致："+p.id());
            Pos anchor=dev.rsl.core.Json.GSON.fromJson(m.get("anchor"),Pos.class), at=dev.rsl.core.Json.GSON.fromJson(m.get("target"),Pos.class);
            String u=m.has("up")&&!m.get("up").isJsonNull()?m.get("up").getAsString():"+Y";
            String f=m.has("forward")&&!m.get("forward").isJsonNull()?m.get("forward").getAsString():(u.equals("+Z")||u.equals("-Z")?"+X":"+Z");
            String mirrorValue=m.has("mirror")&&!m.get("mirror").isJsonNull()?m.get("mirror").getAsString():null;
            var tr=dev.rsl.space.Transform.placement(anchor,at,u,f,mirrorValue); mounted.put(p.id(),new Placement(anchor,tr,u,f,mirrorValue));
            for(var cell:blueprint.cells()) if(cell.part().equals(p.id()) && cell.material() && ProjectionDetails.resolved(cell))
                resolved.put(cell,ProjectionTransform.state(dev.rsl.engine.NativeBlocks.decode(cell),tr));
        }
        if(mounted.equals(placements)) return false;
        for(String id:lockedParts) if(mounted.containsKey(id) && !Objects.equals(placements.get(id),mounted.get(id))) throw new IllegalArgumentException("服务器部署与锁定分区不同："+id+"，请先解锁");
        lockedParts.retainAll(mounted.keySet());
        BuildGuide.clearDiff(); placements=Map.copyOf(mounted); states=Map.copyOf(resolved); selected=null; eventWorld=null;
        if(!mounted.isEmpty()) { String active=mounted.containsKey(part.id())?part.id():mounted.keySet().iterator().next(); activatePlacement(active); }
        return true;
    }
    public static Optional<Pos> buildHintWorld() { return BuildGuide.activeWorld(); }
    static int mountedCount() { return placements.size(); }
    static boolean isLocked(String id) { return lockedParts.contains(id); }
    static boolean isMounted(String id) { return placements.containsKey(id); }
    static Pos worldPos(Blueprint.Cell c) { var p=placements.get(c.part()); if(p==null) throw new IllegalStateException("分区尚未部署："+c.part()); return p.transform().at(c.pos()); }
    static boolean inCurrentDimension(String id) { var mc=Minecraft.getInstance(); return mc.level==null || blueprint.part(id).dimension().equals(mc.level.dimension().identifier().toString()); }
    static boolean displayed(Blueprint.Cell c) {
        if(!placements.containsKey(c.part()) || (!showAllParts && !c.part().equals(part.id()))) return false;
        if(!inCurrentDimension(c.part())) return false;
        var p=worldPos(c);
        return (sliceY==null || p.y()==sliceY) && ProjectionDetails.inside(c.owner(),isolatedOwner)
                && (!differencesOnly || !BuildGuide.testDifference(c.part(),p).equals("MATCH"));
    }
    static void info() {
        if(blueprint==null || part==null) { say("请先加载候选"); return; }
        var counts=new TreeMap<String,Long>();
        blueprint.cells().stream().filter(c->c.part().equals(part.id()) && c.material()).forEach(c->counts.merge(c.block(),1L,Long::sum));
        say("候选 "+blueprint.candidateId()+" / 部件 "+part.id()+" / 范围 "+part.min().key()+" 至 "+part.max().key()+" / 锚点 "+part.anchor().key()+" / 锁定 "+lockedParts.contains(part.id()));
        say("材料方块 "+counts+" / 端口 "+blueprint.ports().stream().filter(p->p.part().equals(part.id())).map(Blueprint.Port::name).toList());
        say("差异颜色：灰=匹配，绿=缺失，黄=状态不同，红=占用，紫=无法读取");
        ProjectionDetails.overview();
    }
    static void draw() {
        if(blueprint!=null && part!=null) for(var c:blueprint.cells()) {
            if(!displayed(c)) continue;
            Pos p=worldPos(c); var box=new AABB(p.x(),p.y(),p.z(),p.x()+1,p.y()+1,p.z()+1).deflate(.01);
            int line=c.equals(selected)?0xffffff00:c.material()&&!states.containsKey(c)?0xffba98e3:BuildGuide.color(c.part(),p);
            if(!c.material() || !states.containsKey(c))
                Gizmos.billboardTextOverBlock(c.material()?"? "+c.block():c.block().equals(Blueprint.AIR)?"× 清空":"◇ 预留",
                        new net.minecraft.core.BlockPos(p.x(),p.y(),p.z()),line,0,1);
            var marker=Gizmos.cuboid(box,GizmoStyle.stroke(line, 1.5f));
            if(c.equals(selected)) marker.setAlwaysOnTop();
        }
        if(eventWorld!=null) Gizmos.cuboid(new AABB(eventWorld.x(),eventWorld.y(),eventWorld.z(),eventWorld.x()+1,eventWorld.y()+1,eventWorld.z()+1).inflate(.05),GizmoStyle.stroke(0xffed78ff,2)).setAlwaysOnTop();
        BuildGuide.draw();
    }
    static Blueprint.Cell pick(Vec3 eye, Vec3 end) {
        if(blueprint==null || part==null || !visible) return null;
        Blueprint.Cell best=null; double closest=Double.POSITIVE_INFINITY;
        for(var c:blueprint.cells()) {
            if(!displayed(c)) continue;
            Pos p=worldPos(c); var hit=new AABB(p.x(),p.y(),p.z(),p.x()+1,p.y()+1,p.z()+1).clip(eye,end);
            if(hit.isPresent()) { double d=eye.distanceToSqr(hit.get()); if(d<closest) { closest=d; best=c; } }
        }
        return best;
    }
    static void selectFromView(Minecraft mc) {
        if(mc.player==null) return;
        Vec3 eye=mc.player.getEyePosition(), end=eye.add(mc.player.getViewVector(1).scale(128));
        selected=pick(eye,end); eventWorld=null;
        if(selected==null) { say("准星没有指向投影方块"); return; }
        if(!selected.part().equals(part.id())) activatePlacement(selected.part());
        var selection=currentSelection().orElseThrow();
        for(var listener:List.copyOf(selectionListeners)) listener.accept(selection);
        var origin=selected.origin();
        say("候选 "+blueprint.candidateId()+" / 部件 "+part.id()+" / 局部 "+selected.pos().key()+" / 世界 "+worldPos(selected).key()+" / "+selected.block());
        say(ProjectionDetails.selection(selected));
        say(origin==null?"此格没有方块源码来源":"方块来源 "+origin.file()+":"+origin.line()+":"+origin.column()+"  "+origin.path()+"  "+origin.reason());
        selected.sources().forEach((field,src) -> { if(!field.equals("block")) say("属性 "+field+" 来源 "+src.file()+":"+src.line()+":"+src.column()+"  "+src.path()+"  "+src.reason()); });
    }
    static void say(String text) { var mc=Minecraft.getInstance(); if(mc.player!=null) mc.player.sendSystemMessage(Component.literal("[RSL] "+text)); }
}










