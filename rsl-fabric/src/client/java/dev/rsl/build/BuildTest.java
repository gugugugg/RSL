package dev.rsl.build;

import com.google.gson.*;
import com.mojang.blaze3d.platform.InputConstants;
import dev.rsl.client.RslClient;
import dev.rsl.core.*;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.screenshot.TestScreenshotOptions;
import net.fabricmc.fabric.api.client.gametest.v1.world.TestWorldSave;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.*;

public final class BuildTest implements FabricClientGameTest {
    private final JsonArray log = new JsonArray();
    private Path out;
    private TestServerContext server;
    private ClientGameTestContext test;

    private JsonObject call(String operation,String status) throws IOException {
        var reply = server.computeOnServer(s -> BuildMod.execute(s.getPlayerList().getPlayers().getFirst(),operation));
        log.add(Json.obj("operation",operation,"reply",reply));
        Json.write(out.resolve("commands.json"),log);
        check(reply.get("status").getAsString().equals(status),operation + " expected " + status + " got " + reply);
        return reply;
    }
    private static void check(boolean result,String detail) {
        if (!result) throw new AssertionError(detail);
    }
    private int stones() {
        return server.computeOnServer(s -> s.getPlayerList().getPlayers().getFirst().getInventory().countItem(Items.STONE));
    }
    private boolean stone(int x,int z) {
        return server.computeOnServer(s -> s.overworld().getBlockState(new BlockPos(x,120,z)).is(Blocks.STONE));
    }
    private void guide(Path file,String id,JsonObject planned,String name) throws Exception {
        test.runOnClient(mc -> {
            RslClient.load(file);
            mc.player.connection.sendCommand("rslbuild next "+id);
        });
        test.waitTicks(15);
        Pos actual = test.computeOnClient(mc -> RslClient.buildHintWorld().orElse(null));
        Pos expected = Json.GSON.fromJson(planned.getAsJsonObject("next").get("world"),Pos.class);
        check(expected.equals(actual),"Client guide "+actual+" expected "+expected);
        test.runOnClient(mc -> mc.gui.hud.getChat().clearMessages(false));
        test.waitTicks(3);
        screenshot(name);
    }
    private void screenshot(String name) {
        test.takeScreenshot(TestScreenshotOptions.of(name).disableCounterPrefix().withDestinationDir(out));
    }
    private void capture(String id,String file) throws Exception {
        server.runOnServer(s -> {
            Path folder = s.getWorldPath(LevelResource.ROOT).resolve("rsl/build").resolve(id);
            var ledger = new BuildLedger(folder.resolve("ledger"));
            Json.write(out.resolve(file+".json"),Json.obj("plan",Json.read(folder.resolve("plan.json")),
                    "completed",ledger.completed(),"pending",ledger.pending()));
        });
    }

    @Override public void runTest(ClientGameTestContext context) {
        if (!"construction".equals(System.getProperty("rsl.mode"))) return;
        test = context;
        out = Path.of(System.getProperty("rsl.root"),System.getProperty("rsl.runId")).toAbsolutePath();
        TestWorldSave saved;
        String id, aid, sid;
        JsonObject undo;
        try (var world = test.worldBuilder().create()) {
            saved = world.getWorldSave();
            server = world.getServer();
            Files.createDirectories(out);
            var first = server.computeOnServer(s -> BuildMultiplayer.fixture(s.overworld(),1));
            server.runOnServer(s -> BuildMultiplayer.fixture(s.overworld(),2));
            Path candidate = FabricLoader.getInstance().getConfigDir().resolve("rsl/twin.rsbp");
            Files.copy(Path.of(System.getProperty("rsl.input")),candidate);
            test.waitTicks(20);
            server.runCommand("fill -5 120 -6 12 134 10 minecraft:air");
            server.runCommand("fill -5 119 -6 12 119 10 minecraft:smooth_stone");
            server.runCommand("gamemode creative @a");
            server.runCommand("tp @a 5.5 120 7.5");
            test.waitTicks(25);
            var creative = call("plan twin 4 120 4 creative +Y -X X","PLANNED");
            id = creative.get("placementId").getAsString();
            context.getInput().lookAt(new BlockPos(3,120,3));
            guide(candidate,id,creative,"rotated-plan");
            var complete = call("apply "+id+" 1 32","COMPLETE");
            check(complete.get("changed").getAsInt()==16,"TwinDelay expected 16 placed cells");
            test.waitTicks(10);
            var checked = call("status "+id,"READY");
            check(checked.getAsJsonArray("diff").isEmpty(),"settled circuit mismatch");
            capture(id,"creative");
            screenshot("rotated-built");
            server.runCommand("setblock 2 121 1 minecraft:gold_block");
            undo = call("undo "+id+" 1 32","PRESERVED_EDITS");
            check(server.computeOnServer(s -> s.overworld().getBlockState(new BlockPos(2,121,1)).is(Blocks.GOLD_BLOCK)),
                    "Undo replaced the player's edit");
            check(!undo.getAsJsonArray("preserved").isEmpty(),"No preserved edit recorded");
            server.runCommand("gamemode survival @a");
            server.runCommand("tp @a 0.5 120 2.5");
            server.runCommand("clear @a");
            server.runCommand("item replace entity @a hotbar.0 with minecraft:stone 1");
            test.waitTicks(12);
            var manual = call("plan stone-1 0 120 0 assist","PLANNED");
            aid = manual.get("placementId").getAsString();
            test.getInput().lookAt(new BlockPos(0,119,0));
            guide(first,aid,manual,"survival-guide");
            call("apply "+aid+" 1","ASSIST_ONLY");
            check(stones()==1 && !stone(0,0),"Assist wrote before the player acted");
            test.getInput().pressMouse(InputConstants.MOUSE_BUTTON_RIGHT);
            test.waitTicks(12);
            var done = call("status "+aid,"READY");
            check(stones()==0 && stone(0,0) && done.getAsJsonArray("diff").isEmpty(),"Survival right click did not place the stone");
            screenshot("survival-manual");
            server.runCommand("tp @a 0.5 120 -1.5");
            server.runCommand("give @a minecraft:stone 1");
            test.waitTicks(10);
            var auto = call("plan stone-2 0 120 -4 survival","PLANNED");
            sid = auto.get("placementId").getAsString();
            test.getInput().lookAt(new BlockPos(0,119,-4));
            guide(first.resolveSibling("stone-2.rsbp"),sid,auto,"automatic-guide");
            call("apply "+sid+" 1 2","MISSING_MATERIAL");
            check(stones()==0 && stone(0,-4) && !stone(1,-4),"Unexpected split build");
            capture(sid,"before-disconnect");
        } catch(Exception e) { throw new RuntimeException(e); }
        try (var reopened = saved.open()) {
            server = reopened.getServer();
            test.waitTicks(15);
            check(stones()==0 && stone(0,-4) && !stone(1,-4),"Unexpected state after local server restart");
            call("resume "+sid+" 1 2","MISSING_MATERIAL");
            server.runCommand("give @a minecraft:stone 1");
            test.waitTicks(5);
            call("resume "+sid+" 1 2","COMPLETE");
            check(stones()==0 && stone(0,-4) && stone(1,-4),"Resume did not consume exactly one more stone");
            var repeated = call("resume "+sid+" 1 2","COMPLETE");
            check(repeated.get("changed").getAsInt()==0 && stones()==0,"Repeated charge");
            capture(sid,"survival");
            test.waitTicks(6);
            screenshot("automatic-complete");
            Json.write(out.resolve("execution.json"),Json.obj("status","PASS","mode","construction",
                    "creative",id,"creativeCells",16,"undoPreserved",undo.get("preserved"),
                    "assisted",aid,"assistedInput","Fabric TestInput.pressMouse(RIGHT)",
                    "automatic",sid,"reopenedSave",true,"automaticSupply",2,"remaining",stones(),"repeatChanged",0));
        } catch(Exception e) { throw new RuntimeException(e); }
    }
}
