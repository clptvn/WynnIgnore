package com.wynnignore.test;

import com.wynnignore.IgnoreListManager;
import com.wynnignore.WynnIgnoreMod;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.text.Text;

import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Run with `./gradlew runClientGameTest`. Boots a singleplayer world and drives the mod end to end,
 * with the integrated server standing in for Wynncraft's confirmation messages. Fails if the mixin
 * hooks, the command queue or the client commands break on this Minecraft version.
 */
public class SmokeTest implements FabricClientGameTest {
    // "DISGUISED" in Wynncraft's custom font: each glyph is a PUA char followed by U+DAFF U+DFFF
    private static final String DISGUISED_TAG = "\uE060\uE033\uE038\uE042\uE036\uE044\uE038\uE042\uE034\uE033"
        .replaceAll(".", "$0\uDAFF\uDFFF");

    @Override
    public void runTest(ClientGameTestContext context) {
        try (TestSingleplayerContext world = context.worldBuilder().create()) {
            IgnoreListManager manager = WynnIgnoreMod.getIgnoreListManager();

            // "/ignore list" is answered locally (must not throw)
            context.runOnClient(client -> client.player.networkHandler.sendChatCommand("ignore list"));

            // "/ignore <player> <minutes>" is intercepted, queued, and tracked once the server confirms
            context.runOnClient(client -> client.player.networkHandler.sendChatCommand("ignore SmokePlayer 5"));
            confirm(context, world, "SmokePlayer has been added to your ignore list", () -> manager.isTimedIgnore("SmokePlayer"));

            // "/unignore <player>" is a client command that goes through the same queue
            context.runOnClient(client -> client.player.networkHandler.sendChatCommand("unignore SmokePlayer"));
            confirm(context, world, "SmokePlayer has been removed from your ignore list", () -> !manager.isIgnored("SmokePlayer"));

            // "/warignore" only exists in dev builds, which is what this test runs in
            boolean hasWarIgnore = context.computeOnClient(client ->
                ClientCommandManager.getActiveDispatcher().getRoot().getChild("warignore") != null);
            if (hasWarIgnore) {
                world.getServer().runCommand("execute at @a run summon minecraft:text_display ~ ~ ~ {text:\"DisguisedGuy" + DISGUISED_TAG + "\"}");
                context.waitTicks(20);
                context.runOnClient(client -> client.player.networkHandler.sendChatCommand("warignore"));
                confirm(context, world, "DisguisedGuy has been added to your ignore list", () -> manager.isTimedIgnore("DisguisedGuy"));
            }
        }
    }

    /** Plays the Wynncraft server: repeats its confirmation line until the mod has reacted to it. */
    private static void confirm(ClientGameTestContext context, TestSingleplayerContext world, String serverMessage, BooleanSupplier done) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!context.computeOnClient(client -> done.getAsBoolean())) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Mod never reacted to: " + serverMessage);
            }
            world.getServer().runOnServer(server -> server.getPlayerManager().broadcast(Text.literal(serverMessage), false));
            context.waitTicks(5);
        }
    }
}
