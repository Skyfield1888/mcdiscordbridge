package com.skyfield.mcdiscordbridge.server.discord;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.skyfield.mcdiscordbridge.server.McDiscordBridge;
import net.minecraft.server.level.ServerPlayer;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

public class LinkManager {
    private static final Path LINK_FILE = Path.of("linked_users.json");
    private static final long CODE_TTL_MS = 10 * 60 * 1000L; // 10 minutes

    private record PendingCode(String code, long expiresAt) {}

    private static final Map<UUID, PendingCode> pendingCodes = new ConcurrentHashMap<>();
    private static final List<LinkEntry> linkedUsers = new CopyOnWriteArrayList<>();

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type LIST_TYPE = new TypeToken<List<LinkEntry>>() {}.getType();

    static {
        loadLinks();
    }

    public static String generateCode(ServerPlayer player) {
        UUID uuid = player.getUUID();
        if (isLinked(uuid)) return "ALREADY_LINKED";

        purgeExpired();
        String code = UUID.randomUUID().toString().substring(0, 8);
        pendingCodes.put(uuid, new PendingCode(code, System.currentTimeMillis() + CODE_TTL_MS)); // replaces any older code
        return code;
    }

    public static synchronized boolean verifyCode(String discordUserId, String code) {
        purgeExpired();
        if (code == null) return false;
        String wanted = code.trim();

        for (Map.Entry<UUID, PendingCode> entry : pendingCodes.entrySet()) {
            if (entry.getValue().code().equalsIgnoreCase(wanted)
                    && pendingCodes.remove(entry.getKey(), entry.getValue())) { // single use
                linkedUsers.add(new LinkEntry(entry.getKey().toString(), discordUserId, Instant.now().toString()));
                saveLinks();
                return true;
            }
        }
        return false;
    }

    private static void purgeExpired() {
        long now = System.currentTimeMillis();
        pendingCodes.values().removeIf(p -> p.expiresAt() < now);
    }

    public static boolean isLinked(UUID uuid) {
        return linkedUsers.stream().anyMatch(link -> link.minecraftUuid.equals(uuid.toString()));
    }

    public static boolean isDiscordLinked(String discordId) {
        return linkedUsers.stream().anyMatch(link -> link.discordId.equals(discordId));
    }

    private static synchronized void saveLinks() {
        try (Writer writer = Files.newBufferedWriter(LINK_FILE)) {
            GSON.toJson(linkedUsers, writer);
        } catch (IOException e) {
            McDiscordBridge.LOGGER.error("[McDiscordBridge] Could not save linked_users.json", e);
        }
    }

    private static void loadLinks() {
        if (!Files.exists(LINK_FILE)) return;
        try (Reader reader = Files.newBufferedReader(LINK_FILE)) {
            List<LinkEntry> loaded = GSON.fromJson(reader, LIST_TYPE);
            if (loaded != null) {
                linkedUsers.clear();
                linkedUsers.addAll(loaded);
            }
        } catch (IOException e) {
            McDiscordBridge.LOGGER.error("[McDiscordBridge] Could not load linked_users.json", e);
        }
    }

    public static class LinkEntry {
        public String minecraftUuid;
        public String discordId;
        public String linkedAt;

        LinkEntry(String minecraftUuid, String discordId, String linkedAt) {
            this.minecraftUuid = minecraftUuid;
            this.discordId = discordId;
            this.linkedAt = linkedAt;
        }
    }

    public static List<LinkEntry> getAllLinks() {
        return Collections.unmodifiableList(linkedUsers);
    }
    /** Removes the link for a Minecraft player (and any pending code). Returns true if a link existed. */
    public static synchronized boolean unlinkMinecraft(UUID uuid) {
        pendingCodes.remove(uuid);
        boolean removed = linkedUsers.removeIf(l -> l.minecraftUuid.equals(uuid.toString()));
        if (removed) saveLinks();
        return removed;
    }

    /** Removes the link for a Discord user. Returns true if a link existed. */
    public static synchronized boolean unlinkDiscord(String discordId) {
        boolean removed = linkedUsers.removeIf(l -> l.discordId.equals(discordId));
        if (removed) saveLinks();
        return removed;
    }
}