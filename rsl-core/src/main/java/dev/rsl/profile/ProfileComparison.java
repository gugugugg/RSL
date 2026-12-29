package dev.rsl.profile;

import com.google.gson.*;
import dev.rsl.core.*;
import java.util.*;
import java.util.regex.Pattern;
import static dev.rsl.core.Json.obj;

/** Same comparison for a saved catalog and a freshly captured server. No world access here. */
public final class ProfileComparison {
    private static final String BLOCK="minecraft:block", ITEM="minecraft:item", ENTITY="minecraft:entity_type",
            DIMENSION="minecraft:dimension", BIOME="minecraft:worldgen/biome", COMPONENT="minecraft:data_component_type";
    private static final Pattern NAME=Pattern.compile("#?[a-z0-9_.-]+:[a-z0-9_./-]+");
    private static final Pattern SITE=Pattern.compile("(dimension|biome)\\s*==\\s*(?:mc\\.|minecraft:)([a-z0-9_]+)");
    private final TargetProfile.Catalog catalog;
    // Registry entries and holder tags share a spelling, not a dependency. Preserve the # on tag uses.
    private final Map<String,Map<String,JsonObject>> uses=new TreeMap<>();
    private final Map<String,JsonObject> spatialEntities=new TreeMap<>();
    private final Set<String> references=new TreeSet<>();
    private final Set<String> namespaces=new TreeSet<>();
    private final List<String> conflicts=new ArrayList<>();
    private final List<JsonObject> used=new ArrayList<>(), unused=new ArrayList<>();

    private ProfileComparison(TargetProfile.Catalog catalog,Blueprint candidate,Scenario scenario) {
        this.catalog=catalog;
        for (var p:candidate.parts()) use(DIMENSION,p.dimension(),obj("part",p.id()));
        for (var cell:candidate.cells()) if (!Blueprint.RESERVED.equals(cell.block()) &&
                !uses.getOrDefault(BLOCK,Map.of()).containsKey(cell.block())) {
            use(BLOCK,cell.block(),obj("part",cell.part(),"pos",cell.pos(),"owner",cell.owner(),
                    "state",cell.state(),"source",cell.origin()));
        }
        for (var tile:candidate.blockEntities()) {
            var where=location(tile);
            use("minecraft:block_entity_type",text(tile,"id"),where);
            inventory(tile,where);
        }
        for (var entity:candidate.entities()) {
            var where=location(entity);
            entity(text(entity,"id"),where);
            inventory(entity,where);
        }
        if (candidate.metadata().has("requires")) for (var entry:candidate.metadata().getAsJsonArray("requires")) {
            var group=entry.getAsJsonObject();
            for (var condition:group.getAsJsonArray("conditions")) {
                var match=SITE.matcher(condition.getAsString().strip());
                if (match.matches()) use(match.group(1).equals("biome")?BIOME:DIMENSION,
                        "minecraft:"+match.group(2),location(group));
            }
        }
        if (scenario!=null) scenario(candidate,scenario);
    }

    private void scenario(Blueprint candidate,Scenario scenario) {
        var conditions=scenario.conditions();
        use(DIMENSION,text(conditions,"dimension"),obj("condition","dimension"));
        for (var key:conditions.keySet()) if (key.startsWith("player."))
            inventory(conditions.getAsJsonObject(key),obj("player",key));
        for (var trial:scenario.trials()) {
            for (var action:trial.actions()) action(candidate,trial.id(),action);
            for (var check:trial.checks())
                expression(check.expression(),obj("trial",trial.id(),"gt",check.gt(),"source",check.source()));
        }
        if (conditions.has("site")) for (var element:conditions.getAsJsonArray("site")) {
            var rule=element.getAsJsonObject();
            var field=text(rule,"field");
            if ("biome".equals(field) || "dimension".equals(field))
                holders(field.equals("biome")?BIOME:DIMENSION,rule,"allowed",location(rule));
        }
        var teardown=conditions.getAsJsonObject("teardown");
        if (teardown!=null) for (var stage:teardown.entrySet())
            for (var action:stage.getValue().getAsJsonObject().getAsJsonArray("actions"))
                action(candidate,stage.getKey()+"/teardown",Json.GSON.fromJson(action,Scenario.Action.class));
    }

    private static JsonObject location(JsonObject row) {
        var result=new JsonObject();
        for (String key:List.of("part","pos","owner","name","instance","source"))
            if (row.has(key)) result.add(key,row.get(key));
        return result;
    }

    private static String text(JsonObject row,String key) {
        var value=row.get(key);
        return value!=null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()?value.getAsString():null;
    }

    private void use(String registry,String id,JsonObject where) {
        if (id==null || !NAME.matcher(id).matches()) return;
        if (registry.equals(DIMENSION)) id=switch (id) {
            case "minecraft:nether" -> "minecraft:the_nether";
            case "minecraft:end" -> "minecraft:the_end";
            default -> id;
        };
        uses.computeIfAbsent(registry,k->new TreeMap<>()).putIfAbsent(id,where);
        references.add(id);
        namespaces.add(id.substring(id.startsWith("#")?1:0,id.indexOf(':')));
    }

    /** An allowed-entities tag on equipment reads registry membership, not the holder's dimensions. */
    private void entity(String id,JsonObject where) {
        use(ENTITY,id,where);
        if (id!=null && NAME.matcher(id).matches() && !id.startsWith("#")) spatialEntities.putIfAbsent(id,where);
    }

    /** Read only holder-valued fields. Names in free text, custom data and source spans are not registry reads. */
    private void holders(String registry,JsonElement data,String path,JsonObject where) {
        if (data==null) return;
        if (data.isJsonArray()) for (var entry:data.getAsJsonArray()) holders(registry,entry,path,where);
        else if (path.isEmpty() && data.isJsonPrimitive() && data.getAsJsonPrimitive().isString()) {
            String id=data.getAsString();
            if (!id.contains(":")) id=id.startsWith("#")?"#minecraft:"+id.substring(1):"minecraft:"+id;
            use(registry,id,where);
        } else if (data.isJsonObject() && !path.isEmpty()) {
            int dot=path.indexOf('.');
            var child=data.getAsJsonObject().get(dot<0?path:path.substring(0,dot));
            holders(registry,child,dot<0?"":path.substring(dot+1),where);
        }
    }

    private void action(Blueprint candidate,String trial,Scenario.Action action) {
        var where=obj("trial",trial,"gt",action.gt(),"action",action.kind(),"port",action.port(),"source",action.source());
        var data=action.data();
        switch (action.kind()) {
            case "drive" -> {
                var p=candidate.port(action.port());
                use(BLOCK,"minecraft:air",where);
                use(BLOCK,p.type().equals("Signal<Power>")?"minecraft:target":"minecraft:redstone_block",where);
            }
            case "inventory" -> inventory(data,where);
            case "inject" -> {
                if ("stack".equals(text(data,"kind"))) stack(data,where);
                else if ("entity".equals(text(data,"kind"))) {
                    entity(text(data,"id"),where);
                    inventory(data,where);
                }
            }
            case "evaluate" -> expression(data,where);
        }
    }

    private void expression(JsonElement node,JsonObject where) {
        if (node.isJsonArray()) for (var arg:node.getAsJsonArray()) expression(arg,where);
        if (!node.isJsonObject()) return;
        var e=node.getAsJsonObject();
        use(ITEM,text(e,"item"),where);
        entity(text(e,"entity"),where);
        // A string literal is a block identifier only when compared with a block observation.
        if (e.has("left") && e.has("right") && e.get("left").isJsonObject() && e.get("right").isJsonObject()) {
            var left=e.getAsJsonObject("left");
            var right=e.getAsJsonObject("right");
            if ("blockAt".equals(text(left,"op"))) use(BLOCK,text(right,"value"),where);
            if ("blockAt".equals(text(right,"op"))) use(BLOCK,text(left,"value"),where);
        }
        for (var child:e.entrySet()) expression(child.getValue(),where);
    }

    private void inventory(JsonObject holder,JsonObject where) {
        if (holder.has("inventory")) for (var entry:holder.getAsJsonArray("inventory"))
            stack(entry.getAsJsonObject(),where);
        if (holder.has("nbt") && holder.get("nbt").isJsonObject()) {
            var nbt=holder.getAsJsonObject("nbt");
            for (var key:List.of("Item","item","Items","items")) if (nbt.has(key)) {
                var data=nbt.get(key);
                if (data.isJsonObject()) stack(data.getAsJsonObject(),where);
                if (data.isJsonArray()) for (var item:data.getAsJsonArray())
                    if (item.isJsonObject()) stack(item.getAsJsonObject(),where);
            }
        }
    }

    private void stack(JsonObject stack,JsonObject where) {
        String id=text(stack,"id");
        if (id==null) return;
        var slot=where.deepCopy();
        if (stack.has("slot")) slot.add("slot",stack.get("slot"));
        slot.addProperty("item",id);
        use(ITEM,id,slot);
        var components=new TreeMap<String,JsonElement>();
        var defaults=catalog.items().get(id);
        if (defaults!=null) {
            components.putAll(defaults.components());
            for (var key:defaults.unencodedComponents()) use(COMPONENT,key,slot);
        }
        if (stack.has("components") && stack.get("components").isJsonObject())
            components.putAll(stack.getAsJsonObject("components").asMap());
        components.forEach((key,value)->{
            use(COMPONENT,key,slot);
            var origin=slot.deepCopy();
            origin.addProperty("component",key);
            switch (key) {
                case "minecraft:tool" -> holders(BLOCK,value,"rules.blocks",origin);
                case "minecraft:can_break","minecraft:can_place_on" -> {
                    holders(BLOCK,value,"blocks",origin);
                    holders(BLOCK,value,"predicates.blocks",origin);
                }
                case "minecraft:repairable" -> holders(ITEM,value,"items",origin);
                case "minecraft:equippable" -> holders(ENTITY,value,"allowed_entities",origin);
                case "minecraft:mob_visibility" -> holders(ENTITY,value,"targeting_entity_types",origin);
                case "minecraft:damage_resistant" -> holders("minecraft:damage_type",value,"types",origin);
                case "minecraft:blocks_attacks" -> holders("minecraft:damage_type",value,"bypassed_by",origin);
                case "minecraft:entity_data" -> holders(ENTITY,value,"id",origin);
                case "minecraft:block_entity_data" -> holders("minecraft:block_entity_type",value,"id",origin);
                case "minecraft:use_remainder" -> holders(ITEM,value,"id",origin);
                case "minecraft:provides_banner_patterns" -> holders("minecraft:banner_pattern",value,"",origin);
                case "minecraft:provides_trim_material" -> holders("minecraft:trim_material",value,"",origin);
                case "minecraft:provides_pottery_pattern" -> holders("minecraft:decorated_pot_pattern",value,"",origin);
                case "minecraft:jukebox_playable" -> holders("minecraft:jukebox_song",value,"",origin);
                case "minecraft:attribute_modifiers" -> holders("minecraft:attribute",value,"type",origin);
                case "minecraft:break_sound" -> holders("minecraft:sound_event",value,"",origin);
                case "minecraft:damage_type","minecraft:instrument","minecraft:dispense_behavior","minecraft:block_transformer" ->
                        holders(key,value,"",origin);
                case "minecraft:enchantments","minecraft:stored_enchantments" -> {
                    if (value.isJsonObject()) value.getAsJsonObject().keySet().forEach(name->use("minecraft:enchantment",name,origin));
                }
            }
        });
    }

    private static Set<String> keys(Map<String,?> a,Map<String,?> b) {
        var keys=new TreeSet<>(a.keySet());
        keys.addAll(b.keySet());
        return keys;
    }

    private static Map<String,JsonObject> differences(Map<String,?> a,Map<String,?> b) {
        var changes=new TreeMap<String,JsonObject>();
        for (String k:keys(a,b)) if (!Objects.equals(a.get(k),b.get(k)))
            changes.put(k,obj("compiled",a.get(k),"running",b.get(k)));
        return changes;
    }

    private void change(String kind,String id,Object a,Object b,boolean affected,JsonObject firstUse) {
        var diff=obj("kind",kind,"id",id,"change",a==null?"added":b==null?"removed":"modified");
        if (kind.equals("entity shape") || kind.equals("random tick")) {
            diff.add("compiled",Json.GSON.toJsonTree(a));
            diff.add("running",Json.GSON.toJsonTree(b));
        }
        if (a instanceof TargetProfile.BlockInfo x && b instanceof TargetProfile.BlockInfo y) {
            diff.add("domains",Json.GSON.toJsonTree(differences(x.properties(),y.properties())));
            diff.add("defaults",Json.GSON.toJsonTree(differences(x.defaults(),y.defaults())));
            diff.add("rules",Json.GSON.toJsonTree(differences(x.rules(),y.rules())));
            var before=Json.GSON.toJsonTree(x).getAsJsonObject();
            var after=Json.GSON.toJsonTree(y).getAsJsonObject();
            var fields=new ArrayList<String>();
            for (String k:keys(before.asMap(),after.asMap()))
                if (!Objects.equals(before.get(k),after.get(k))) fields.add(k);
            diff.add("changedFields",Json.GSON.toJsonTree(fields));
        }
        if (firstUse!=null) diff.add("firstUse",firstUse);
        if (affected) {
            conflicts.add(kind+" "+id);
            used.add(diff);
        } else unused.add(diff);
    }

    private void entry(String kind,String registry,String id,Object a,Object b) {
        var origin=uses.getOrDefault(registry,Map.of()).get(kind.startsWith("tag ")?"#"+id:id);
        change(kind,id,a,b,origin!=null,origin);
    }

    private void compare(String kind,String registry,Map<String,?> a,Map<String,?> b) {
        for (String k:keys(a,b)) if (!Objects.equals(a.get(k),b.get(k)))
            entry(kind,registry,k,a.get(k),b.get(k));
    }

    // EntityType returns single-precision dimensions. Legacy minecarts and items stored decimal doubles.
    private static JsonObject dimensions(TargetProfile profile,String id) {
        return profile.entityShape(id).map(s -> obj("width",(double)(float)s.width(),"height",(double)(float)s.height(),
                "variable",s.variable())).orElse(null);
    }
    private static boolean withinDeclaredBox(Blueprint candidate,String id,JsonObject dimensions) {
        if (dimensions==null) return false;
        boolean found=false;
        for (var e:candidate.entities()) if (id.equals(text(e,"id"))) {
            found=true;
            if (!e.has("width") || !e.has("height")
                    || dimensions.get("width").getAsFloat()>e.get("width").getAsFloat()
                    || dimensions.get("height").getAsFloat()>e.get("height").getAsFloat()) return false;
        }
        return found;
    }

    private void shapes(Blueprint bp,TargetProfile old,TargetProfile active) {
        var ids=new TreeSet<>(spatialEntities.keySet());
        if (old.catalog().entityShapes()!=null && active.catalog().entityShapes()!=null)
            ids.addAll(keys(old.catalog().entityShapes(),active.catalog().entityShapes()));
        for (String id:ids) {
            var from=dimensions(old,id);
            var to=dimensions(active,id);
            if (Objects.equals(from,to) || from==null && withinDeclaredBox(bp,id,to)) continue;
            var origin=spatialEntities.get(id);
            change("entity shape",id,from,to,origin!=null,origin);
        }
    }

    /** Legacy profiles lacked a random-tick flag. Only ordinary inert construction materials are known. */
    private boolean inert(String id) {
        if (id.equals(Blueprint.AIR)) return true;
        var info=catalog.blocks().get(id);
        if (!id.startsWith("minecraft:") || info==null || info.blockEntity() || !info.properties().isEmpty()) return false;
        var tags=catalog.tags().getOrDefault(BLOCK,Map.of());
        for (String tag:List.of("minecraft:base_stone_overworld","minecraft:base_stone_nether","minecraft:wool",
                "minecraft:planks","minecraft:terracotta","c:concretes","c:glass_blocks","c:cobblestones"))
            if (tags.getOrDefault(tag,List.of()).contains(id)) return true;
        return false;
    }

    /** Only the run owns explicit environment overrides. Deployment always uses live world rules. */
    private final class Behavior {
        private final List<Scenario> plans;
        private final boolean external,actors,redstone,rails,trading,ambient,randomTicks;

        Behavior(Blueprint bp,List<Scenario> plans) {
            this.plans=plans;
            external=plans.stream().anyMatch(s->s.dependencies().has("worldBaseline"));
            actors=external || uses.containsKey(ENTITY) || plans.stream().anyMatch(s->
                    s.conditions().keySet().stream().anyMatch(k->k.startsWith("player."))
                    || s.conditions().has("naturalSpawning") && s.conditions().get("naturalSpawning").getAsBoolean());
            redstone=external || bp.ports().stream().anyMatch(p->p.type().startsWith("Signal<"))
                    || uses.getOrDefault(BLOCK,Map.of()).keySet().stream().anyMatch(id->{
                        var block=catalog.blocks().get(id);
                        return block==null || block.rules().get("behavior")==TargetProfile.Rule.UNSUPPORTED
                                || block.rules().get("wiring")==TargetProfile.Rule.WORLD
                                || block.properties().containsKey("power") || block.properties().containsKey("powered");
                    });
            rails=external || references.stream().anyMatch(id->id.endsWith("minecart") || id.endsWith("rail"));
            trading=external || references.contains("minecraft:villager") || references.contains("minecraft:wandering_trader");
            ambient=actors || uses.getOrDefault(BLOCK,Map.of()).keySet().stream().anyMatch(id->!inert(id));
            randomTicks=catalog.randomTickBlocks()==null?ambient:external ||
                    uses.getOrDefault(BLOCK,Map.of()).keySet().stream().anyMatch(catalog.randomTickBlocks()::contains);
        }
        boolean pinned(String name) {
            return !plans.isEmpty() && plans.stream().allMatch(s->s.conditions().has(name));
        }
        boolean pack(String id) {
            return switch (id) {
                case "redstone_experiments","minecraft:redstone_experiments" -> redstone;
                case "minecart_improvements","minecraft:minecart_improvements" -> rails;
                case "trade_rebalance","minecraft:trade_rebalance" -> trading;
                default -> true; // An unclassified pack can run functions even when no registry name changed.
            };
        }
        List<String> packs(List<String> selected) {
            return selected.stream().filter(this::pack).toList();
        }
        boolean setting(String key) {
            if (key.startsWith("feature.")) return pack(key.substring("feature.".length()));
            return switch (key) {
                case "maxChainedNeighborUpdates" -> external || uses.containsKey(BLOCK);
                case "difficulty" -> actors && !pinned("difficulty");
                case "simulationDistance","viewDistance" -> !pinned(key);
                case "gamerule.minecraft:advance_time" -> !pinned("daylightCycle");
                case "gamerule.minecraft:advance_weather" -> !pinned("weatherCycle");
                case "gamerule.minecraft:spawn_mobs" -> ambient && !pinned("naturalSpawning");
                case "gamerule.minecraft:random_tick_speed" -> randomTicks && !pinned("randomTickSpeed");
                case "gamerule.minecraft:max_minecart_speed" -> rails;
                case "gamerule.minecraft:show_advancement_messages","gamerule.minecraft:show_death_messages",
                        "gamerule.minecraft:send_command_feedback","gamerule.minecraft:log_admin_commands",
                        "gamerule.minecraft:reduced_debug_info","gamerule.minecraft:locator_bar" -> false;
                case "gamerule.minecraft:tnt_explodes","gamerule.minecraft:tnt_explosion_drop_decay" ->
                        external || references.contains("minecraft:tnt") || references.contains("minecraft:tnt_minecart");
                case "gamerule.minecraft:keep_inventory","gamerule.minecraft:pvp","gamerule.minecraft:max_entity_cramming",
                        "gamerule.minecraft:mob_griefing","gamerule.minecraft:mob_drops" -> actors;
                default -> true;
            };
        }
    }

    /** Historical runs may predate pack and game-rule checks. Reassess the recorded live differences. */
    public static boolean runtimeCompatible(TargetProfile original,Blueprint bp,Scenario plan,JsonObject report) {
        if (original==null) return false;
        if (!original.id().equals(text(report,"running")) && (!report.has("changedSettings") || !report.has("packsChanged")))
            return false;
        var scope=new ProfileComparison(original.catalog(),bp,plan).new Behavior(bp,List.of(plan));
        if (report.has("changedSettings") && report.getAsJsonObject("changedSettings").keySet().stream()
                .anyMatch(scope::setting)) return false;
        if (report.has("packsChanged") && report.get("packsChanged").getAsBoolean()) {
            if (!report.has("runningPacks")) return false;
            var live=new ArrayList<String>();
            for (var entry:report.getAsJsonArray("runningPacks")) live.add(entry.getAsString());
            if (!scope.packs(original.packs()).equals(scope.packs(live))) return false;
        }
        return true;
    }

    private static List<String> changedPacks(List<String> old,List<String> active) {
        var changed=new LinkedHashSet<>(old);
        changed.addAll(active);
        changed.removeIf(id->old.contains(id) && active.contains(id));
        return List.copyOf(changed);
    }
    private static boolean reordered(List<String> old,List<String> active) {
        return !old.stream().filter(active::contains).toList().equals(active.stream().filter(old::contains).toList());
    }

    public static JsonObject compare(TargetProfile old,TargetProfile active,Blueprint candidate,Scenario scenario) {
        return compareGroup(old,active,candidate,scenario==null?List.of():List.of(scenario));
    }

    public static JsonObject compareGroup(TargetProfile old,TargetProfile active,Blueprint candidate,List<Scenario> scenarios) {
        if (!candidate.profileId().equals(old.id())) throw new IllegalArgumentException("目标档案与候选的 profileId 不符");
        var a=old.catalog();
        var b=active.catalog();
        var diff=new ProfileComparison(a,candidate,null);
        for (var scenario:scenarios) diff.scenario(candidate,scenario);
        var mods=differences(a.mods(),b.mods());
        if (!old.id().equals(active.id())) {
            var behavior=diff.new Behavior(candidate,scenarios);
            for (var key:keys(a.configuration(),b.configuration())) {
                var before=a.configuration().get(key);
                var after=b.configuration().get(key);
                if (!Objects.equals(before,after) && behavior.setting(key))
                    diff.change("setting",key,before,after,true,null);
            }
            var before=behavior.packs(a.packs());
            var after=behavior.packs(b.packs());
            for (var id:changedPacks(before,after))
                diff.change("pack",id,before.contains(id)?id:null,after.contains(id)?id:null,true,null);
            if (reordered(before,after)) diff.change("packs","priority",before,after,true,null);
            if (!a.minecraft().equals(b.minecraft())) diff.change("target","minecraft",a.minecraft(),b.minecraft(),true,null);
            if (!a.loader().equals(b.loader())) diff.change("target","loader",a.loader(),b.loader(),true,null);
            for (String k:mods.keySet()) if (diff.namespaces.contains(k))
                diff.change("mod",k,a.mods().get(k),b.mods().get(k),true,null);
            diff.compare("dimension",DIMENSION,a.dimensions(),b.dimensions());
            diff.compare("block",BLOCK,a.blocks(),b.blocks());
            diff.compare("item",ITEM,a.items(),b.items());
            diff.shapes(candidate,old,active);
            if (a.randomTickBlocks()!=null && b.randomTickBlocks()!=null) {
                var random=new TreeSet<>(a.randomTickBlocks());
                random.addAll(b.randomTickBlocks());
                for (String id:random) if (old.randomTickSensitive(id)!=active.randomTickSensitive(id))
                    diff.entry("random tick",BLOCK,id,old.randomTickSensitive(id),active.randomTickSensitive(id));
            }
            for (String reg:keys(a.tags(),b.tags()))
                diff.compare("tag "+reg,reg,a.tags().getOrDefault(reg,Map.of()),b.tags().getOrDefault(reg,Map.of()));
            for (String reg:keys(a.registries(),b.registries())) {
                var left=a.registries().getOrDefault(reg,List.of());
                var right=b.registries().getOrDefault(reg,List.of());
                if (left.equals(right)) continue;
                var prior=new TreeSet<>(left);
                var current=new TreeSet<>(right);
                var all=new TreeSet<>(prior);
                all.addAll(current);
                for (String id:all) if (prior.contains(id)!=current.contains(id))
                    diff.entry("registry "+reg,reg,id,prior.contains(id)?id:null,current.contains(id)?id:null);
            }
        }
        var grouped=new TreeMap<String,Set<String>>();
        diff.uses.forEach((registry,entries)->grouped.put(registry,entries.keySet()));
        var gaps=new LinkedHashSet<>(Semantics.gaps(candidate,null));
        for (var scenario:scenarios) gaps.addAll(Semantics.gaps(null,scenario));
        var result=obj("compiled",old.id(),"running",active.id(),"identical",old.id().equals(active.id()),
                "status",diff.conflicts.isEmpty()?"COMPATIBLE":"RECOMPILE_REQUIRED","references",diff.references,
                "referencesByRegistry",grouped,
                "changedMods",mods,"changedSettings",differences(a.configuration(),b.configuration()),
                "packsChanged",!a.packs().equals(b.packs()),"conflicts",diff.conflicts,"usedChanges",diff.used,
                "unusedChanges",diff.unused,"semanticGaps",gaps);
        if (!a.packs().equals(b.packs())) {
            result.add("compiledPacks",Json.GSON.toJsonTree(a.packs()));
            result.add("runningPacks",Json.GSON.toJsonTree(b.packs()));
        }
        return result;
    }

    /** A standalone blueprint can still check its original registry reads at the build site. */
    public static void stamp(Blueprint bp,TargetProfile profile) {
        if (!profile.id().equals(bp.profileId())) throw new IllegalArgumentException("编译档案与候选不符");
        bp.metadata().add("targetRules",obj("profileId",profile.id(),"rules",rules(bp,profile,true)));
    }

    /** Placing a block also reads the placement item. A simulation merely installing the state does not. */
    private void placement(Blueprint bp) {
        if (bp.metadata().has("temporary")) for (var element:bp.metadata().getAsJsonArray("temporary")) {
            var temp=element.getAsJsonObject();
            use(BLOCK,text(temp,"id"),location(temp));
        }
        for (var id:List.copyOf(uses.getOrDefault(BLOCK,Map.of()).keySet())) {
            var info=catalog.blocks().get(id);
            if (info!=null && info.item()!=null) stack(obj("id",info.item()),obj("placement",id));
        }
        for (var entity:bp.entities()) {
            String id=text(entity,"id");
            if (id!=null && catalog.items().containsKey(id)) stack(obj("id",id),location(entity));
        }
    }

    public static JsonObject rules(Blueprint bp,TargetProfile profile,boolean deployment) {
        var catalog=profile.catalog();
        var scope=new ProfileComparison(catalog,bp,null);
        if (deployment) scope.placement(bp);
        var rules=obj("target minecraft",catalog.minecraft(),"target loader",catalog.loader());
        var behavior=scope.new Behavior(bp,List.of());
        rules.add("packs priority",Json.GSON.toJsonTree(behavior.packs(catalog.packs())));
        catalog.configuration().forEach((key,value)->{
            if (behavior.setting(key)) rules.addProperty("setting "+key,value);
        });
        for (String ns:scope.namespaces) if (catalog.mods().containsKey(ns))
            rules.addProperty("mod "+ns,catalog.mods().get(ns));
        scope.uses.forEach((reg,entries)->{
            var members=new HashSet<>(catalog.registries().getOrDefault(reg,List.of()));
            for (String id:entries.keySet()) {
                if (id.startsWith("#")) {
                    var tag=catalog.tags().getOrDefault(reg,Map.of()).get(id.substring(1));
                    if (tag!=null) rules.add("tag "+reg+" "+id,Json.GSON.toJsonTree(tag));
                    continue;
                }
                rules.addProperty("registry "+reg+" "+id,members.contains(id));
                if (ENTITY.equals(reg) && scope.spatialEntities.containsKey(id)) {
                    var shape=dimensions(profile,id);
                    if (shape!=null) rules.add("entity shape "+id,shape);
                }
                if (BLOCK.equals(reg) && profile.randomTickSensitive(id)) rules.addProperty("random tick "+id,true);
                Object value=switch(reg) {
                    case BLOCK -> catalog.blocks().get(id);
                    case ITEM -> catalog.items().get(id);
                    case DIMENSION -> catalog.dimensions().get(id);
                    default -> null;
                };
                if (value!=null) rules.add(reg+" "+id,Json.GSON.toJsonTree(value));
            }
        });
        return rules;
    }

    /** Deployment is independent of a test fixture, previous verdict, player grant and actual site clearance. */
    public static JsonObject deployment(Blueprint bp,TargetProfile active,TargetProfile compiled) {
        boolean identical=active.id().equals(bp.profileId());
        var missing=new ArrayList<>(Semantics.gaps(bp,null));
        if (bp.metadata().has("environmentOnly") || bp.metadata().has("buildable") && !bp.metadata().get("buildable").getAsBoolean())
            missing.add("ENVIRONMENT_ONLY 测试夹具没有施工目标");
        var changes=new ArrayList<String>();
        if (!identical) {
            var stamp=bp.metadata().getAsJsonObject("targetRules");
            JsonObject before=null;
            if (compiled!=null && compiled.id().equals(bp.profileId())) before=rules(bp,compiled,true);
            else if (stamp!=null && stamp.has("profileId") && stamp.get("profileId").getAsString().equals(bp.profileId()))
                before=stamp.getAsJsonObject("rules");
            if (before==null) missing.add("MISSING_COMPILED_PROFILE "+bp.profileId());
            else {
                var after=rules(bp,active,true);
                var behavior=new ProfileComparison(active.catalog(),bp,null).new Behavior(bp,List.of());
                for (var key:keys(before.asMap(),after.asMap())) if(!Objects.equals(before.get(key),after.get(key))) {
                    if (key.startsWith("setting ") && !behavior.setting(key.substring("setting ".length()))) continue;
                    if (key.startsWith("entity shape ") && !before.has(key)
                            && withinDeclaredBox(bp,key.substring("entity shape ".length()),after.getAsJsonObject(key))) continue;
                    if ("packs priority".equals(key) && before.has(key)) {
                        var prior=before.getAsJsonArray(key).asList().stream().map(JsonElement::getAsString).toList();
                        var live=after.getAsJsonArray(key).asList().stream().map(JsonElement::getAsString).toList();
                        for (String id:changedPacks(prior,live)) changes.add("pack "+id);
                        if (!reordered(prior,live)) continue;
                    }
                    changes.add(key);
                }
            }
        }
        String status=!changes.isEmpty()?"RECOMPILE_REQUIRED":!missing.isEmpty()?"MISSING_DEPENDENCIES":"COMPATIBLE";
        return obj("status",status,"candidateId",bp.candidateId(),"compiled",bp.profileId(),"running",active.id(),
                "compatible",status.equals("COMPATIBLE"),"conflicts",changes,"missing",missing,
                "revalidate",changes.isEmpty()?List.of():List.of("candidate","deployment","affectedRuns"),
                "authorization","CHECK_IN_GAME");
    }
}
