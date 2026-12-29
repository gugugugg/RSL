package dev.rsl.yard;

import net.fabricmc.api.ModInitializer;
import net.minecraft.core.*;
import net.minecraft.core.registries.*;
import net.minecraft.resources.*;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.*;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.*;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.phys.BlockHitResult;

/** A switchable 12-strength source and an inventory item. Neither uses a construction API. */
public final class YardDevices implements ModInitializer {
    public static final BooleanProperty ENABLED=BooleanProperty.create("enabled");
    public static final class Emitter extends Block {
        Emitter(Properties properties) {
            super(properties);
            registerDefaultState(stateDefinition.any().setValue(ENABLED,false));
        }
        @Override protected void createBlockStateDefinition(StateDefinition.Builder<Block,BlockState> state) {
            state.add(ENABLED);
        }
        @Override protected boolean isSignalSource(BlockState state) { return true; }
        @Override protected int getSignal(BlockState state,BlockGetter level,BlockPos pos,Direction direction) {
            return state.getValue(ENABLED)?12:0;
        }
        @Override protected InteractionResult useWithoutItem(BlockState state,Level level,BlockPos pos,Player player,BlockHitResult hit) {
            if (!level.isClientSide()) level.setBlockAndUpdate(pos,state.cycle(ENABLED));
            return InteractionResult.SUCCESS;
        }
    }
    private static Identifier id(String name) { return Identifier.fromNamespaceAndPath("rsl_yard",name); }
    private static void registerBlock(String name,boolean source) {
        var key=ResourceKey.create(Registries.BLOCK,id(name));
        var settings=BlockBehaviour.Properties.of().strength(1.0F).setId(key);
        var block=Registry.register(BuiltInRegistries.BLOCK,key,source?new Emitter(settings):new Block(settings));
        var item=ResourceKey.create(Registries.ITEM,id(name));
        Registry.register(BuiltInRegistries.ITEM,item,new BlockItem(block,new Item.Properties().setId(item).useBlockDescriptionPrefix()));
    }
    private static void gauge() {
        var key=ResourceKey.create(Registries.ITEM,id("gauge"));
        var settings=new Item.Properties().setId(key).rarity(Rarity.RARE).stacksTo(Integer.getInteger("rslYard.capacity",24));
        Registry.register(BuiltInRegistries.ITEM,key,new Item(settings));
    }
    @Override public void onInitialize() {
        if (Boolean.getBoolean("rslYard.reverse")) {
            gauge();
            registerBlock("spacer",false);
            registerBlock("emitter",true);
        } else {
            registerBlock("emitter",true);
            registerBlock("spacer",false);
            gauge();
        }
    }
}

