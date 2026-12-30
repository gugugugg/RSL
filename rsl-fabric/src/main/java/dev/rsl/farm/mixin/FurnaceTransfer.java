package dev.rsl.farm.mixin;

import dev.rsl.farm.TrialHistory;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(AbstractFurnaceBlockEntity.class)
abstract class FurnaceTransfer {
    private static final String FUEL="Lnet/minecraft/world/level/block/entity/AbstractFurnaceBlockEntity;consumeFuel(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/NonNullList;Lnet/minecraft/world/item/ItemStack;)V";
    private static final String BURN="Lnet/minecraft/world/level/block/entity/AbstractFurnaceBlockEntity;burn(Lnet/minecraft/core/NonNullList;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemStack;)V";
    @Inject(method="serverTick",at=@At(value="INVOKE",target=FUEL))
    private static void rsl$beforeFuel(ServerLevel level,BlockPos pos,BlockState block,
                                       AbstractFurnaceBlockEntity furnace,CallbackInfo callback) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.furnace(level,pos,furnace,"fuel",true);
    }
    @Inject(method="serverTick",at=@At(value="INVOKE",target=FUEL,shift=At.Shift.AFTER))
    private static void rsl$afterFuel(ServerLevel level,BlockPos pos,BlockState block,
                                      AbstractFurnaceBlockEntity furnace,CallbackInfo callback) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.furnace(level,pos,furnace,"fuel",false);
    }
    @Inject(method="serverTick",at=@At(value="INVOKE",target=BURN))
    private static void rsl$beforeBurn(ServerLevel level,BlockPos pos,BlockState block,
                                       AbstractFurnaceBlockEntity furnace,CallbackInfo callback) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.furnace(level,pos,furnace,"ingredient",true);
    }
    @Inject(method="serverTick",at=@At(value="INVOKE",target=BURN,shift=At.Shift.AFTER))
    private static void rsl$afterBurn(ServerLevel level,BlockPos pos,BlockState block,
                                      AbstractFurnaceBlockEntity furnace,CallbackInfo callback) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.furnace(level,pos,furnace,"ingredient",false);
    }
    @Inject(method="serverTick",at=@At("HEAD"))
    private static void rsl$before(ServerLevel level,BlockPos pos,BlockState block,
                                   AbstractFurnaceBlockEntity furnace,CallbackInfo callback) {
        TrialHistory.furnace(level,pos,furnace,true);
    }

    @Inject(method="serverTick",at=@At("RETURN"))
    private static void rsl$after(ServerLevel level,BlockPos pos,BlockState block,
                                  AbstractFurnaceBlockEntity furnace,CallbackInfo callback) {
        TrialHistory.furnace(level,pos,furnace,false);
    }
}
