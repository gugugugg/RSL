package dev.rsl.farm.mixin;

import dev.rsl.farm.TrialHistory;
import net.minecraft.core.Direction;
import net.minecraft.core.dispenser.BlockSource;
import net.minecraft.core.dispenser.DropItemDispenseBehavior;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(DropItemDispenseBehavior.class)
abstract class EjectedItem {
    private static final String SPAWN="spawnItem(Lnet/minecraft/core/dispenser/BlockSource;Lnet/minecraft/world/item/ItemStack;)Lnet/minecraft/core/Direction;";
    @Inject(method=SPAWN,at=@At("HEAD"))
    private static void rsl$begin(BlockSource source,ItemStack stack,CallbackInfoReturnable<Direction> callback) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.ejecting(source,true);
    }
    @Inject(method=SPAWN,at=@At("RETURN"))
    private static void rsl$end(BlockSource source,ItemStack stack,CallbackInfoReturnable<Direction> callback) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.ejecting(source,false);
    }
}
