package dev.rsl.engine.mixin;

import dev.rsl.core.Json;
import dev.rsl.engine.WorldAudit;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestServer;
import net.minecraft.server.WorldLoader;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.WorldGenSettings;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraft.world.level.storage.LevelDataAndDimensions.WorldDataAndGenSettings;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.PrimaryLevelData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

@Mixin(GameTestServer.class)
abstract class WorldLoaderMixin {
    @Unique private static LevelStorageSource.LevelStorageAccess rsl$storage;
    @Unique private static boolean rsl$copied;

    // MinecraftServer first loads game_rules.dat. The optional GameTest preset would
    // overwrite that map in the constructor before the first boundary is observable.
    @ModifyArg(method="<init>", at=@At(value="INVOKE", target="Lnet/minecraft/server/MinecraftServer;<init>("
            +"Ljava/lang/Thread;Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;"
            +"Lnet/minecraft/server/packs/repository/PackRepository;Lnet/minecraft/server/WorldStem;"
            +"Ljava/util/Optional;Ljava/net/Proxy;Lcom/mojang/datafixers/DataFixer;Lnet/minecraft/server/Services;"
            +"Lnet/minecraft/server/level/progress/LevelLoadListener;ZLnet/minecraft/server/notifications/NotificationManager;J)V"),
            index=4)
    private static Optional<GameRules> rsl$keepRules(Optional<GameRules> defaults) {
        return rsl$copied ? Optional.empty() : defaults;
    }

    @Inject(method = "create", at = @At("HEAD"))
    private static void storage(Thread thread, LevelStorageSource.LevelStorageAccess access,
                                PackRepository packs, Optional<String> tests, boolean all, int repeats,
                                CallbackInfoReturnable<GameTestServer> callback) {
        rsl$storage = access;
    }

    @Inject(method = "lambda$create$1", at = @At("HEAD"), cancellable = true)
    private static void load(LevelSettings settings, WorldLoader.DataLoadContext context,
                             CallbackInfoReturnable<WorldLoader.DataLoadOutput<WorldDataAndGenSettings>> result)
            throws IOException {
        var report = Path.of(System.getProperty("rsl.world"));
        var world = Json.read(report);
        WorldAudit.inspect(report, world);
        var stems = context.datapackDimensions().lookupOrThrow(Registries.LEVEL_STEM);
        var lookup = context.datapackWorldRegistries();
        var kind = world.get("kind").getAsString();
        rsl$copied=kind.equals("copy") || kind.equals("backup");
        if (rsl$copied) {
            var tag=rsl$storage.getUnfixedDataTagWithFallback();
            var level = LevelStorageSource.getLevelDataAndDimensions(rsl$storage,
                    tag, LevelStorageSource.readDataConfig(tag), stems, lookup);
            result.setReturnValue(new WorldLoader.DataLoadOutput<>(level.worldDataAndGenSettings(),
                    level.dimensions().dimensionsRegistryAccess()));
            return;
        }
        boolean empty = kind.equals("empty");
        var dimensions = WorldPresets.createNormalWorldDimensions(lookup);
        if (empty) {
            var settingsVoid = new FlatLevelGeneratorSettings(Optional.empty(),
                    lookup.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.THE_VOID), List.of());
            settingsVoid.updateLayers();
            dimensions = dimensions.replaceOverworldGenerator(lookup, new FlatLevelSource(settingsVoid));
        }
        var baked = dimensions.bake(stems);
        var options = new WorldOptions(world.get("seed").getAsLong(), !empty, false);
        var data = new PrimaryLevelData(settings, baked.specialWorldProperty(), baked.lifecycle());
        result.setReturnValue(new WorldLoader.DataLoadOutput<>(new WorldDataAndGenSettings(data,
                new WorldGenSettings(options, dimensions)), baked.dimensionsRegistryAccess()));
    }
}
