package dev.rsl.engine;

import dev.rsl.core.Blueprint;
import dev.rsl.core.Pos;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import java.util.Map;

/** Resolve the named properties in a physical section against the active registry. */
public final class NativeBlocks {
    private NativeBlocks() {}

    /** Read a resident chunk without issuing a new ticket during scripted unloading. */
    static LevelChunk resident(ServerLevel level, BlockPos p) {
        int x = p.getX() >> 4, z = p.getZ() >> 4;
        var chunks = level.getChunkSource();
        return chunks.hasChunk(x, z) ? chunks.getChunkNow(x, z) : null;
    }

    public static BlockState decode(Blueprint.Cell cell) {
        return decode(cell.block(), cell.state());
    }

    public static BlockState decode(String id, Map<String, String> properties) {
        var block = BuiltInRegistries.BLOCK.getOptional(Identifier.parse(id))
                .orElseThrow(() -> new IllegalArgumentException("Missing block " + id));
        return withProperties(block.defaultBlockState(),properties);
    }
    static BlockState withProperties(BlockState state,Map<String,String> properties) {
        var block=state.getBlock();
        var id=BuiltInRegistries.BLOCK.getKey(block);
        for (var entry : properties.entrySet()) {
            var property = block.getStateDefinition().getProperty(entry.getKey());
            if (property == null) throw new IllegalArgumentException("Unknown " + id + "." + entry.getKey());
            state = set(state, property, entry.getValue());
        }
        return state;
    }

    private static <T extends Comparable<T>> BlockState set(BlockState state, Property<T> property, String value) {
        return state.setValue(property, property.getValue(value).orElseThrow(() ->
                new IllegalArgumentException("Invalid " + state.getBlock() + "." + property.getName() + "=" + value)));
    }

    public static BlockPos blockPos(Pos p) { return new BlockPos(p.x(), p.y(), p.z()); }
    public static Pos pos(BlockPos p) { return new Pos(p.getX(), p.getY(), p.getZ()); }
}
