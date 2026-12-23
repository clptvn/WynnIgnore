package com.wynnignore;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.network.chat.Component;
import net.minecraft.ChatFormatting;

import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class CommandHandler {

    // Maximum timed ignore duration: 1 week in minutes
    public static final int MAX_TIMED_IGNORE_MINUTES = 7 * 24 * 60; // 10080 minutes

    // A number, optionally followed by a unit, e.g. "30", "30m", "2 hours", "1wk"
    private static final Pattern DURATION = Pattern.compile("(\\d{1,9})\\s*([a-z]*)");

    // The server's add confirmation, which shows the name with its real capitalization
    private static final Pattern ADDED_NAME = Pattern.compile("([A-Za-z0-9_]+) has been added to your ignore list", Pattern.CASE_INSENSITIVE);

    // Timeout for waiting for server confirmation (10 seconds)
    private static final long CONFIRMATION_TIMEOUT_MS = 10000;

    private static long getCommandDelayMs() {
        return ModConfig.getInstance().getCommandDelayMs();
    }

    private static int getMaxRetries() {
        return ModConfig.getInstance().getCommandMaxRetries();
    }

    private static final Queue<QueuedCommand> commandQueue = new LinkedList<>();
    private static final Object QUEUE_LOCK = new Object();

    private static volatile boolean waitingForConfirmation = false;
    private static volatile String pendingPlayer = null;
    private static volatile boolean pendingIsAdd = false;
    private static volatile int pendingDurationMinutes = 0;
    private static volatile boolean pendingIsTimedUnignore = false;
    private static volatile boolean sendingQueuedCommand = false;
    private static volatile long confirmationStartTime = 0;
    private static volatile boolean pendingIsWarCommand = false;
    private static volatile long nextCommandReadyTime = 0;
    private static volatile int retryCount = 0;

    // Shorter timeout for war commands (time-sensitive)
    private static final long WAR_CONFIRMATION_TIMEOUT_MS = 1000;

    // WarIgnore (/warignore) is excluded from production jars (see build.gradle).
    // Checked as a resource so the class is never loaded when it is absent.
    static final boolean WAR_IGNORE_AVAILABLE = CommandHandler.class.getResource("WarIgnore.class") != null;

    private static class QueuedCommand {
        final String playerName;
        final boolean isAdd;
        final int durationMinutes; // -1 = permanent, 0 = use default, >0 = specific duration
        final boolean isTimedUnignore;
        final boolean isWarCommand;

        QueuedCommand(String playerName, boolean isAdd) {
            this(playerName, isAdd, -1, false, false);
        }

        QueuedCommand(String playerName, boolean isAdd, int durationMinutes, boolean isTimedUnignore) {
            this(playerName, isAdd, durationMinutes, isTimedUnignore, false);
        }

        QueuedCommand(String playerName, boolean isAdd, int durationMinutes, boolean isTimedUnignore, boolean isWarCommand) {
            this.playerName = playerName;
            this.isAdd = isAdd;
            this.durationMinutes = durationMinutes;
            this.isTimedUnignore = isTimedUnignore;
            this.isWarCommand = isWarCommand;
        }
    }

    private static final SuggestionProvider<FabricClientCommandSource> UNIGNORE_SUGGESTIONS = (context, builder) -> {
        IgnoreListManager manager = WynnIgnoreMod.getIgnoreListManager();
        if (manager == null) {
            return builder.buildFuture();
        }
        Set<String> ignoredPlayers = manager.getIgnoredPlayers();

        List<String> suggestions = new ArrayList<>(ignoredPlayers);
        suggestions.add("all");

        return SuggestionContext.suggest(suggestions, builder);
    };

    public static void register() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            // /unignore <player|all>
            dispatcher.register(ClientCommands.literal("unignore")
                .then(ClientCommands.argument("target", StringArgumentType.word())
                    .suggests(UNIGNORE_SUGGESTIONS)
                    .executes(context -> {
                        String target = StringArgumentType.getString(context, "target");
                        return handleUnignore(target);
                    })
                )
                .executes(context -> {
                    sendMessage(Component.literal("Usage: /unignore <player|all>").withStyle(ChatFormatting.RED));
                    return 0;
                })
            );

            // /warignore (dev builds only)
            if (WAR_IGNORE_AVAILABLE) {
                WarIgnore.register(dispatcher);
            }
        });
    }

    private static int handleUnignore(String target) {
        Minecraft client = Minecraft.getInstance();
        IgnoreListManager manager = WynnIgnoreMod.getIgnoreListManager();

        if (client.player == null || manager == null) {
            return 0;
        }

        if (target.equalsIgnoreCase("all")) {
            Set<String> players = manager.getIgnoredPlayers();
            if (players.isEmpty()) {
                sendMessage(Component.literal("[WynnIgnore] No players in ignore list.").withStyle(ChatFormatting.YELLOW));
                return 1;
            }

            int count = players.size();
            List<String> toUnignore = new ArrayList<>(players);

            synchronized (QUEUE_LOCK) {
                for (String player : toUnignore) {
                    commandQueue.add(new QueuedCommand(player, false, 0, false));
                }
            }

            sendMessage(Component.literal("[WynnIgnore] Unignoring " + count + " players...").withStyle(ChatFormatting.GREEN));
            processNextCommand();
            return 1;
        } else {
            if (!manager.isIgnored(target)) {
                sendMessage(Component.literal("[WynnIgnore] ")
                    .withStyle(ChatFormatting.GRAY)
                    .append(Component.literal(target).withStyle(ChatFormatting.YELLOW))
                    .append(Component.literal(" is not in your tracked ignore list.").withStyle(ChatFormatting.GRAY)));
                return 0;
            }

            // Use queue for consistency with confirmation system
            synchronized (QUEUE_LOCK) {
                commandQueue.add(new QueuedCommand(manager.getStoredName(target), false, 0, false));
            }
            processNextCommand();
            return 1;
        }
    }

    /**
     * Queue timed ignores with the short war confirmation timeout (called by the dev-only WarIgnore).
     */
    static void queueWarIgnores(List<String> players, int durationMinutes) {
        synchronized (QUEUE_LOCK) {
            for (String player : players) {
                commandQueue.add(new QueuedCommand(player, true, durationMinutes, false, true));
            }
        }
        processNextCommand();
    }

    /**
     * Queue timed unignores (called by IgnoreListManager when timed ignores expire).
     */
    public static void queueTimedUnignores(List<String> players) {
        synchronized (QUEUE_LOCK) {
            for (String player : players) {
                commandQueue.add(new QueuedCommand(player, false, 0, true));
            }
        }
        processNextCommand();
    }

    /**
     * Parses a timed ignore duration such as "30", "30m", "2 hours" or "1wk" into minutes.
     * A bare number is minutes. Returns -1 if the text is not a positive duration.
     */
    public static long parseDurationMinutes(String text) {
        Matcher m = DURATION.matcher(text.trim().toLowerCase(Locale.ROOT));
        if (!m.matches()) {
            return -1;
        }
        long minutesPerUnit = switch (m.group(2)) {
            case "", "m", "min", "mins", "minute", "minutes" -> 1;
            case "h", "hr", "hrs", "hour", "hours" -> 60;
            case "d", "day", "days" -> 24 * 60;
            case "w", "wk", "wks", "week", "weeks" -> 7 * 24 * 60;
            default -> -1;
        };
        long minutes = Long.parseLong(m.group(1)) * minutesPerUnit;
        return minutes > 0 ? minutes : -1;
    }

    /**
     * Queue a timed ignore command.
     */
    public static void queueTimedIgnore(String playerName, int durationMinutes) {
        // Validate duration (max 1 week)
        int validDuration = Math.max(1, Math.min(MAX_TIMED_IGNORE_MINUTES, durationMinutes));

        synchronized (QUEUE_LOCK) {
            commandQueue.add(new QueuedCommand(playerName, true, validDuration, false));
        }
        processNextCommand();
    }

    /**
     * Called from tick event to process delayed commands waiting for the inter-command delay.
     */
    public static void tickProcessQueue() {
        if (!waitingForConfirmation && nextCommandReadyTime > 0 && System.currentTimeMillis() >= nextCommandReadyTime) {
            processNextCommand();
        }
    }

    /**
     * Check for confirmation timeout and process next command if timed out.
     * Called from tick event.
     */
    public static void checkConfirmationTimeout() {
        if (waitingForConfirmation && confirmationStartTime > 0) {
            long elapsed = System.currentTimeMillis() - confirmationStartTime;
            long timeout = pendingIsWarCommand ? WAR_CONFIRMATION_TIMEOUT_MS : CONFIRMATION_TIMEOUT_MS;
            if (elapsed > timeout) {
                retryCount++;
                if (retryCount <= getMaxRetries()) {
                    WynnIgnoreMod.LOGGER.warn("Confirmation timeout for player: {} (retry {}/{})", pendingPlayer, retryCount, getMaxRetries());
                    sendMessage(Component.literal("[WynnIgnore] No response for ")
                        .withStyle(ChatFormatting.YELLOW)
                        .append(Component.literal(pendingPlayer != null ? pendingPlayer : "unknown").withStyle(ChatFormatting.GOLD))
                        .append(Component.literal(", retrying (" + retryCount + "/" + getMaxRetries() + ")...").withStyle(ChatFormatting.YELLOW)));

                    // Retry: resend the same command after a short delay
                    waitingForConfirmation = false;
                    nextCommandReadyTime = System.currentTimeMillis() + getCommandDelayMs();
                    // Re-add the command to the front of the queue
                    synchronized (QUEUE_LOCK) {
                        ((LinkedList<QueuedCommand>) commandQueue).addFirst(
                            new QueuedCommand(pendingPlayer, pendingIsAdd, pendingDurationMinutes, pendingIsTimedUnignore, pendingIsWarCommand));
                    }
                    confirmationStartTime = 0;
                } else {
                    WynnIgnoreMod.LOGGER.warn("Confirmation timeout for player: {} (max retries reached, skipping)", pendingPlayer);
                    sendMessage(Component.literal("[WynnIgnore] Failed to process ")
                        .withStyle(ChatFormatting.RED)
                        .append(Component.literal(pendingPlayer != null ? pendingPlayer : "unknown").withStyle(ChatFormatting.YELLOW))
                        .append(Component.literal(" after " + getMaxRetries() + " retries. Skipping.").withStyle(ChatFormatting.RED)));

                    // Reset state and move to next command
                    waitingForConfirmation = false;
                    pendingPlayer = null;
                    confirmationStartTime = 0;
                    retryCount = 0;
                    nextCommandReadyTime = System.currentTimeMillis() + getCommandDelayMs();
                }
            }
        }
    }

    private static void processNextCommand() {
        if (waitingForConfirmation) {
            return;
        }

        // Respect delay between commands
        if (nextCommandReadyTime > 0 && System.currentTimeMillis() < nextCommandReadyTime) {
            return;
        }
        nextCommandReadyTime = 0;

        Minecraft client = Minecraft.getInstance();
        if (client.player == null) {
            return;
        }

        QueuedCommand cmd;
        synchronized (QUEUE_LOCK) {
            cmd = commandQueue.poll();
        }

        if (cmd != null) {
            // Reset retry count when starting a genuinely new player (not a retry)
            if (!cmd.playerName.equalsIgnoreCase(pendingPlayer)) {
                retryCount = 0;
            }

            waitingForConfirmation = true;
            pendingPlayer = cmd.playerName;
            pendingIsAdd = cmd.isAdd;
            pendingDurationMinutes = cmd.durationMinutes;
            pendingIsTimedUnignore = cmd.isTimedUnignore;
            pendingIsWarCommand = cmd.isWarCommand;
            confirmationStartTime = System.currentTimeMillis();

            sendingQueuedCommand = true;
            if (cmd.isAdd) {
                client.player.connection.sendCommand("ignore " + cmd.playerName);
            } else {
                client.player.connection.sendCommand("ignore remove " + cmd.playerName);
            }
            sendingQueuedCommand = false;
        }
    }

    /**
     * Returns true if we're currently sending a queued command.
     */
    public static boolean isSendingQueuedCommand() {
        return sendingQueuedCommand;
    }

    /**
     * Strips formatting codes, PUA characters, and other special characters from a message.
     */
    private static String stripSpecialCharacters(String message) {
        if (message == null) {
            return "";
        }
        String stripped = message.replaceAll("§.", "");
        stripped = stripped.replaceAll("[\\uE000-\\uF8FF]", "");
        stripped = stripped.replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]", "");
        return stripped;
    }

    /**
     * Called when a chat message is received.
     */
    public static boolean onChatMessage(String message) {
        String cleanedMessage = stripSpecialCharacters(message);

        // An add confirmation shows how the server capitalizes the name. Remember it, because
        // "/ignore remove" only works with that exact capitalization.
        Matcher added = ADDED_NAME.matcher(cleanedMessage);
        String confirmedName = added.find() ? added.group(1) : null;
        IgnoreListManager ignoreList = WynnIgnoreMod.getIgnoreListManager();
        if (confirmedName != null && ignoreList != null) {
            ignoreList.useServerSpelling(confirmedName);
        }

        if (!waitingForConfirmation || pendingPlayer == null) {
            return false;
        }

        String lowerMessage = cleanedMessage.toLowerCase();
        String lowerPlayer = pendingPlayer.toLowerCase();

        // Check for add confirmation
        if (pendingIsAdd && lowerMessage.contains(lowerPlayer) && lowerMessage.contains("has been added to your ignore list")) {
            IgnoreListManager manager = WynnIgnoreMod.getIgnoreListManager();
            if (manager == null) {
                resetPendingState();
                return true;
            }

            String name = pendingPlayer.equalsIgnoreCase(confirmedName) ? confirmedName : pendingPlayer;
            int duration = pendingDurationMinutes;
            if (duration > 0) {
                manager.addTimedIgnore(name, duration);
                sendMessage(Component.literal("[WynnIgnore] Ignored ")
                    .withStyle(ChatFormatting.GREEN)
                    .append(Component.literal(name).withStyle(ChatFormatting.YELLOW))
                    .append(Component.literal(" for " + formatDuration(duration) + ".").withStyle(ChatFormatting.GREEN)));
            } else {
                // Permanent ignore
                manager.addPlayer(name);
                sendMessage(Component.literal("[WynnIgnore] Ignored ")
                    .withStyle(ChatFormatting.GREEN)
                    .append(Component.literal(name).withStyle(ChatFormatting.YELLOW))
                    .append(Component.literal(" permanently.").withStyle(ChatFormatting.GREEN)));
            }

            resetPendingState();
            nextCommandReadyTime = System.currentTimeMillis() + getCommandDelayMs();
            return true;
        }

        // Check for remove confirmation
        if (!pendingIsAdd && lowerMessage.contains(lowerPlayer) && lowerMessage.contains("has been removed from your ignore list")) {
            IgnoreListManager manager = WynnIgnoreMod.getIgnoreListManager();
            if (manager == null) {
                resetPendingState();
                return true;
            }

            if (pendingIsTimedUnignore) {
                manager.onTimedUnignoreComplete(pendingPlayer);
                sendMessage(Component.literal("[WynnIgnore] Auto-unignored ")
                    .withStyle(ChatFormatting.GRAY)
                    .append(Component.literal(pendingPlayer).withStyle(ChatFormatting.YELLOW))
                    .append(Component.literal(" (timed ignore expired).").withStyle(ChatFormatting.GRAY)));
            } else {
                manager.removePlayer(pendingPlayer);
                sendMessage(Component.literal("[WynnIgnore] Unignored ")
                    .withStyle(ChatFormatting.GREEN)
                    .append(Component.literal(pendingPlayer).withStyle(ChatFormatting.YELLOW))
                    .append(Component.literal(".").withStyle(ChatFormatting.GREEN)));
            }

            resetPendingState();
            nextCommandReadyTime = System.currentTimeMillis() + getCommandDelayMs();
            return true;
        }

        // Check for "not being ignored" response (player already unignored on server)
        if (!pendingIsAdd && lowerMessage.contains(lowerPlayer) && lowerMessage.contains("is not being ignored")) {
            IgnoreListManager manager = WynnIgnoreMod.getIgnoreListManager();
            if (manager == null) {
                resetPendingState();
                return true;
            }

            manager.removePlayer(pendingPlayer);
            sendMessage(Component.literal("[WynnIgnore] ")
                .withStyle(ChatFormatting.GRAY)
                .append(Component.literal(pendingPlayer).withStyle(ChatFormatting.YELLOW))
                .append(Component.literal(" was not ignored on the server. Removed from local list.").withStyle(ChatFormatting.GRAY)));

            resetPendingState();
            nextCommandReadyTime = System.currentTimeMillis() + getCommandDelayMs();
            return true;
        }

        return false;
    }

    private static void resetPendingState() {
        waitingForConfirmation = false;
        pendingPlayer = null;
        confirmationStartTime = 0;
        retryCount = 0;
    }

    private static String formatDuration(int minutes) {
        if (minutes < 60) {
            return minutes + " minute" + (minutes == 1 ? "" : "s");
        } else if (minutes < 24 * 60) {
            int hours = minutes / 60;
            int mins = minutes % 60;
            if (mins == 0) {
                return hours + " hour" + (hours == 1 ? "" : "s");
            }
            return hours + "h " + mins + "m";
        } else {
            int days = minutes / (24 * 60);
            int hours = (minutes % (24 * 60)) / 60;
            if (hours == 0) {
                return days + " day" + (days == 1 ? "" : "s");
            }
            return days + "d " + hours + "h";
        }
    }

    static void sendMessage(Component message) {
        Minecraft client = Minecraft.getInstance();
        if (client.player != null) {
            client.player.sendSystemMessage(message);
        }
    }
}
