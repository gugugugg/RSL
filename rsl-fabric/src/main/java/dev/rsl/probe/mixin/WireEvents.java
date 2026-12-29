package dev.rsl.probe.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import dev.rsl.probe.TimingProbe;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LevelChunk.class)
abstract class WireEvents {
    // Observe the committed section write before onPlace can recursively update other cells.
    @Inject(method = "setBlockState", at = @At(value = "INVOKE_ASSIGN", target =
            "Lnet/minecraft/world/level/chunk/LevelChunkSection;setBlockState(IIILnet/minecraft/world/level/block/state/BlockState;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private void rsl$recordWrite(BlockPos pos, BlockState state, int flags, CallbackInfoReturnable<BlockState> result,
                                 @Local(ordinal = 1) BlockState oldState) {
        if (oldState != state) {
            var level = ((LevelChunk) (Object) this).getLevel();
            if (TimingProbe.observing()) TimingProbe.written(level, pos, oldState, state);
            dev.rsl.engine.Calibration.written(level, pos, oldState, state);
        }
    }
}
