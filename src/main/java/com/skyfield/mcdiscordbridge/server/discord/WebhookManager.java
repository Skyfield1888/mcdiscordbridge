package com.skyfield.mcdiscordbridge.server.discord;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import com.skyfield.mcdiscordbridge.server.Config;
import com.skyfield.mcdiscordbridge.server.McDiscordBridge;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * One Discord webhook per player, created the first time they join (or chat).
 * The webhook is created with the player's head as avatar and their username as
 * name; username/avatar are also sent on every execution so a renamed player
 * is still shown correctly.
 */
public final class WebhookManager {

    private static final String API = "https://discord.com/api/v10";
    private static final Path STORE = Path.of("config/mcdiscordbridge/webhooks.json");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type MAP_TYPE = new TypeToken<Map<String, Entry>>() {}.getType();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private static final ExecutorService CREATE_POOL = daemonPool(2, "mcdiscordbridge-webhook-create");
    private static final ExecutorService SEND_POOL = daemonPool(1, "mcdiscordbridge-webhook-send"); // 1 thread = keeps chat order

    private static final Map<UUID, Entry> ENTRIES = new ConcurrentHashMap<>();
    private static final Map<UUID, CompletableFuture<Entry>> CREATING = new ConcurrentHashMap<>();

    public static final class Entry {
        public String id;
        public String token;
        public String channelId;
    }

    private WebhookManager() {}

    private static ExecutorService daemonPool(int threads, String name) {
        return Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        });
    }

    public static boolean isEnabled() {
        return Config.USE_WEBHOOKS.get();
    }

    public static void init() {
        ENTRIES.clear();
        if (!Files.exists(STORE)) return;
        try (Reader r = Files.newBufferedReader(STORE)) {
            Map<String, Entry> loaded = GSON.fromJson(r, MAP_TYPE);
            if (loaded != null) {
                loaded.forEach((k, v) -> ENTRIES.put(UUID.fromString(k), v));
            }
        } catch (Exception e) {
            McDiscordBridge.LOGGER.error("[McDiscordBridge] Could not load webhooks.json", e);
        }
    }

    private static synchronized void save() {
        try {
            Files.createDirectories(STORE.getParent());
            Map<String, Entry> out = new HashMap<>();
            ENTRIES.forEach((k, v) -> out.put(k.toString(), v));
            try (Writer w = Files.newBufferedWriter(STORE)) {
                GSON.toJson(out, w);
            }
        } catch (IOException e) {
            McDiscordBridge.LOGGER.error("[McDiscordBridge] Could not save webhooks.json", e);
        }
    }

    /** Returns the player's webhook, creating it if needed. Completes with null on failure. */
    public static CompletableFuture<Entry> ensureWebhook(UUID uuid, String playerName) {
        String channelId = Config.CHANNEL_ID.get();
        Entry existing = ENTRIES.get(uuid);
        // Re-create if the configured channel changed since the webhook was made
        if (existing != null && channelId.equals(existing.channelId)) {
            return CompletableFuture.completedFuture(existing);
        }

        CompletableFuture<Entry> future = new CompletableFuture<>();
        CompletableFuture<Entry> previous = CREATING.putIfAbsent(uuid, future);
        if (previous != null) return previous;

        CREATE_POOL.execute(() -> {
            try {
                future.complete(create(uuid, playerName, channelId));
            } catch (Exception e) {
                McDiscordBridge.LOGGER.error("[McDiscordBridge] Failed to create webhook for " + playerName, e);
                future.complete(null);
            } finally {
                CREATING.remove(uuid);
            }
        });
        return future;
    }

    private static Entry create(UUID uuid, String playerName, String channelId) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("name", safeName(playerName));

        byte[] avatar = download(avatarUrl(uuid, playerName));
        if (avatar != null) {
            body.addProperty("avatar", "data:image/png;base64," + Base64.getEncoder().encodeToString(avatar));
        }

        HttpRequest req = HttpRequest.newBuilder(URI.create(API + "/channels/" + channelId + "/webhooks"))
                .header("Authorization", "Bot " + Config.TOKEN.get())
                .header("Content-Type", "application/json")
                .header("User-Agent", "DiscordBot (mcdiscordbridge, 1.0.0)")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());

        if (resp.statusCode() / 100 != 2) {
            McDiscordBridge.LOGGER.warn("[McDiscordBridge] Webhook creation for {} failed: HTTP {} {} "
                            + "(missing 'Manage Webhooks' permission, or channel already has 15 webhooks?)",
                    playerName, resp.statusCode(), resp.body());
            return null;
        }

        JsonObject json = JsonParser.parseString(resp.body()).getAsJsonObject();
        Entry entry = new Entry();
        entry.id = json.get("id").getAsString();
        entry.token = json.get("token").getAsString();
        entry.channelId = channelId;
        ENTRIES.put(uuid, entry);
        save();
        McDiscordBridge.LOGGER.info("[McDiscordBridge] Created Discord webhook for {}", playerName);
        return entry;
    }

    /**
     * Sends a chat line as the player. {@code fallback} runs if the webhook
     * couldn't be created or executed (e.g. 15-webhook limit reached).
     */
    public static void sendAsPlayer(UUID uuid, String playerName, String content, Runnable fallback) {
        ensureWebhook(uuid, playerName).thenAcceptAsync(entry -> {
            if (entry == null) {
                fallback.run();
                return;
            }
            try {
                if (!execute(uuid, entry, playerName, content)) fallback.run();
            } catch (Exception e) {
                McDiscordBridge.LOGGER.error("[McDiscordBridge] Webhook send failed", e);
                fallback.run();
            }
        }, SEND_POOL);
    }

    private static boolean execute(UUID uuid, Entry entry, String playerName, String content) throws Exception {
        if (content.length() > 2000) content = content.substring(0, 2000);

        JsonObject body = new JsonObject();
        body.addProperty("content", content);
        body.addProperty("username", safeName(playerName));
        body.addProperty("avatar_url", avatarUrl(uuid, playerName));

        // Only real user pings (the <@id> ones we generate) - never @everyone/@here/roles from chat
        JsonObject allowed = new JsonObject();
        JsonArray parse = new JsonArray();
        parse.add("users");
        allowed.add("parse", parse);
        body.add("allowed_mentions", allowed);

        HttpRequest req = HttpRequest.newBuilder(URI.create(API + "/webhooks/" + entry.id + "/" + entry.token))
                .header("Content-Type", "application/json")
                .header("User-Agent", "DiscordBot (mcdiscordbridge, 1.0.0)")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());

        int status = resp.statusCode();
        if (status / 100 == 2) return true;

        if (status == 404) { // webhook was deleted on Discord's side - recreate next message
            ENTRIES.remove(uuid);
            save();
        }
        McDiscordBridge.LOGGER.warn("[McDiscordBridge] Webhook execute failed: HTTP {} {}", status, resp.body());
        return false;
    }

    private static String avatarUrl(UUID uuid, String name) {
        return Config.WEBHOOK_AVATAR_URL.get()
                .replace("{uuid}", uuid.toString())
                .replace("{name}", name);
    }

    /** Discord rejects webhook names containing "discord" or "clyde" (case-insensitive). */
    private static String safeName(String name) {
        String n = name.replaceAll("(?i)discord", "disc0rd").replaceAll("(?i)clyde", "c1yde");
        return n.isBlank() ? "Player" : n;
    }

    private static byte[] download(String url) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("User-Agent", "mcdiscordbridge/1.0.0")
                    .GET().build();
            HttpResponse<byte[]> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofByteArray());
            return resp.statusCode() == 200 ? resp.body() : null;
        } catch (Exception e) {
            return null;
        }
    }
    public static void sendScreenshotAsPlayer(UUID uuid, String playerName, byte[] png, Runnable fallback) {
        ensureWebhook(uuid, playerName).thenAcceptAsync(entry -> {
            if (entry == null) {
                fallback.run();
                return;
            }
            try {
                if (!executeWithFile(uuid, entry, playerName, png)) fallback.run();
            } catch (Exception e) {
                McDiscordBridge.LOGGER.error("[McDiscordBridge] Webhook screenshot failed", e);
                fallback.run();
            }
        }, SEND_POOL);
    }

    private static boolean executeWithFile(UUID uuid, Entry entry, String playerName, byte[] png) throws Exception {
        JsonObject payload = new JsonObject();
        payload.addProperty("content", "📸 shared a screenshot");
        payload.addProperty("username", safeName(playerName));
        payload.addProperty("avatar_url", avatarUrl(uuid, playerName));

        JsonObject allowed = new JsonObject();
        allowed.add("parse", new JsonArray()); // no pings at all
        payload.add("allowed_mentions", allowed);

        String boundary = "----mcdcbridge" + UUID.randomUUID();
        String crlf = "\r\n";
        ByteArrayOutputStream out = new ByteArrayOutputStream(png.length + 1024);

        out.write(("--" + boundary + crlf
                + "Content-Disposition: form-data; name=\"payload_json\"" + crlf
                + "Content-Type: application/json" + crlf + crlf
                + payload + crlf).getBytes(StandardCharsets.UTF_8));

        out.write(("--" + boundary + crlf
                + "Content-Disposition: form-data; name=\"files[0]\"; filename=\"screenshot.png\"" + crlf
                + "Content-Type: image/png" + crlf + crlf).getBytes(StandardCharsets.UTF_8));
        out.write(png);
        out.write((crlf + "--" + boundary + "--" + crlf).getBytes(StandardCharsets.UTF_8));

        HttpRequest req = HttpRequest.newBuilder(URI.create(API + "/webhooks/" + entry.id + "/" + entry.token))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("User-Agent", "DiscordBot (mcdiscordbridge, 1.0.0)")
                .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()))
                .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());

        int status = resp.statusCode();
        if (status / 100 == 2) return true;

        if (status == 404) { // webhook deleted on Discord's side - recreate next time
            ENTRIES.remove(uuid);
            save();
        }
        McDiscordBridge.LOGGER.warn("[McDiscordBridge] Webhook screenshot failed: HTTP {} {}", status, resp.body());
        return false;
    }
}