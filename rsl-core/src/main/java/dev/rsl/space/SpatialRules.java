package dev.rsl.space;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import dev.rsl.profile.TargetProfile;

import java.util.Collection;
import java.util.HashMap;
import java.util.Set;

/** Rules evaluated on the final physical cells, after parents can supply supports or paired parts. */
public final class SpatialRules {
    private SpatialRules() {}
    private record Address(String part, Pos pos) {}
    public record Issue(String code, Blueprint.Cell cell, String detail) {}

    public record ExternalSupport(String part,Pos pos,Pos outside) {}

    public static boolean needsSupport(TargetProfile profile,Blueprint.Cell cell,Pos offset) {
        if(!cell.material())return false;
        if(profile.supportOffset(cell.block(),cell.state()).filter(offset::equals).isPresent())return true;
        String shape=cell.state().get("shape");
        return shape!=null && shape.startsWith("ascending_") && cell.block().endsWith("rail")
                && Pos.dir(shape.substring("ascending_".length())).equals(offset);
    }

    public static Issue validateStructure(TargetProfile profile, Collection<Blueprint.Cell> cells) {
        return validateStructure(profile,cells,Set.of());
    }

    /** A declared test fixture may supply exactly one missing face of one installed cell. */
    public static Issue validateStructure(TargetProfile profile, Collection<Blueprint.Cell> cells,
                                          Set<ExternalSupport> fixtures) {
        var placed = new HashMap<Address, Blueprint.Cell>();
        for (var c : cells) if (c.material()) placed.put(new Address(c.part(), c.pos()), c);
        for (var c : cells) {
            if (!c.material()) continue;
            var offset = profile.supportOffset(c.block(), c.state());
            if (offset.isPresent()) {
                var issue=support(placed,profile,c,offset.get(),fixtures);
                if(issue!=null)return issue;
            }
            String shape=c.state().get("shape");
            if(shape!=null && shape.startsWith("ascending_") && c.block().endsWith("rail")) {
                var issue=support(placed,profile,c,Pos.dir(shape.substring("ascending_".length())),fixtures);
                if(issue!=null)return issue;
            }
            var neighbor=profile.partnerOffset(c.block(),c.state());
            if(neighbor.isPresent()) {
                Pos at=c.pos().add(neighbor.get());
                var mate=placed.get(new Address(c.part(),at));
                if(mate==null || !c.block().equals(mate.block()) ||
                        !profile.partnerOffset(mate.block(),mate.state()).orElseThrow().equals(neighbor.get().scale(-1)))
                    return new Issue("PARTNER",c,"Missing matching half at "+at.key());
                for(String property:new String[]{"facing","hinge","open","powered","occupied"}) {
                    if(!java.util.Objects.equals(c.state().get(property),mate.state().get(property)))
                        return new Issue("PARTNER",c,"Incompatible "+property+" at "+at.key());
                }
            }
            String side=c.state().get("type");
            if(("left".equals(side) || "right".equals(side)) && c.block().endsWith("chest")) {
                Pos front=Pos.dir(c.state().get("facing"));
                Pos at=c.pos().add(front.cross(Pos.dir("+Y")).scale(side.equals("left")?1:-1));
                var mate=placed.get(new Address(c.part(),at));
                if(mate==null || !c.block().equals(mate.block()) ||
                        !c.state().get("facing").equals(mate.state().get("facing")) ||
                        !(side.equals("left")?"right":"left").equals(mate.state().get("type")))
                    return new Issue("PARTNER",c,"Missing paired chest at "+at.key());
            }
            boolean head=c.block().equals("minecraft:piston_head");
            if(head || piston(c) && "true".equals(c.state().get("extended"))) {
                Pos at=c.pos().add(Pos.dir(c.state().get("facing")).scale(head?-1:1));
                var mate=placed.get(new Address(c.part(),at));
                var shaft=head?mate:c;
                var cap=head?c:mate;
                if(shaft==null || cap==null || !piston(shaft) || !"true".equals(shaft.state().get("extended"))
                        || !cap.block().equals("minecraft:piston_head")
                        || !shaft.state().get("facing").equals(cap.state().get("facing"))
                        || !cap.state().get("type").equals(shaft.block().equals("minecraft:piston")?"normal":"sticky"))
                    return new Issue("PARTNER",c,"An extended piston needs a matching head and base at "+at.key());
            }
        }
        return null;
    }

    private static boolean piston(Blueprint.Cell cell) {
        return cell.block().equals("minecraft:piston") || cell.block().equals("minecraft:sticky_piston");
    }

    /** Reject known missing faces. Profile WORLD and UNSUPPORTED rules are still
     * recorded by the compiler for checks against the installed native shapes. */
    private static Issue support(HashMap<Address,Blueprint.Cell> placed,TargetProfile profile,Blueprint.Cell c,Pos offset,
                                 Set<ExternalSupport> fixtures) {
        var at=c.pos().add(offset);
        var base=placed.get(new Address(c.part(),at));
        if(base==null && fixtures.contains(new ExternalSupport(c.part(),c.pos(),at)))return null;
        if(base==null)return new Issue("SUPPORT",c,"Missing support at "+at.key());
        var info=profile.blockInfo(base.block());
        boolean unavailable=switch(info.support()) {
            case "below","wall","face","door","fluid" -> true;
            default -> Set.of("minecraft:air","minecraft:cave_air","minecraft:void_air",
                    "minecraft:ladder","minecraft:vine","minecraft:tripwire","minecraft:structure_void").contains(base.block());
        };
        if(info.placement().equals("slab")) {
            String half=base.state().get("type");
            // For an ascending rail the higher support is the top of the side block.
            boolean rise=c.block().endsWith("rail") && offset.y()==0;
            unavailable=!half.equals("double") && !(half.equals("top") && (offset.y()<0 || rise))
                    && !(half.equals("bottom") && offset.y()>0);
        }
        if(unavailable)return new Issue("SUPPORT",c,base.block()+" has no support face at "+at.key());
        return null;
    }

    /** Known travel of the head. A pushed load requires a separate world-dependent sweep. */
    public static Region motionEnvelope(Blueprint.Cell cell) {
        if (!cell.block().equals("minecraft:piston") && !cell.block().equals("minecraft:sticky_piston"))
            return Region.EMPTY;
        Pos head = cell.pos().add(Pos.dir(cell.state().get("facing")));
        return Region.box(head,head);
    }

    /** Blocks which can lie in an entity's body or travel path without obstructing it. */
    public static boolean traversable(TargetProfile profile,Blueprint.Cell cell) {
        if(!cell.material())return Blueprint.AIR.equals(cell.block());
        return cell.block().endsWith("rail")
                || profile!=null && "fluid".equals(profile.blockInfo(cell.block()).support())
                || Set.of("minecraft:redstone_wire","minecraft:torch","minecraft:wall_torch",
                "minecraft:redstone_torch","minecraft:redstone_wall_torch","minecraft:tripwire").contains(cell.block());
    }

    public static boolean shareable(TargetProfile profile,Blueprint.Cell cell) {
        if(!cell.material())return Blueprint.AIR.equals(cell.block());
        var info=profile.blockInfo(cell.block());
        if(info.blockEntity() || !info.support().equals("none") || cell.block().equals("minecraft:redstone_block"))
            return false;
        if(info.rules().get("state")!=TargetProfile.Rule.STATIC)return false;
        return info.properties().keySet().stream().allMatch(Set.of("axis","waterlogged","type","half","shape","facing")::contains)
                && !cell.state().containsKey("facing") && !"true".equals(cell.state().get("waterlogged"))
                && !cell.state().containsKey("half");
    }

    public static JsonObject transformBlockEntity(JsonObject original,Transform transform) {
        var result=original.deepCopy();
        var pos=transform.at(Json.GSON.fromJson(original.get("pos"),Pos.class));
        result.add("pos",Json.GSON.toJsonTree(pos));
        var data=result.getAsJsonObject("nbt");
        if(data!=null) {
            if(data.has("x"))data.addProperty("x",pos.x());
            if(data.has("y"))data.addProperty("y",pos.y());
            if(data.has("z"))data.addProperty("z",pos.z());
            if(data.has("facing") && data.get("facing").isJsonPrimitive() && data.get("facing").getAsJsonPrimitive().isString())
                data.addProperty("facing",face(transform.direction(data.get("facing").getAsString())));
        }
        return result;
    }

    private static String face(String axis) {
        return switch(axis) {
            case "+X" -> "east"; case "-X" -> "west";
            case "+Y" -> "up"; case "-Y" -> "down";
            case "+Z" -> "south"; case "-Z" -> "north";
            default -> throw new IllegalArgumentException("Unknown axis "+axis);
        };
    }

    public static JsonObject transformEntity(JsonObject original, Transform transform) {
        var entity = original.deepCopy();
        var pos = entity.getAsJsonObject("pos");
        var xyz = transform.point(coordinate(pos,"x"), coordinate(pos,"y"), coordinate(pos,"z"));
        entity.add("pos", Json.obj("x",xyz[0],"y",xyz[1],"z",xyz[2]));
        for(var key:java.util.List.of("travel","clearance"))if(entity.has(key)) {
            var area=Json.GSON.fromJson(entity.get(key),Region.class);
            entity.add(key,Json.GSON.toJsonTree(area.transform(transform)));
        }
        var data = entity.getAsJsonObject("nbt");
        if (data.has("velocity")) {
            var v = data.getAsJsonObject("velocity");
            var result = transform.velocity(coordinate(v,"x"),coordinate(v,"y"),coordinate(v,"z"));
            data.add("velocity",Json.obj("x",result[0],"y",result[1],"z",result[2]));
        }
        if (data.has("yaw") || data.has("pitch")) {
            double yaw = data.has("yaw") ? Math.toRadians(coordinate(data,"yaw")) : 0;
            double pitch = data.has("pitch") ? Math.toRadians(coordinate(data,"pitch")) : 0;
            var facing = transform.velocity(-Math.sin(yaw)*Math.cos(pitch),-Math.sin(pitch),Math.cos(yaw)*Math.cos(pitch));
            data.addProperty("yaw",angle(Math.atan2(-facing[0],facing[2])));
            data.addProperty("pitch",angle(Math.atan2(-facing[1],Math.hypot(facing[0],facing[2]))));
        }
        return entity;
    }

    private static double angle(double radians) {
        double degrees=Math.toDegrees(radians);
        var nominal=Math.rint(degrees/90)*90;
        return Math.abs(degrees-nominal)<1e-12?(nominal==0?0:nominal):degrees;
    }

    private static double coordinate(JsonObject obj, String key) {
        return obj.get(key).getAsDouble();
    }

    /** The position is the center of the entity's bottom face. Its height stays world-vertical. */
    public static Region entityBounds(JsonObject entity) {
        var center = entity.getAsJsonObject("pos");
        double x = coordinate(center,"x"), y = coordinate(center,"y"), z = coordinate(center,"z");
        double r = coordinate(entity,"width") / 2.0, h = coordinate(entity,"height");
        return Region.occupied(x-r,y,z-r,x+r,y+h,z+r);
    }

    public static void validateInventory(TargetProfile profile, String item, int count, JsonObject components) {
        var defaults = profile.itemInfo(item);
        var registry = profile.registry("minecraft:data_component_type");
        for (String key : components.keySet()) {
            if (!registry.contains(key)) throw new IllegalArgumentException("Unknown item component " + key);
        }
        int limit = integer(components, "minecraft:max_stack_size", defaults.maxStackSize());
        int durability = integer(components, "minecraft:max_damage",
                defaults.components().getOrDefault("minecraft:max_damage",Json.GSON.toJsonTree(0)).getAsInt());
        int damage = integer(components,"minecraft:damage",0);
        if (limit < 1 || limit > 99 || (durability>0 && limit!=1) || count < 1 || count > limit)
            throw new IllegalArgumentException(item+" count "+count+" exceeds applicable stack range 1.."+limit);
        if (damage < 0 || damage > durability || (components.has("minecraft:max_damage") && durability <= 0))
            throw new IllegalArgumentException("Invalid durability for "+item);
    }

    private static int integer(JsonObject components, String key, int fallback) {
        JsonElement entry = components.get(key);
        if (entry == null) return fallback;
        if (!entry.isJsonPrimitive() || !entry.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException("Expected integer for "+key);
        try { return entry.getAsBigDecimal().intValueExact(); }
        catch (ArithmeticException e) { throw new IllegalArgumentException("Expected integer for "+key,e); }
    }
}
