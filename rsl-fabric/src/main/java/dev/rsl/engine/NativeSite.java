package dev.rsl.engine;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import dev.rsl.core.Scenario;
import dev.rsl.core.Semantics;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.clock.WorldClocks;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.WorldgenRandom;

import java.util.*;
import java.util.regex.Pattern;

/** Evaluate requirements against the intersection of each mounted volume and each affected chunk. */
final class NativeSite {
    private record Box(Pos min, Pos max) {
        Box at(Pos offset) { return new Box(min.add(offset), max.add(offset)); }
        boolean contains(Pos p) {
            return p.x() >= min.x() && p.y() >= min.y() && p.z() >= min.z()
                    && p.x() <= max.x() && p.y() <= max.y() && p.z() <= max.z();
        }
        Box clip(Box b) {
            var lo = new Pos(Math.max(min.x(), b.min.x()), Math.max(min.y(), b.min.y()), Math.max(min.z(), b.min.z()));
            var hi = new Pos(Math.min(max.x(), b.max.x()), Math.min(max.y(), b.max.y()), Math.min(max.z(), b.max.z()));
            var common = new Box(lo, hi);
            return common.contains(lo) ? common : null;
        }
    }
    private record Rule(String part, Box area, String field, Set<String> allowed, int minY, int maxY, JsonElement source,
                        String op,int fromGt,int untilGt) {
        boolean active(int gt) { return gt>=fromGt && gt<untilGt; }
        String subject() {
            return field.startsWith("world.") && source.isJsonObject() ?
                    field+"@"+source.getAsJsonObject().get("worldPoint"):field;
        }
        boolean accepts(String actual) {
            if(op.equals("=="))return allowed.contains(actual);
            if(op.equals("!="))return !allowed.contains(actual);
            long expected=Long.parseLong(allowed.iterator().next());
            long value=Long.parseLong(actual);
            return switch(op) {
                case "<" -> value<expected;
                case ">" -> value>expected;
                case "<=" -> value<=expected;
                case ">=" -> value>=expected;
                default -> throw new IllegalStateException("Unknown relation "+op);
            };
        }
    }
    private record Watch(Rule rule,int x,int z,JsonObject result) {}
    private final List<Watch> watches=new ArrayList<>();
    private static final Set<String> CONTINUOUS=Set.of("loaded","blockTicking","entityTicking","difficulty","weather","time","naturalSpawning",
            "randomTickSpeed","daylightCycle","simulationDistance","viewDistance");
    private static final Pattern EQUAL = Pattern.compile("(dimension|biome)\\s*==\\s*(?:mc\\.|minecraft:)([a-z0-9_]+)");
    private static final Pattern SLIME = Pattern.compile("everyChunk\\(\\s*([\\w.]+)\\s*,\\s*isSlimeChunk\\s*\\)");
    private final List<Rule> rules = new ArrayList<>();
    private final List<JsonObject> unknown = new ArrayList<>();
    private final List<JsonObject> conflicts = new ArrayList<>();
    private final List<JsonObject> chunks = new ArrayList<>();
    private final ServerLevel level;
    private boolean failed;

    NativeSite(ServerLevel level, Blueprint bp, Scenario plan) {
        this.level = level;
        for (var p : bp.parts()) {
            var offset = plan.mount(p.id()).sub(p.anchor());
            var area = new Box(p.min(), p.max());
            if (plan.conditions().has("site")) for (var e : plan.conditions().getAsJsonArray("site")) {
                var r = e.getAsJsonObject();
                if (!p.id().equals(r.get("part").getAsString())) continue;
                var local = r.has("min") ? Json.GSON.fromJson(r, Box.class) : area;
                Set<String> allowed = new TreeSet<>();
                if (r.has("allowed")) for (var v : r.getAsJsonArray("allowed")) allowed.add(v.getAsString());
                rules.add(new Rule(p.id(), local.at(offset), r.get("field").getAsString(), allowed,
                        r.has("minY") ? r.get("minY").getAsInt() : level.getMinY(),
                        r.has("maxY") ? r.get("maxY").getAsInt() : level.getMaxY(), r.get("source"),
                        r.has("op")?r.get("op").getAsString():"==",r.has("fromGt")?r.get("fromGt").getAsInt():0,
                        r.has("untilGt")?r.get("untilGt").getAsInt():Integer.MAX_VALUE));
            }
            if (bp.metadata().has("requires")) for (var e : bp.metadata().getAsJsonArray("requires")) {
                var group = e.getAsJsonObject();
                if (p.id().equals(group.get("part").getAsString())) require(group, p.id(), offset, area);
            }
            for (var r : rules) if (r.part.equals(p.id()) && (!area.at(offset).contains(r.area.min)
                    || !area.at(offset).contains(r.area.max))) throw new IllegalArgumentException("Requirement outside part " + r);
            inspect(p.id(), area.at(offset));
        }
        conflicts();
    }

    private void require(JsonObject group, String part, Pos offset, Box area) {
        var regions = group.getAsJsonObject("regions");
        int index=0;
        for (var condition : group.getAsJsonArray("conditions")) {
            String text = condition.getAsString().strip();
            var source = Json.obj("instance", group.get("instance"), "span", group.get("source"), "text", text,
                    "part",part,"volume",area.at(offset));
            int i=index++;
            if(group.has("conditionSources"))source.add("statementSpan",group.getAsJsonArray("conditionSources").get(i));
            if(group.has("obligations"))source.add("obligation",group.getAsJsonArray("obligations").get(i));
            if(group.has("predicates")) {
                var terms=group.getAsJsonArray("predicates").get(i).getAsJsonArray();
                if(terms.isEmpty())unknown.add(source);
                for(var t:terms) {
                    var term=t.getAsJsonObject();
                    if(!term.has("region")) { unknown.add(source); continue; }
                    var allowed=new TreeSet<String>();
                    term.getAsJsonArray("allowed").forEach(e->allowed.add(e.getAsString()));
                    var reference=source;
                    if(term.has("partitionPoint") || term.has("partitionPoints")) {
                        reference=source.deepCopy();
                        try {
                            var placement=dev.rsl.space.Transform.placement(Pos.ZERO,offset,null,null,null);
                            var check=dev.rsl.space.WorldCondition.check(term,placement);
                            reference.addProperty("matches",check.matches());
                            if(term.has("partitionPoint")) {
                                reference.add("localPoint",term.get("localPoint"));
                                reference.add("partitionPoint",term.get("partitionPoint"));
                                reference.add("worldPoint",Json.GSON.toJsonTree(check.points().getFirst()));
                            } else {
                                reference.add("localPoints",term.get("localPoints"));
                                reference.add("partitionPoints",term.get("partitionPoints"));
                                reference.add("worldPoints",Json.GSON.toJsonTree(check.points()));
                            }
                        } catch(IllegalArgumentException | ArithmeticException e) {
                            reference.addProperty("reason",e.getMessage());
                            unknown.add(reference);
                            continue;
                        }
                    }
                    add(part,offset,area,regions,term.get("region").getAsString(),term.get("field").getAsString(),
                            allowed,term.get("op").getAsString(),term.get("fromGt").getAsInt(),
                            term.get("untilGt").getAsInt(),reference);
                }
                continue;
            }
            var simple = EQUAL.matcher(text);
            var slime = SLIME.matcher(text);
            String field, target, region = "self";
            if (simple.matches()) {
                field = simple.group(1);
                target = "minecraft:" + switch (simple.group(2)) {
                    case "nether" -> "the_nether";
                    case "end" -> "the_end";
                    default -> simple.group(2);
                };
            } else if (slime.matches()) {
                field = "slimeChunk";
                target = "true";
                region = slime.group(1);
            } else {
                unknown.add(source);
                continue;
            }
            add(part,offset,area,regions,region,field,Set.of(target),"==",0,Integer.MAX_VALUE,source);
        }
    }
    private void add(String part,Pos offset,Box area,JsonObject regions,String name,String field,Set<String> allowed,
                     String op,int from,int until,JsonObject source) {
        var boxes=new ArrayList<Box>();
        if(regions!=null && regions.has(name)) {
            var value=regions.getAsJsonObject(name);
            if(value.has("cells") && value.getAsJsonObject("cells").has("boxes")) {
                for(var element:value.getAsJsonObject("cells").getAsJsonArray("boxes")) {
                    var box=element.getAsJsonObject();
                    boxes.add(new Box(Json.GSON.fromJson(box.get("lo"),Pos.class),Json.GSON.fromJson(box.get("hi"),Pos.class)));
                }
            } else boxes.add(Json.GSON.fromJson(value,Box.class));
        } else if(name.equals("self"))boxes.add(area);
        if(boxes.isEmpty()) { unknown.add(source); return; }
        for(var box:boxes)rules.add(new Rule(part,box.at(offset),field,allowed,level.getMinY(),level.getMaxY(),source,op,from,until));
    }

    /** The slice has already been clipped to one chunk. The 26.4.1 biome
     * container stores a value per block. A uniform section is exact even
     * for a partial slice; mixed sections need the actual covered cells. */
    private Set<String> biomes(Box bounds) {
        var lo=bounds.min;
        var hi=bounds.max;
        var chunk=level.getChunk(lo.x()>>4,lo.z()>>4,ChunkStatus.BIOMES,false);
        var found=new HashSet<Holder<Biome>>();
        for(int first=lo.y();first<=hi.y();) {
            int last=Math.min(first|15,hi.y());
            var palette=chunk==null || first<chunk.getMinY() || last>chunk.getMaxY()?null:
                    chunk.getSection(chunk.getSectionIndex(first)).getBiomes();
            if(palette!=null && palette.bitsPerEntry()==0)found.add(palette.get(0,0,0));
            else if(palette!=null && last-first==15 && hi.x()-lo.x()==15 && hi.z()-lo.z()==15)
                palette.getAll(found::add);
            else for(int y=first;y<=last;y++)
                for(int z=lo.z();z<=hi.z();z++)
                    for(int x=lo.x();x<=hi.x();x++)
                        found.add(chunk==null?level.getBiome(x,y,z):chunk.getBiome(x,y,z));
            first=last+1;
        }
        var names=new TreeSet<String>();
        for(var biome:found)names.add(biome.unwrapKey().orElseThrow().identifier().toString());
        return names;
    }

    private void inspect(String part, Box area) {
        String dimension = level.dimension().identifier().toString();
        for (int x = area.min.x() >> 4; x <= area.max.x() >> 4; x++) {
            for (int z = area.min.z() >> 4; z <= area.max.z() >> 4; z++) {
                var slice = area.clip(new Box(new Pos(x * 16, area.min.y(), z * 16),
                        new Pos(x * 16 + 15, area.max.y(), z * 16 + 15)));
                boolean valid = slice.min.y() >= level.getMinY() && slice.max.y() <= level.getMaxY();
                failed |= !valid;
                boolean slime = level.dimension() == Level.OVERWORLD
                        && WorldgenRandom.seedSlimeChunk(x, z, level.getSeed(), 987234911L).nextInt(10) == 0;
                var zones = biomes(slice);
                var checks = new JsonArray();
                for (var r : rules) {
                    if (!part.equals(r.part)) continue;
                    var scope = slice.clip(r.area);
                    if (scope == null) continue;
                    if(CONTINUOUS.contains(r.field)) {
                        var row=Json.obj("scope",scope,"rule",r,"status","UNKNOWN","boundaries",0);
                        watches.add(new Watch(r,x,z,row));
                        checks.add(row);
                        continue;
                    }
                    Boolean outcome = switch (r.field) {
                        case "dimension" -> r.accepts(dimension);
                        case "seed" -> r.accepts(Long.toString(level.getSeed()));
                        case "world.x","world.y","world.z","world.pos","world.expression" ->
                                r.source.isJsonObject() && r.source.getAsJsonObject().has("matches")
                                        ?r.source.getAsJsonObject().get("matches").getAsBoolean():null;
                        case "biome" -> (scope.equals(slice)?zones:biomes(scope)).stream().allMatch(r::accepts);
                        case "slimeChunk" -> r.accepts(Boolean.toString(slime));
                        case "height" -> scope.min.y() >= r.minY && scope.max.y() <= r.maxY;
                        default -> null;
                    };
                    var check = Json.obj("scope", scope, "rule", r, "status", outcome == null ? "UNKNOWN" : outcome ? "PASS" : "FAIL");
                    if (outcome == null) unknown.add(check);
                    else if (!outcome) failed = true;
                    checks.add(check);
                }
                var chunk=Json.obj("part",part,"dimension",dimension,"x",x,"z",z,"volume",slice,
                        "buildHeight",valid?"PASS":"FAIL","biomes",zones,"slimeChunk",slime);
                chunk.add("checks",checks);
                chunks.add(chunk);
            }
        }
    }

    private String read(Watch watch) {
        var players=level.getServer().getPlayerList();
        var rules=level.getGameRules();
        return switch(watch.rule.field) {
            case "loaded" -> Boolean.toString(level.getChunkSource().hasChunk(watch.x,watch.z));
            case "blockTicking" -> Boolean.toString(level.isPositionTickingWithEntitiesLoaded(
                    net.minecraft.world.level.ChunkPos.pack(watch.x,watch.z)));
            case "entityTicking" -> Boolean.toString(level.areEntitiesActuallyLoadedAndTicking(
                    new net.minecraft.world.level.ChunkPos(watch.x,watch.z)));
            case "difficulty" -> level.getDifficulty().getSerializedName();
            case "weather" -> level.isThundering()?"thunder":level.isRaining()?"rain":"clear";
            case "naturalSpawning" -> String.valueOf(rules.get(GameRules.SPAWN_MOBS));
            case "daylightCycle" -> String.valueOf(rules.get(GameRules.ADVANCE_TIME));
            case "randomTickSpeed" -> String.valueOf(rules.get(GameRules.RANDOM_TICK_SPEED));
            case "simulationDistance" -> Integer.toString(players.getSimulationDistance());
            case "viewDistance" -> Integer.toString(players.getViewDistance());
            case "time" -> Long.toString(level.clockManager().getInstance(level.registryAccess()
                    .lookupOrThrow(Registries.WORLD_CLOCK).getOrThrow(WorldClocks.OVERWORLD)).totalTicks());
            default -> throw new IllegalStateException(watch.rule.field);
        };
    }
    void boundary(int gt,String phase) {
        for(var watch:watches) {
            if(!watch.rule.active(gt))continue;
            var row=watch.result;
            var actual=read(watch);
            int n=row.get("boundaries").getAsInt();
            if(n==0) {
                row.addProperty("status","PASS");
                row.addProperty("firstGt",gt);
                row.addProperty("firstValue",actual);
            }
            row.addProperty("boundaries",n+1);
            row.addProperty("lastGt",gt);
            row.addProperty("lastValue",actual);
            if(!watch.rule.accepts(actual) && !row.has("firstViolationGt")) {
                row.addProperty("firstViolationGt",gt);
                row.addProperty("phase",phase);
                row.addProperty("observed",actual);
                row.addProperty("status","FAIL");
                failed=true;
            }
        }
    }

    /** At any joint intersection its minimum corner uses a lower bound from a rule on each axis. */
    private void conflicts() {
        var seen = new HashSet<List<Rule>>();
        for (var field : rules.stream().map(Rule::subject).distinct().toList()) {
            var matching = rules.stream().filter(r -> r.subject().equals(field)).toList();
            if (matching.size() < 2) continue;
            for (int x : matching.stream().map(r -> r.area.min.x()).distinct().toList()) {
                var strip=matching.stream().filter(r->r.area.min.x()<=x && r.area.max.x()>=x).toList();
                if(strip.size()<2)continue;
                for (int y : strip.stream().map(r -> r.area.min.y()).distinct().toList()) {
                    var column=strip.stream().filter(r->r.area.min.y()<=y && r.area.max.y()>=y).toList();
                    if(column.size()<2)continue;
                    for (int z : column.stream().map(r -> r.area.min.z()).distinct().toList()) {
                        var corner = new Pos(x,y,z);
                        var overlap=column.stream().filter(r->r.area.contains(corner)).toList();
                        for(int t:overlap.stream().map(Rule::fromGt).distinct().toList()) {
                            var active=overlap.stream().filter(r->r.active(t)).toList();
                            if(active.size()<2 || !seen.add(active))continue;
                            var common=active.getFirst().area;
                            int until=Integer.MAX_VALUE,min=level.getMinY(),max=level.getMaxY();
                            for(var r:active) {
                                common=common.clip(r.area);
                                until=Math.min(until,r.untilGt);
                                min=Math.max(min,r.minY);
                                max=Math.min(max,r.maxY);
                            }
                            var fixed=active.stream().filter(r->r.op.equals("==")).findFirst();
                            boolean impossible=field.equals("height")?min>max:
                                    fixed.isPresent() && fixed.get().allowed.stream().noneMatch(value->
                                            active.stream().allMatch(r->r.accepts(value)));
                            if(impossible)conflicts.add(Json.obj("field",field,"intersection",common,
                                    "fromGt",t,"untilGt",until,"rules",active));
                        }
                    }
                }
            }
        }
    }

    JsonObject report(Scenario plan) {
        var missing=new ArrayList<>(unknown);
        for(var w:watches)if(w.result.get("boundaries").getAsInt()==0)missing.add(w.result);
        String status = failed || !conflicts.isEmpty() ? "FAIL" : missing.isEmpty() ? "PASS" : "UNKNOWN";
        var result=Json.obj("status", status, "seed", level.getSeed(), "minY", level.getMinY(), "maxY", level.getMaxY(),
                "rules", Json.obj("spawnMobs", level.getGameRules().get(GameRules.SPAWN_MOBS),
                        "randomTickSpeed", level.getGameRules().get(GameRules.RANDOM_TICK_SPEED),
                        "difficulty", level.getDifficulty().toString()),
                "chunks", chunks, "conflicts", conflicts, "unknown", missing, "assumptions",
                plan.conditions().has("assumptions") ? plan.conditions().get("assumptions") : Json.obj());
        if(Semantics.isV3(Semantics.revision(plan.dependencies()))) {
            var players=level.getServer().getPlayerList();
            var facts=result.getAsJsonObject("rules");
            facts.addProperty("simulationDistance",players.getSimulationDistance());
            facts.addProperty("viewDistance",players.getViewDistance());
            facts.addProperty("daylightCycle",level.getGameRules().get(GameRules.ADVANCE_TIME));
            facts.addProperty("weatherCycle",level.getGameRules().get(GameRules.ADVANCE_WEATHER));
            facts.addProperty("weather",level.isThundering()?"thunder":level.isRaining()?"rain":"clear");
        }
        return result;
    }
}
