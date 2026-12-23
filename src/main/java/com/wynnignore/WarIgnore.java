package com.wynnignore;

import com.mojang.brigadier.CommandDispatcher;
import me.shedaniel.clothconfig2.api.ConfigCategory;
import me.shedaniel.clothconfig2.api.ConfigEntryBuilder;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.AbstractClientPlayerEntity;
import net.minecraft.entity.Entity;
import net.minecraft.entity.decoration.DisplayEntity;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * /warignore: bulk-ignores all nearby players.
 * Automatically detecting nearby players is not allowed by Wynncraft's rules, so this class is
 * excluded from production jars (see build.gradle) and only exists in dev builds.
 * Other classes may only call it behind a CommandHandler.WAR_IGNORE_AVAILABLE check.
 */
class WarIgnore {

    // Wynncraft's custom font encodes each glyph as 3 Java chars:
    // [BMP PUA char (U+E000-U+F8FF)] [U+DAFF] [U+DFFF]
    // The surrogate pair U+DAFF U+DFFF is a constant marker after every glyph.
    private static final char WYNN_FONT_SURR_HIGH = '\uDAFF';
    private static final char WYNN_FONT_SURR_LOW = '\uDFFF';

    // The BMP PUA chars (glyph selectors) that spell "DISGUISED" in Wynncraft's custom font.
    // Each of these is followed by the DAFF DFFF marker in the actual text, but we only
    // compare the varying BMP chars to avoid surrogate encoding issues.
    private static final char[] DISGUISED_GLYPHS = {
        '\uE060', '\uE033', '\uE038', '\uE042', '\uE036',
        '\uE044', '\uE038', '\uE042', '\uE034', '\uE033'
    };

    static void register(CommandDispatcher<FabricClientCommandSource> dispatcher) {
        dispatcher.register(ClientCommandManager.literal("warignore")
            .executes(context -> handleWarIgnore())
        );
    }

    /** Adds the /warignore settings to the config screen. */
    static void addConfigEntries(ConfigCategory general, ConfigEntryBuilder entryBuilder) {
        ModConfig config = ModConfig.getInstance();

        general.addEntry(entryBuilder.startIntField(Text.literal("War Ignore Duration (min)"), config.getWarIgnoreDurationMinutes())
            .setDefaultValue(15)
            .setMin(1)
            .setMax(60)
            .setTooltip(Text.literal("How long war-ignored players stay ignored (minutes)"))
            .setSaveConsumer(config::setWarIgnoreDurationMinutes)
            .build());

        general.addEntry(entryBuilder.startIntField(Text.literal("War Ignore Distance (blocks)"), (int) config.getWarIgnoreDistance())
            .setDefaultValue(20)
            .setMin(1)
            .setMax(50)
            .setTooltip(Text.literal("Max distance to detect nearby players for /warignore"))
            .setSaveConsumer(val -> config.setWarIgnoreDistance(val))
            .build());
    }

    private static int handleWarIgnore() {
        MinecraftClient client = MinecraftClient.getInstance();
        IgnoreListManager manager = WynnIgnoreMod.getIgnoreListManager();

        if (client.player == null || client.world == null || manager == null) {
            return 0;
        }

        double maxDistance = ModConfig.getInstance().getWarIgnoreDistance();
        List<AbstractClientPlayerEntity> nearbyPlayers = new ArrayList<>();

        for (AbstractClientPlayerEntity player : client.world.getPlayers()) {
            if (player == client.player) {
                continue;
            }

            double distance = client.player.distanceTo(player);
            if (distance <= maxDistance) {
                nearbyPlayers.add(player);
            }
        }

        List<String> toIgnore = new ArrayList<>();
        Set<String> toIgnoreLower = new java.util.HashSet<>();
        for (AbstractClientPlayerEntity player : nearbyPlayers) {
            String name = player.getName().getString();

            if (manager.isIgnored(name)) {
                continue;
            }

            toIgnore.add(name);
            toIgnoreLower.add(name.toLowerCase());
        }

        // Also detect disguised players via text display entities
        String selfName = client.player.getName().getString().toLowerCase();
        List<String> disguisedNames = findDisguisedPlayers(maxDistance);
        int disguisedCount = 0;
        for (String name : disguisedNames) {
            if (name.toLowerCase().equals(selfName)) continue;
            if (!manager.isIgnored(name) && !toIgnoreLower.contains(name.toLowerCase())) {
                toIgnore.add(name);
                toIgnoreLower.add(name.toLowerCase());
                disguisedCount++;
            }
        }

        if (toIgnore.isEmpty()) {
            if (nearbyPlayers.isEmpty() && disguisedNames.isEmpty()) {
                CommandHandler.sendMessage(Text.literal("[WynnIgnore] No players found within " + (int) maxDistance + " blocks.").formatted(Formatting.YELLOW));
            } else {
                CommandHandler.sendMessage(Text.literal("[WynnIgnore] All nearby players are already ignored.").formatted(Formatting.YELLOW));
            }
            return 1;
        }

        int minutes = ModConfig.getInstance().getWarIgnoreDurationMinutes();

        String suffix = disguisedCount > 0 ? " (" + disguisedCount + " disguised)" : "";
        CommandHandler.sendMessage(Text.literal("[WynnIgnore] War-ignoring " + toIgnore.size() + " players" + suffix + " for " + minutes + " min: ")
            .formatted(Formatting.GREEN)
            .append(Text.literal(String.join(", ", toIgnore)).formatted(Formatting.YELLOW)));
        CommandHandler.queueWarIgnores(toIgnore, minutes);

        return 1;
    }

    /**
     * Strips PUA characters, surrogate pairs, and Minecraft formatting codes from a string,
     * keeping only basic printable characters.
     */
    private static String stripPUACharacters(String str) {
        if (str == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < str.length(); i++) {
            char c = str.charAt(i);
            // Skip surrogate pairs entirely
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < str.length() && Character.isLowSurrogate(str.charAt(i + 1))) {
                    i++;
                }
                continue;
            }
            if (Character.isLowSurrogate(c)) continue;
            // Skip Private Use Area (U+E000-U+F8FF)
            if (c >= '\uE000' && c <= '\uF8FF') continue;
            // Skip Minecraft formatting codes
            if (c == '\u00a7' && i + 1 < str.length()) {
                i++;
                continue;
            }
            // Keep spaces, basic punctuation, and alphanumerics
            if (c == ' ' || c == '-' || c == '\'' || c == '_') {
                sb.append(c);
            } else if (Character.isLetterOrDigit(c) && c < 0x2000) {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    /**
     * Checks if a char position is part of a Wynncraft custom font glyph:
     * a BMP PUA char (U+E000-U+F8FF) followed by the marker surrogate pair U+DAFF U+DFFF.
     */
    private static boolean isWynnFontGlyph(String text, int i) {
        if (i + 2 >= text.length()) return false;
        char c = text.charAt(i);
        return c >= '\uE000' && c <= '\uF8FF'
            && text.charAt(i + 1) == WYNN_FONT_SURR_HIGH
            && text.charAt(i + 2) == WYNN_FONT_SURR_LOW;
    }

    /**
     * Scans for the DISGUISED glyph sequence in the text and returns its start index, or -1.
     * Each glyph is 3 chars: [BMP PUA] [DAFF] [DFFF], so the full sequence is 30 chars.
     */
    private static int findDisguisedTag(String text) {
        int seqLen = DISGUISED_GLYPHS.length * 3;
        if (text.length() < seqLen) return -1;
        for (int i = 0; i <= text.length() - seqLen; i++) {
            boolean match = true;
            for (int j = 0; j < DISGUISED_GLYPHS.length; j++) {
                int pos = i + j * 3;
                if (!isWynnFontGlyph(text, pos) || text.charAt(pos) != DISGUISED_GLYPHS[j]) {
                    match = false;
                    break;
                }
            }
            if (match) return i;
        }
        return -1;
    }

    /**
     * Extracts a player name from a disguised player's text display entity.
     * Finds the DISGUISED glyph sequence, then takes the stripped text before it as the username.
     * Handles both formats: [username] [DISGUISED] and [PUA rank] [username] [DISGUISED].
     */
    static String extractDisguisedPlayerName(String text) {
        if (text == null || text.length() < 6) return null;

        int tagIndex = findDisguisedTag(text);
        if (tagIndex < 0) return null;

        // Strip PUAs/surrogates from everything before the DISGUISED tag
        String stripped = stripPUACharacters(text.substring(0, tagIndex));
        if (stripped.isEmpty()) return null;

        // If there are multiple tokens (e.g. guild tag + username), take the last one
        String[] tokens = stripped.split("\\s+");
        String name = tokens[tokens.length - 1];

        // Minecraft usernames are 3-16 chars, alphanumeric + underscore
        if (name.length() < 3 || name.length() > 16) return null;
        if (!name.matches("[A-Za-z0-9_]+")) return null;
        return name;
    }

    /**
     * Scans nearby text display entities for disguised players and returns their usernames.
     */
    private static List<String> findDisguisedPlayers(double maxDistance) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.world == null || client.player == null) return List.of();

        List<String> disguisedNames = new ArrayList<>();
        for (Entity entity : client.world.getEntities()) {
            if (!(entity instanceof DisplayEntity.TextDisplayEntity textDisplay)) continue;
            double distance = client.player.distanceTo(textDisplay);
            if (distance > maxDistance) continue;
            try {
                var data = textDisplay.getData();
                if (data == null || data.text() == null) continue;
                String text = data.text().getString();
                String name = extractDisguisedPlayerName(text);
                if (name != null) {
                    disguisedNames.add(name);
                }
            } catch (Exception e) {
                // Ignore errors reading text display data
            }
        }
        return disguisedNames;
    }
}
