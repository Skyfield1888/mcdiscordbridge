package com.skyfield.mcdiscordbridge.server.voicechat;

import com.skyfield.mcdiscordbridge.server.McDiscordBridge;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.opus.OpusDecoder;
import de.maxhenkel.voicechat.api.opus.OpusEncoder;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Decodes each speaker separately, mixes all active speakers into one stream every 20ms,
 *  and re-encodes it once for Discord. */
public final class MinecraftVoiceMixer {

    private static final int FRAME_SIZE = 960;   // 20ms @ 48kHz mono
    private static final int PREBUFFER = 3;      // frames to collect before a speaker starts playing (jitter buffer)
    private static final int MAX_QUEUE = 25;     // ~500ms, drop beyond that
    private static final long IDLE_MS = 10_000;

    private static final class Speaker {
        final OpusDecoder decoder;
        final ArrayDeque<short[]> queue = new ArrayDeque<>();
        boolean playing;
        boolean ending;
        volatile long lastPacket = System.currentTimeMillis();

        Speaker(OpusDecoder decoder) { this.decoder = decoder; }

        synchronized void push(short[] frame) {
            if (queue.size() < MAX_QUEUE) queue.add(frame);
            lastPacket = System.currentTimeMillis();
        }

        synchronized short[] poll() {
            if (!playing) {
                if (queue.size() >= PREBUFFER || (ending && !queue.isEmpty())) playing = true;
                else return null;
            }
            short[] f = queue.poll();
            if (f == null) {
                playing = false;
                ending = false;
            }
            return f;
        }
    }

    private final VoicechatServerApi api;
    private final OpusEncoder encoder;
    private final Map<UUID, Speaker> speakers = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler;
    private volatile VoiceBridgeAudioProvider provider;

    public MinecraftVoiceMixer(VoicechatServerApi api) {
        this.api = api;
        this.encoder = api.createEncoder();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "mcdiscordbridge-voice-mixer");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleAtFixedRate(this::tickSafe, 20, 20, TimeUnit.MILLISECONDS);
    }

    public void setProvider(VoiceBridgeAudioProvider provider) {
        this.provider = provider;
    }

    /** Called from the SVC microphone event. Empty/null data = the player stopped talking. */
    public void onPacket(UUID player, byte[] opus) {
        if (provider == null) return;
        Speaker speaker = speakers.computeIfAbsent(player, id -> new Speaker(api.createDecoder()));

        if (opus == null || opus.length == 0) {
            synchronized (speaker) {
                speaker.ending = true;
                speaker.decoder.resetState();
            }
            return;
        }
        try {
            short[] pcm = speaker.decoder.decode(opus);
            if (pcm != null && pcm.length == FRAME_SIZE) speaker.push(pcm);
        } catch (Exception e) {
            McDiscordBridge.LOGGER.warn("[McDiscordBridge] Failed to decode mic packet: " + e.getMessage());
        }
    }

    private void tickSafe() {
        try {
            tick();
        } catch (Throwable t) { // an uncaught exception would silently cancel the schedule
            McDiscordBridge.LOGGER.error("[McDiscordBridge] Voice mixer tick failed", t);
        }
    }

    private void tick() {
        VoiceBridgeAudioProvider out = provider;
        if (out == null) return;

        int[] mix = new int[FRAME_SIZE];
        boolean any = false;
        long now = System.currentTimeMillis();

        Iterator<Map.Entry<UUID, Speaker>> it = speakers.entrySet().iterator();
        while (it.hasNext()) {
            Speaker s = it.next().getValue();
            short[] frame = s.poll();
            if (frame != null) {
                any = true;
                for (int i = 0; i < FRAME_SIZE; i++) mix[i] += frame[i];
            } else if (now - s.lastPacket > IDLE_MS) {
                s.decoder.close();
                it.remove();
            }
        }
        if (!any) return;

        short[] pcm = new short[FRAME_SIZE];
        for (int i = 0; i < FRAME_SIZE; i++) {
            pcm[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, mix[i])); // clamp
        }
        byte[] opus = encoder.encode(pcm);
        if (opus != null && opus.length > 0) out.queueOpusPacket(opus);
    }

    public void close() {
        scheduler.shutdownNow();
        speakers.values().forEach(s -> s.decoder.close());
        speakers.clear();
        encoder.close();
    }
}