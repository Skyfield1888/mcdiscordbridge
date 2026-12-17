package com.skyfield.mcdiscordbridge.server.voicechat;

import discord4j.voice.AudioReceiver;

import java.nio.ByteBuffer;
import java.util.Arrays;

public class DiscordAudioReceiver extends AudioReceiver {

    private final DiscordToMinecraftAudioSink sink;

    public DiscordAudioReceiver(DiscordToMinecraftAudioSink sink) {
        super(ByteBuffer.allocate(4096));
        this.sink = sink;
    }

    @Override
    public void receive(char sequence, int timestamp, int ssrc, byte[] opusData) {
        if (sink == null || opusData == null || opusData.length < 4) return;

        byte[] payload = stripRtpExtensionIfPresent(opusData);
        if (payload.length == 0) return;

        sink.pushOpus(ssrc, payload);
    }

    private static byte[] stripRtpExtensionIfPresent(byte[] data) {
        if (data.length >= 4 && (data[0] & 0xFF) == 0xBE && (data[1] & 0xFF) == 0xDE) {
            return Arrays.copyOfRange(data, 4, data.length);
        }
        return data;
    }
}