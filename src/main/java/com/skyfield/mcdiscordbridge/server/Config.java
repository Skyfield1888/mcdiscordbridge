package com.skyfield.mcdiscordbridge.server;

import net.neoforged.neoforge.common.ModConfigSpec;

// An example config class. This is not required, but it's a good idea to have one to keep your config organized.
// Demonstrates how to use Neo's config APIs
public class Config {
    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();

    public static final ModConfigSpec.ConfigValue<String> TOKEN = BUILDER
            .comment("--Discord Bot configuration--")
            .comment("Bot_Token : Your Discord Bot Token :")
            .define("token", "Bot_Token");

    public static final ModConfigSpec.ConfigValue<String> CHANNEL_ID = BUILDER
            .comment("Channel ID : the chanel id where you want to send/receive your minecraft chat in the guild specified before")
            .define("channel_id","000000000000000000");


    public static final ModConfigSpec.ConfigValue<String> VOICE_CHANNEL_ID = BUILDER
            .comment("The ID of the Discord voice channel to bridge with Minecraft voice chat")
            .define("voice_channel_id", "000000000000000000");

    public static final ModConfigSpec.BooleanValue USE_WEBHOOKS = BUILDER
            .comment("--Webhooks--")
            .comment("Send Minecraft chat through a per-player Discord webhook (player head as avatar, username as name).")
            .comment("The bot needs the 'Manage Webhooks' permission in the chat channel.")
            .comment("Discord allows max 15 webhooks per channel: players beyond that fall back to normal bot messages.")
            .define("use_webhooks", false);

    public static final ModConfigSpec.ConfigValue<String> WEBHOOK_AVATAR_URL = BUILDER
            .comment("Avatar image URL used for webhooks. Placeholders: {uuid} and {name}")
            .define("webhook_avatar_url", "https://mc-heads.net/avatar/{uuid}/128");

    static final ModConfigSpec SPEC = BUILDER.build();
}
