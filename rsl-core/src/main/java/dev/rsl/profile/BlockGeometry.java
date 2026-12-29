package dev.rsl.profile;

import dev.rsl.core.Pos;
import dev.rsl.profile.TargetProfile.BlockInfo;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;

final class BlockGeometry {
    private static final Pos UP = Pos.dir("up");
    private static final Pos DOWN = Pos.dir("down");

    private BlockGeometry() {}

    static Map<String, String> transform(String id, BlockInfo info, Map<String, String> full,
                                         UnaryOperator<Pos> direction) {
        Pos up = direction.apply(UP);
        boolean invert=up.equals(DOWN) && (info.placement().equals("slab") || id.endsWith("_stairs") || id.endsWith("_trapdoor"));
        if (up.equals(UP) || invert) {
            Pos x = direction.apply(Pos.dir("+X"));
            Pos z = direction.apply(Pos.dir("+Z"));
            int turns = switch (z.axis()) {
                case "+Z" -> 0;
                case "-X" -> 1;
                case "-Z" -> 2;
                case "+X" -> 3;
                default -> throw invalid(id, up);
            };
            var rotated=horizontal(id,info,full,turns,x.cross(UP).dot(z)<0);
            if(!invert)return rotated;
            var result=new LinkedHashMap<>(rotated);
            String key=info.placement().equals("slab")?"type":"half";
            if("bottom".equals(result.get(key)))result.put(key,"top");
            else if("top".equals(result.get(key)))result.put(key,"bottom");
            return Map.copyOf(result);
        }

        // Horizontal-only blocks cannot be rescued by rotating their facing back onto the floor.
        if (info.rules().get("transform") != TargetProfile.Rule.STATIC) throw invalid(id, up);
        if (full.isEmpty() && (info.support().equals("none") || id.equals("minecraft:redstone_block"))) return full;
        var result = new LinkedHashMap<>(full);
        if (full.containsKey("axis") && info.properties().get("axis").size() == 3) {
            Pos vector = direction.apply(Pos.dir("+" + full.get("axis").toUpperCase(java.util.Locale.ROOT)));
            result.put("axis", vector.x() != 0 ? "x" : vector.y() != 0 ? "y" : "z");
        } else if (full.containsKey("facing") && info.properties().get("facing").size() == 6) {
            result.put("facing", face(direction.apply(Pos.dir(full.get("facing")))));
        } else if (info.support().equals("face")) {
            Pos facing = Pos.dir(full.get("facing"));
            Pos normal = support(info, full).orElseThrow().scale(-1);
            Pos mapped = direction.apply(normal);
            Pos along = direction.apply(normal.y() == 0 ? UP : facing);
            if (mapped.y() == 0) {
                // Wall states have no roll field. Only the upright orientation round-trips.
                if (!along.equals(UP)) throw invalid(id, up);
                result.put("face", "wall");
                result.put("facing", face(mapped));
            } else {
                result.put("face", mapped.y() > 0 ? "floor" : "ceiling");
                result.put("facing", face(along));
            }
        } else {
            throw invalid(id, up);
        }
        return Map.copyOf(result);
    }

    static Map<String, String> horizontal(String id, BlockInfo info, Map<String, String> full,
                                          int quarterTurns, boolean mirrorX) {
        int turns = Math.floorMod(quarterTurns, 4);
        if (turns == 0 && !mirrorX) return full;
        if (info.rules().get("transform") != TargetProfile.Rule.STATIC) {
            throw new IllegalArgumentException("No block transform adapter for " + id);
        }

        // Match the mixed-radix ordering used by ProfileExporter, independent of JSON map ordering.
        var names = info.properties().keySet().stream().sorted().toList();
        int index = 0;
        for (var name : names) {
            var values = info.properties().get(name);
            index = index * values.size() + values.indexOf(full.get(name));
        }
        if (mirrorX && !info.mirrorX().isEmpty()) index = info.mirrorX().get(index);
        if (!info.rotateY().isEmpty()) {
            for (int i = 0; i < turns; i++) index = info.rotateY().get(index);
        }
        var result = new LinkedHashMap<String, String>();
        for (var name : names.reversed()) {
            var values = info.properties().get(name);
            result.put(name, values.get(index % values.size()));
            index /= values.size();
        }
        // The vanilla single-block mirror table changes the facing of a chest,
        // but a reflection also reverses the left/right roles of its two holders.
        if(mirrorX && info.properties().getOrDefault("type",java.util.List.of()).contains("single")
                && info.properties().get("type").contains("left") && info.properties().get("type").contains("right")) {
            if("left".equals(full.get("type")))result.put("type","right");
            if("right".equals(full.get("type")))result.put("type","left");
        }
        return Map.copyOf(result);
    }

    static Optional<Pos> support(BlockInfo info, Map<String, String> s) {
        return switch (info.support()) {
            case "below" -> Optional.of(DOWN);
            case "door" -> "upper".equals(s.get("half"))?Optional.empty():Optional.of(DOWN);
            case "wall" -> Optional.of(Pos.dir(s.get("facing")).scale(-1));
            case "face" -> Optional.of(switch (s.get("face")) {
                case "ceiling" -> UP;
                case "floor" -> DOWN;
                case "wall" -> Pos.dir(s.get("facing")).scale(-1);
                default -> throw new IllegalArgumentException("Unknown attachment: " + s);
            });
            default -> Optional.empty();
        };
    }

    private static String face(Pos vector) {
        return switch (vector.axis()) {
            case "+X" -> "east";
            case "-X" -> "west";
            case "+Y" -> "up";
            case "-Y" -> "down";
            case "+Z" -> "south";
            case "-Z" -> "north";
            default -> throw new IllegalArgumentException("Unknown direction " + vector);
        };
    }

    private static IllegalArgumentException invalid(String id, Pos up) {
        return new IllegalArgumentException("Unsupported orientation for " + id + " with local up " + up.axis());
    }
}
