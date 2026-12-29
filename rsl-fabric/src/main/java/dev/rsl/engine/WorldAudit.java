package dev.rsl.engine;

import com.google.gson.JsonObject;
import dev.rsl.core.BlueprintIO;
import dev.rsl.core.Json;
import dev.rsl.core.Scenario;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Read the private copy before world generation can fill an absent chunk. */
public final class WorldAudit {
    private WorldAudit() {}
    private record Target(String dimension, int x, int z) {}

    public static void inspect(Path report, JsonObject world) throws IOException {
        if (world.getAsJsonArray("overlays").isEmpty() && !world.has("source")) return;
        var targets = new LinkedHashSet<Target>();
        if (world.has("audit")) for (var e : world.getAsJsonArray("audit")) targets.add(Json.GSON.fromJson(e, Target.class));
        var input = Path.of(System.getProperty("rsl.root")).resolve(System.getProperty("rsl.input"));
        if (Files.isRegularFile(input.resolve("scenario.json")) && Files.isRegularFile(input.resolve("candidate.rsbp"))) {
            var scenario = Json.read(input.resolve("scenario.json"), Scenario.class);
            var design = BlueprintIO.read(input.resolve("candidate.rsbp"));
            for (var part : design.parts()) {
                String dimension=dev.rsl.core.Installation.of(design,scenario).dimension(part.id());
                var offset = scenario.mount(part.id()).sub(part.anchor());
                var lo = part.min().add(offset);
                var hi = part.max().add(offset);
                for (int x = lo.x() >> 4; x <= hi.x() >> 4; x++)
                    for (int z = lo.z() >> 4; z <= hi.z() >> 4; z++) targets.add(new Target(dimension, x, z));
            }
        }
        var base = Path.of(world.get("directory").getAsString()).resolve("dimensions");
        var data = new ArrayList<JsonObject>();
        for (var t : targets) {
            var missing = new ArrayList<String>();
            var chunk = read(base, t, "region");
            var entities = read(base, t, "entities");
            var entry = Json.obj("dimension", t.dimension, "x", t.x, "z", t.z);
            var cargo = new ArrayList<String>();
            if (chunk == null) missing.add("region");
            else {
                for (String key : List.of("sections", "block_entities", "block_ticks", "fluid_ticks")) {
                    if (chunk.getList(key).isEmpty()) missing.add(key);
                    else entry.addProperty(key, chunk.getList(key).orElseThrow().size());
                }
                for (String key : List.of("block_states", "biomes")) {
                    boolean found = chunk.getList("sections").stream().flatMap(list -> list.compoundStream()).anyMatch(s -> s.contains(key));
                    if (!found) missing.add(key);
                }
                entry.addProperty("status", chunk.getString("status").orElse("unknown"));
                chunk.getList("block_entities").stream().flatMap(list -> list.compoundStream())
                        .filter(e -> e.contains("Items")).forEach(e -> cargo.add(e.toString()));
            }
            if (entities == null || !entities.contains("Entities")) missing.add("entities");
            else {
                var all = entities.getList("Entities").orElseThrow().compoundStream().toList();
                entry.add("entities", Json.GSON.toJsonTree(all.stream().map(e -> e.getString("id").orElse("unknown")).toList()));
                for (var e : all) if (e.contains("Items")) cargo.add(e.toString());
            }
            entry.add("inventories", Json.GSON.toJsonTree(cargo));
            entry.add("absentRecords", Json.GSON.toJsonTree(missing));
            data.add(entry);
        }
        world.add("sourceChunks", Json.GSON.toJsonTree(data));
        Json.write(report, world);
    }

    private static CompoundTag read(Path base, Target target, String storage) throws IOException {
        var dimension = Identifier.parse(target.dimension);
        var folder = base.resolve(dimension.getNamespace()).resolve(dimension.getPath()).resolve(storage).normalize();
        if (!folder.startsWith(base)) throw new IOException("Invalid dimension " + dimension);
        var path = folder.resolve("r." + (target.x >> 5) + "." + (target.z >> 5) + ".mca");
        if (!Files.isRegularFile(path)) return null;
        var info = new RegionStorageInfo("rsl-copy", ResourceKey.create(Registries.DIMENSION, dimension), storage);
        try (var region = new RegionFile(info, path, folder, false);
             var data = region.getChunkDataInputStream(new ChunkPos(target.x, target.z))) {
            return data == null ? null : NbtIo.read(data);
        }
    }
}
