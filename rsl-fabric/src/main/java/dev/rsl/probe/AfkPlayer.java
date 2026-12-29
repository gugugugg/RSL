package dev.rsl.probe;

import com.mojang.authlib.GameProfile;
import io.netty.channel.ChannelFutureListener;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.GameType;

import java.util.UUID;
import java.util.List;

/** Local experiment only. There is no socket, external login or client command stream. */
public final class AfkPlayer {
    private static final GameProfile PROFILE = new GameProfile(
            UUID.fromString("c9fe40a8-eb39-46ca-b0a7-272e95e889ba"), "RslAfk");

    public static ServerPlayer attach(ServerLevel level, double x, double y, double z) {
        return attach(level, x, y, z, PROFILE);
    }

    public static ServerPlayer attach(ServerLevel level, double x, double y, double z, GameProfile profile) {
        var server = level.getServer();
        var player = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
        new ServerGamePacketListenerImpl(server, new Connection(PacketFlow.SERVERBOUND),
                player, CommonListenerCookie.createInitial(profile, false)) {
            @Override
            public void send(Packet<?> packet, ChannelFutureListener callback) {
                // Discard outgoing view updates for this clientless player.
            }
        };
        player.snapTo(x, y, z, 0, 0);
        server.getPlayerList().broadcastAll(ClientboundPlayerInfoUpdatePacket.createPlayerInitializing(List.of(player)));
        level.addNewPlayer(player);
        player.setGameMode(GameType.SURVIVAL);
        return player;
    }
}
