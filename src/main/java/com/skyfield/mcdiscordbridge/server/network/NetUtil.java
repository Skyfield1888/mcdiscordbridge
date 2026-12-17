package com.skyfield.mcdiscordbridge.server.network;

import com.skyfield.mcdiscordbridge.server.emoji.EmojiKeys;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.regex.Matcher;

public final class NetUtil {

    private NetUtil() {}

    /** Sends only if the client has this channel (i.e. has the mod). */
    public static void sendIfSupported(ServerPlayer player, CustomPacketPayload payload) {
        if (player.connection.hasChannel(payload)) {
            PacketDistributor.sendToPlayer(player, payload);
        }
    }

    /** Modded clients get the rich payload; vanilla clients get a plain-text chat line. */
    public static void sendChat(ServerPlayer player, String author, String content) {
        DiscordChatPayload payload = new DiscordChatPayload(author, content);
        if (player.connection.hasChannel(payload)) {
            PacketDistributor.sendToPlayer(player, payload);
        } else {
            player.sendSystemMessage(Component.literal(
                    "§9[Discord] §f" + author + ": " + toPlainText(content)));
        }
    }

    /** Turns our <:name:id> / <s:name:id> / <g:hash> tokens into readable text. */
    public static String toPlainText(String content) {
        String s = EmojiKeys.CUSTOM_EMOJI.matcher(content)
                .replaceAll(m -> Matcher.quoteReplacement(":" + m.group(2) + ":"));
        s = EmojiKeys.STICKER_TOKEN.matcher(s)
                .replaceAll(m -> Matcher.quoteReplacement("[" + m.group(1) + "]"));
        s = EmojiKeys.GIF_EMBED_TOKEN.matcher(s).replaceAll("[gif]");
        return s.trim();
    }
}