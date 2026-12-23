package com.wynnignore;

import me.shedaniel.clothconfig2.api.ConfigBuilder;
import me.shedaniel.clothconfig2.api.ConfigCategory;
import me.shedaniel.clothconfig2.api.ConfigEntryBuilder;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

public class ConfigScreen {

    public static Screen create(Screen parent) {
        ModConfig config = ModConfig.getInstance();

        ConfigBuilder builder = ConfigBuilder.create()
            .setParentScreen(parent)
            .setTitle(Component.literal("WynnIgnore Configuration"));

        ConfigCategory general = builder.getOrCreateCategory(Component.literal("General"));
        ConfigEntryBuilder entryBuilder = builder.entryBuilder();

        // /warignore settings only exist in dev builds (see CommandHandler.WAR_IGNORE_AVAILABLE)
        if (CommandHandler.WAR_IGNORE_AVAILABLE) {
            general.addEntry(entryBuilder.startIntField(Component.literal("War Ignore Duration (min)"), config.getWarIgnoreDurationMinutes())
                .setDefaultValue(15)
                .setMin(1)
                .setMax(60)
                .setTooltip(Component.literal("How long war-ignored players stay ignored (minutes)"))
                .setSaveConsumer(config::setWarIgnoreDurationMinutes)
                .build());

            general.addEntry(entryBuilder.startIntField(Component.literal("War Ignore Distance (blocks)"), (int) config.getWarIgnoreDistance())
                .setDefaultValue(20)
                .setMin(1)
                .setMax(50)
                .setTooltip(Component.literal("Max distance to detect nearby players for /warignore"))
                .setSaveConsumer(val -> config.setWarIgnoreDistance(val))
                .build());
        }

        general.addEntry(entryBuilder.startIntField(Component.literal("Command Delay (ms)"), (int) config.getCommandDelayMs())
            .setDefaultValue(500)
            .setMin(100)
            .setMax(1000)
            .setTooltip(Component.literal("Delay between queued /ignore commands to avoid rate limiting"))
            .setSaveConsumer(val -> config.setCommandDelayMs(val))
            .build());

        general.addEntry(entryBuilder.startIntField(Component.literal("Max Retries"), config.getCommandMaxRetries())
            .setDefaultValue(3)
            .setMin(0)
            .setMax(5)
            .setTooltip(Component.literal("How many times to retry a command if the server doesn't respond"))
            .setSaveConsumer(config::setCommandMaxRetries)
            .build());

        return builder.build();
    }
}
