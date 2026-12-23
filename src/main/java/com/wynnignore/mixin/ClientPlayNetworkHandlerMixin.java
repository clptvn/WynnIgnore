package com.wynnignore.mixin;

import com.wynnignore.CommandHandler;
import com.wynnignore.IgnoreListManager;
import com.wynnignore.WynnIgnoreMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.network.chat.Component;
import net.minecraft.ChatFormatting;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Arrays;
import java.util.Set;

@Mixin(ClientPacketListener.class)
public class ClientPlayNetworkHandlerMixin {

    @Inject(method = "handleSystemChat", at = @At("HEAD"))
    private void onGameMessage(ClientboundSystemChatPacket packet, CallbackInfo ci) {
        // This method first runs on the network thread, which hands the packet to the game thread and
        // bails out; it then runs again there. Only act on that second call, so the ignore list and
        // the chat are never touched from two threads at once.
        if (!Minecraft.getInstance().isSameThread() || packet.content() == null) {
            return;
        }
        String message = packet.content().getString();
        if (message != null) {
            CommandHandler.onChatMessage(message);
        }
    }

    @Inject(method = "sendCommand", at = @At("HEAD"), cancellable = true)
    private void onSendChatCommand(String command, CallbackInfo ci) {
        // Check if this is an /ignore command
        if (!command.toLowerCase().startsWith("ignore ") && !command.equalsIgnoreCase("ignore")) {
            return;
        }

        IgnoreListManager manager = WynnIgnoreMod.getIgnoreListManager();
        Minecraft client = Minecraft.getInstance();

        if (manager == null) {
            return;
        }

        // Parse the command
        String[] parts = command.split("\\s+");

        if (parts.length == 1) {
            // Just "/ignore" with no args - let it through
            return;
        }

        String subCommand = parts[1].toLowerCase();

        // Handle "/ignore list" - intercept and show our tracked list
        if (subCommand.equals("list")) {
            ci.cancel();

            Set<String> players = manager.getIgnoredPlayers();
            if (players.isEmpty()) {
                if (client.player != null) {
                    client.player.sendSystemMessage(
                        Component.literal("[WynnIgnore] Your tracked ignore list is empty.").withStyle(ChatFormatting.YELLOW)
                    );
                }
            } else {
                if (client.player != null) {
                    client.player.sendSystemMessage(
                        Component.literal("[WynnIgnore] Tracked ignored players (" + players.size() + "):").withStyle(ChatFormatting.GOLD)
                    );

                    StringBuilder sb = new StringBuilder();
                    int i = 0;
                    for (String player : players) {
                        if (i > 0) {
                            sb.append(", ");
                        }
                        sb.append(player);

                        // Show remaining time for timed ignores
                        long remaining = manager.getRemainingMinutes(player);
                        if (remaining >= 0) {
                            sb.append(" (").append(remaining).append("m)");
                        }
                        i++;

                        // Send in batches to avoid too long messages
                        if (i % 5 == 0) {
                            client.player.sendSystemMessage(
                                Component.literal("  " + sb.toString()).withStyle(ChatFormatting.GRAY)
                            );
                            sb = new StringBuilder();
                        }
                    }

                    if (sb.length() > 0) {
                        client.player.sendSystemMessage(
                            Component.literal("  " + sb.toString()).withStyle(ChatFormatting.GRAY)
                        );
                    }
                }
            }
            return;
        }

        // Handle "/ignore remove <player>" - let through but also track
        // Skip tracking if this is a queued command (confirmation handler will track it)
        if (subCommand.equals("remove") && parts.length >= 3) {
            if (!CommandHandler.isSendingQueuedCommand()) {
                String playerName = parts[2];
                manager.removePlayer(playerName);
            }
            // Let the command through to the server
            return;
        }

        // Handle "/ignore <player>" or "/ignore <player> <time>"
        // Skip tracking if this is a queued command (confirmation handler will track it)
        // This is any other subcommand that isn't "list" or "remove"
        if (parts.length >= 2) {
            String playerName = parts[1];
            // Handle "/ignore add <player>" - track the player and let through
            if (playerName.equalsIgnoreCase("add") && parts.length >= 3) {
                if (!CommandHandler.isSendingQueuedCommand()) {
                    manager.addPlayer(parts[2]);
                }
                return;
            }

            // Skip other subcommands that aren't player names
            if (playerName.equalsIgnoreCase("add") || playerName.equalsIgnoreCase("help")) {
                return;
            }

            // Check if there's a time argument: /ignore <player> <time>, e.g. "30", "30m", "2 hours", "1wk"
            if (parts.length >= 3) {
                String durationText = String.join(" ", Arrays.copyOfRange(parts, 2, parts.length));
                long durationMinutes = CommandHandler.parseDurationMinutes(durationText);
                if (durationMinutes > 0) {
                    // Validate duration (max 1 week)
                    if (durationMinutes > CommandHandler.MAX_TIMED_IGNORE_MINUTES) {
                        if (client.player != null) {
                            client.player.sendSystemMessage(
                                Component.literal("[WynnIgnore] Duration capped to 1 week.").withStyle(ChatFormatting.YELLOW)
                            );
                        }
                    }
                    // This is a timed ignore - intercept and queue through CommandHandler
                    ci.cancel();
                    CommandHandler.queueTimedIgnore(playerName, (int) Math.min(durationMinutes, CommandHandler.MAX_TIMED_IGNORE_MINUTES));
                    return;
                }
                if (Character.isDigit(durationText.charAt(0))) {
                    // Meant as a duration but not a valid one: refuse instead of ignoring permanently
                    ci.cancel();
                    if (client.player != null) {
                        client.player.sendSystemMessage(
                            Component.literal("[WynnIgnore] Invalid duration \"" + durationText + "\". Examples: 30, 30m, 2h, 1 day, 1wk.").withStyle(ChatFormatting.RED)
                        );
                    }
                    return;
                }
                // Not a duration, treat as regular ignore (let server handle the extra arg)
            }

            // Regular ignore without time - track it and let through
            if (!CommandHandler.isSendingQueuedCommand()) {
                manager.addPlayer(playerName);
            }
            // Let the command through to the server
        }
    }
}
