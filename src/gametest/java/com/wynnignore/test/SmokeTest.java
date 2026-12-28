package com.wynnignore.test;

import com.wynnignore.CommandHandler;
import com.wynnignore.IgnoreListManager;
import com.wynnignore.WynnIgnoreMod;
import com.mojang.authlib.GameProfile;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.minecraft.client.player.RemotePlayer;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.network.chat.Component;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Run with `./gradlew runClientGameTest`. Boots a singleplayer world and drives the mod end to end
 * against a fake Wynncraft "/ignore" command on the integrated server. Fails if the mixin hooks,
 * the command queue, the client commands or the name handling break on this Minecraft version.
 */
public class SmokeTest implements FabricClientGameTest {
    // "DISGUISED" in Wynncraft's custom font: each glyph is a PUA char followed by U+DAFF U+DFFF
    private static final String DISGUISED_TAG = "\uE060\uE033\uE038\uE042\uE036\uE044\uE038\uE042\uE034\uE033"
        .replaceAll(".", "$0\uDAFF\uDFFF");

    // Fake Wynncraft: "/ignore <name>" accepts any capitalization and answers with the real one,
    // but "/ignore remove <name>" only works with the exact capitalization.
    private static final List<String> SERVER_PLAYERS = List.of("SmokePlayer", "DisguisedGuy");
    private static final Set<String> serverIgnored = ConcurrentHashMap.newKeySet();

    private static String fakeIgnore(String args) {
        String[] parts = args.split(" ");
        if (parts[0].equals("remove") && parts.length > 1) {
            return serverIgnored.remove(parts[1])
                ? parts[1] + " has been removed from your ignore list"
                : parts[1] + " is not being ignored";
        }
        String name = SERVER_PLAYERS.stream().filter(parts[0]::equalsIgnoreCase).findFirst().orElse(parts[0]);
        serverIgnored.add(name);
        return name + " has been added to your ignore list";
    }

    @Override
    public void runTest(ClientGameTestContext context) {
        // Durations: a bare number is minutes, units may be attached or separated by a space
        expectDuration("5", 5);
        expectDuration("1m", 1);
        expectDuration("1min", 1);
        expectDuration("1minute", 1);
        expectDuration("90 minutes", 90);
        expectDuration("1h", 60);
        expectDuration("1hr", 60);
        expectDuration("1hour", 60);
        expectDuration("2 Hours", 120);
        expectDuration("1d", 1440);
        expectDuration("1day", 1440);
        expectDuration("3 days", 4320);
        expectDuration("1w", 10080);
        expectDuration("1wk", 10080);
        expectDuration("1week", 10080);
        expectDuration("2 weeks", 20160);
        expectDuration("0", -1);
        expectDuration("0h", -1);
        expectDuration("5 mintues", -1);
        expectDuration("1h30m", -1);
        expectDuration("hour", -1);

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(Commands.literal("ignore")
                .then(Commands.argument("args", StringArgument.greedyString())
                    .executes(command -> {
                        command.getSource().sendSystemMessage(Component.literal(fakeIgnore(StringArgument.getString(command, "args"))));
                        return 1;
                    }))));

        try (TestSingleplayerContext world = context.worldBuilder().create()) {
            IgnoreListManager manager = WynnIgnoreMod.getIgnoreListManager();

            // "/ignore list" is answered locally (must not throw)
            send(context, "ignore list");

            // A malformed duration is refused instead of becoming a permanent ignore
            send(context, "ignore smokeplayer 5 mintues");
            context.waitTicks(10);
            expect(context, "Malformed duration was not refused", () -> !manager.isIgnored("SmokePlayer") && serverIgnored.isEmpty());

            // A timed ignore typed in the wrong capitalization is tracked under the server's spelling
            send(context, "ignore smokeplayer 2 hours");
            await(context, "timed ignore to be confirmed", () -> manager.getRemainingMinutes("SmokePlayer") >= 119);
            expect(context, "Server capitalization was not stored", () -> manager.getIgnoredPlayers().contains("SmokePlayer"));

            // When it expires, the automatic unignore has to use that exact capitalization
            context.runOnClient(client -> manager.addTimedIgnore("smokeplayer", 0));
            await(context, "expired ignore to be removed", () -> !manager.isIgnored("SmokePlayer"));
            expect(context, "Auto-unignore did not reach the server with the right capitalization", serverIgnored::isEmpty);

            // Plain "/ignore" then "/unignore", both typed in the wrong capitalization
            send(context, "ignore SMOKEPLAYER");
            await(context, "plain ignore to pick up the server's capitalization", () -> manager.getIgnoredPlayers().contains("SmokePlayer"));
            send(context, "unignore smokeplayer");
            await(context, "unignore to be confirmed", () -> !manager.isIgnored("SmokePlayer"));
            expect(context, "/unignore did not reach the server with the right capitalization", serverIgnored::isEmpty);

            // "/warignore" only exists in dev builds, which is what this test runs in
            boolean hasWarIgnore = context.computeOnClient(client ->
                ClientCommands.getActiveDispatcher().getRoot().getChild("warignore") != null);
            if (hasWarIgnore) {
                world.getServer().runCommand("execute at @a run summon minecraft:text_display ~ ~ ~ {text:\"DisguisedGuy" + DISGUISED_TAG + "\"}");
                // A regular player standing next to us, as other players appear on a real server
                context.runOnClient(client -> {
                    RemotePlayer nearby = new RemotePlayer(client.level, new GameProfile(UUID.randomUUID(), "NearbyGuy"));
                    nearby.setId(Integer.MAX_VALUE); // client-only entity, the server never assigns it one
                    nearby.setPos(client.player.position());
                    client.level.addEntity(nearby);
                });
                context.waitTicks(20);
                send(context, "warignore");
                await(context, "war ignore to be confirmed",
                    () -> manager.isTimedIgnore("NearbyGuy") && manager.isTimedIgnore("DisguisedGuy"));
            }
        }
    }

    private static void send(ClientGameTestContext context, String command) {
        context.runOnClient(client -> client.player.connection.sendCommand(command));
    }

    private static void expect(ClientGameTestContext context, String failure, BooleanSupplier condition) {
        if (!context.computeOnClient(client -> condition.getAsBoolean())) {
            throw new AssertionError(failure);
        }
    }

    /** Waits in real time, because the mod's command delay and timeouts run on the wall clock. */
    private static void await(ClientGameTestContext context, String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!context.computeOnClient(client -> condition.getAsBoolean())) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Timed out waiting for " + what);
            }
            context.waitTicks(2);
        }
    }

    private static void expectDuration(String text, long minutes) {
        long actual = CommandHandler.parseDurationMinutes(text);
        if (actual != minutes) {
            throw new AssertionError("parseDurationMinutes(\"" + text + "\") = " + actual + ", expected " + minutes);
        }
    }
}
