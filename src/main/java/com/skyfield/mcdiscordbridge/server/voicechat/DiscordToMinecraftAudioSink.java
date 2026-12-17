package com.skyfield.mcdiscordbridge.server.voicechat;

import com.skyfield.mcdiscordbridge.server.McDiscordBridge;
import de.maxhenkel.opus4j.OpusDecoder;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** Decodes each Discord speaker separately and mixes them into one 20ms mono frame for SVC. */
public class DiscordToMinecraftAudioSink {

    private static final int FRAME_SIZE = 960;   // 20ms @ 48kHz mono, required by SVC
    private static final int PREBUFFER = 3;      // frames to collect before a speaker starts playing
    private static final int MAX_QUEUE = 25;     // ~500ms, drop beyond that
    private static final long TAIL_FLUSH_MS = 60; // play leftover frames if no new packet arrives
    private static final long IDLE_MS = 10_000;

    private static final class Speaker {
        final OpusDecoder decoder;
        final ArrayDeque<short[]> queue = new ArrayDeque<>();
        short[] carry = new short[0];
        boolean playing;
        boolean closed;
        long lastPacket = System.currentTimeMillis();

        Speaker(OpusDecoder decoder) { this.decoder = decoder; }
    }

    private final Supplier<OpusDecoder> decoderFactory;
    private final Map<Integer, Speaker> speakers = new ConcurrentHashMap<>();
    private volatile boolean closed;

    public DiscordToMinecraftAudioSink(Supplier<OpusDecoder> decoderFactory) {
        this.decoderFactory = decoderFactory;
    }

    /** Called from the Discord receiver thread with a raw Opus payload for one speaker. */
    public void pushOpus(int ssrc, byte[] opus) {
        if (closed) return;

        for (int attempt = 0; attempt < 2; attempt++) {
            Speaker s = speakers.get(ssrc);
            if (s == null) {
                OpusDecoder d = decoderFactory.get();
                if (d == null) return;
                Speaker created = new Speaker(d);
                Speaker prev = speakers.putIfAbsent(ssrc, created);
                if (prev != null) { d.close(); s = prev; } else { s = created; }
            }

            synchronized (s) {
                if (s.closed) continue; // removed by the idle sweep between get() and lock - retry once

                short[] pcm;
                try {
                    pcm = s.decoder.decode(opus); // 48kHz stereo interleaved
                } catch (Exception e) {
                    McDiscordBridge.LOGGER.warn("[McDiscordBridge] Failed to decode Discord voice packet: " + e.getMessage());
                    return;
                }
                if (pcm == null || pcm.length == 0) return;

                int monoSamples = pcm.length / 2;
                short[] mono = new short[s.carry.length + monoSamples];
                System.arraycopy(s.carry, 0, mono, 0, s.carry.length);
                for (int i = 0; i < monoSamples; i++) {
                    mono[s.carry.length + i] = (short) ((pcm[i * 2] + pcm[i * 2 + 1]) / 2);
                }

                int offset = 0;
                while (mono.length - offset >= FRAME_SIZE) {
                    if (s.queue.size() < MAX_QUEUE) {
                        s.queue.add(Arrays.copyOfRange(mono, offset, offset + FRAME_SIZE));
                    }
                    offset += FRAME_SIZE;
                }
                s.carry = Arrays.copyOfRange(mono, offset, mono.length);
                s.lastPacket = System.currentTimeMillis();
                return;
            }
        }
    }

    /** Called by the SVC AudioPlayer's Supplier every 20ms. */
    public short[] pollFrame() {
        int[] mix = null;
        long now = System.currentTimeMillis();

        Iterator<Map.Entry<Integer, Speaker>> it = speakers.entrySet().iterator();
        while (it.hasNext()) {
            Speaker s = it.next().getValue();
            synchronized (s) {
                if (now - s.lastPacket > IDLE_MS) {
                    s.closed = true;
                    s.decoder.close();
                    it.remove();
                    continue;
                }
                if (!s.playing) {
                    boolean enough = s.queue.size() >= PREBUFFER
                            || (!s.queue.isEmpty() && now - s.lastPacket > TAIL_FLUSH_MS);
                    if (!enough) continue;
                    s.playing = true;
                }
                short[] frame = s.queue.poll();
                if (frame == null) {
                    s.playing = false; // ran dry - rebuffer
                    continue;
                }
                if (mix == null) mix = new int[FRAME_SIZE];
                for (int i = 0; i < FRAME_SIZE; i++) mix[i] += frame[i];
            }
        }

        if (mix == null) return new short[FRAME_SIZE]; // silence keeps the player alive

        short[] out = new short[FRAME_SIZE];
        for (int i = 0; i < FRAME_SIZE; i++) {
            out[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, mix[i]));
        }
        return out;
    }

    public void close() {
        closed = true;
        for (Speaker s : speakers.values()) {
            synchronized (s) {
                s.closed = true;
                s.decoder.close();
            }
        }
        speakers.clear();
    }
}