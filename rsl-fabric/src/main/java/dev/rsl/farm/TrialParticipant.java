package dev.rsl.farm;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;
import java.io.IOException;
import java.util.Set;

/** Only an explicit single-player GameTest run may substitute a connected player for a declared actor. */
public final class TrialParticipant implements AutoCloseable {
    private static final ThreadLocal<TrialParticipant> BINDING=new ThreadLocal<>();
    private final ServerPlayer client;
    private final ServerLevel origin;
    private final Vec3 position;
    private final GameType mode;
    private final String actor;
    private boolean attached;

    public static TrialParticipant open(ServerPlayer client,String actor) throws IOException {
        if(System.getProperty("fabric.client.gametest")==null || !client.connection.isAcceptingMessages())
            throw new IOException("A connected GameTest client is required");
        var binding=new TrialParticipant(client,actor);
        BINDING.set(binding);
        return binding;
    }
    private TrialParticipant(ServerPlayer client,String actor) {
        this.client=client;
        this.actor=actor;
        origin=client.level();
        position=client.position();
        mode=client.gameMode();
        client.setGameMode(GameType.SPECTATOR);
    }
    public static ServerPlayer attach(ServerLevel level,String alias,Vec3 at) throws IOException {
        var binding=BINDING.get();
        if(binding==null || !alias.equals(binding.actor))return null;
        if(binding.client.level().getServer()!=level.getServer() || binding.attached)
            throw new IOException("Client actor is already bound or on another server");
        var p=binding.client;
        if(!p.teleportTo(level,at.x,at.y,at.z,Set.of(),p.getYRot(),p.getXRot(),false))
            throw new IOException("Client relocation failed "+alias);
        p.setDeltaMovement(Vec3.ZERO);
        p.fallDistance=0;
        binding.attached=true;
        return p;
    }
    public static boolean connected(ServerPlayer p) {
        var active=BINDING.get();
        return active!=null && active.client==p;
    }
    public boolean attached() { return attached; }
    @Override public void close() {
        if(BINDING.get()==this)BINDING.remove();
        client.teleportTo(origin,position.x,position.y,position.z,Set.of(),client.getYRot(),client.getXRot(),false);
        client.setGameMode(mode);
    }
}
