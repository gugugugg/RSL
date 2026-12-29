package dev.rsl.core;

import com.google.gson.JsonObject;
import java.util.*;

public record Blueprint(String candidateId, String designId, String profileId, String name,
                        List<Part> parts, List<Cell> cells, List<Port> ports,
                        List<JsonObject> entities, List<JsonObject> blockEntities, JsonObject metadata) {
    public static final String MAIN = "main";
    public static final String RESERVED = "rsl:reserve";
    public static final String AIR = "minecraft:air";

    public record Part(String id, String dimension, Pos anchor, Pos min, Pos max, Pos runMin, Pos runMax) {}
    public record Source(String file, int line, int column, int start, int end,
                         String path, String reason, List<String> chain) {
        public Source { chain = List.copyOf(chain); }
    }
    public record Cell(String part, Pos pos, String block, Map<String,String> state,
                       String owner, Map<String,Source> sources) {
        public Cell { state = Map.copyOf(state); sources = Map.copyOf(sources); }
        public Source origin() { return sources.get("block"); }
        public boolean material() { return !AIR.equals(block) && !RESERVED.equals(block); }
    }
    /** A physical lane keeps its declaration and logical index through placement and exposure. */
    public record Port(String name, String direction, String type, String part,
                       Pos pos, String face, String owner, String aggregate, Integer lane, boolean readonly) {
        public Port(String name, String direction, String type, String part, Pos pos, String face, String owner) {
            this(name,direction,type,part,pos,face,owner,null,null,false);
        }
        public Port(String name, String direction, String type, String part, Pos pos, String face, String owner,
                    String aggregate, Integer lane) {
            this(name,direction,type,part,pos,face,owner,aggregate,lane,false);
        }
        public Pos outside() { return pos.add(Pos.dir(face)); }
    }
    public Blueprint {
        parts = List.copyOf(parts);
        cells = List.copyOf(cells);
        ports = List.copyOf(ports);
        entities = List.copyOf(entities);
        blockEntities = List.copyOf(blockEntities);
        Objects.requireNonNull(metadata);
    }
    public Optional<Cell> cell(String part, Pos pos) {
        return cells.stream().filter(c -> c.part.equals(part) && c.pos.equals(pos)).findFirst();
    }
    public Port port(String key) {
        return ports.stream().filter(p -> p.name.equals(key)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown port " + key));
    }
    public Part part(String key) {
        return parts.stream().filter(p -> p.id.equals(key)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown part " + key));
    }
}
