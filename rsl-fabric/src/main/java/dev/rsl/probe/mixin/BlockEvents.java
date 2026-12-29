package dev.rsl.probe.mixin;

import dev.rsl.probe.TimingProbe;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerLevel.class)
abstract class BlockEvents {
    @Inject(method = "tickBlock", at = @At("HEAD"))
    private void rsl$recordDispatch(BlockPos pos, Block block, CallbackInfo callback) {
        TimingProbe.dispatched((ServerLevel) (Object) this, pos, block);
        dev.rsl.engine.Calibration.dispatched((ServerLevel) (Object) this, pos, block);
    }
}
