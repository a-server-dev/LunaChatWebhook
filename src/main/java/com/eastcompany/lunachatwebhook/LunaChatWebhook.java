package com.eastcompany.lunachatwebhook;

import com.github.ucchyocean.lc3.channel.Channel;
import com.github.ucchyocean.lc3.member.ChannelMember;
import com.github.ucchyocean.lc3.member.ChannelMemberVelocity;
import com.github.ucchyocean.lc3.velocity.event.LunaChatVelocityChannelChatEvent;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import com.google.gson.JsonParser;
import com.google.gson.JsonElement;
import com.google.inject.Inject;
import com.velocitypowered.api.event.PostOrder;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Dependency;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.scheduler.ScheduledTask;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * LunaChat のチャンネルでの発言を、そのまま HTTP で外に送るだけの中継プラグイン。
 *
 * LunaChat の LunaChatVelocityChannelChatEvent で受けるので、グローバル・ふつうのチャンネル・/tell などの個人チャットも、
 * /ch やクイック発言で送ったものも取れる。LunaChat を通らない発言（/say・コンソール・チャンネルに入っていない人）は取れない。
 * どれを記録するか（秘密のチャンネルを外すかなど）は受け取る側で決める。
 */
@Plugin(
        id = "lunachatwebhook",
        name = "LunaChatWebhook",
        version = "1.0-SNAPSHOT",
        description = "LunaChat のチャンネルでの発言を HTTP で外に送る中継プラグイン",
        authors = {"eastcompany"},
        dependencies = {@Dependency(id = "lunachat")}
)
public final class LunaChatWebhook {

    private final ProxyServer proxy;
    private final Logger logger;
    private final Path dataDir;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    /** Web チャットを取りに行く間隔（秒） */
    static final int WEBCHAT_INTERVAL_SECONDS = 2;

    /** 全員分の一覧を送る間隔（秒）。受ける側はこの 3 倍届かなければ古いとみなす */
    static final int PLAYERS_INTERVAL_SECONDS = 30;

    /** POST 先（url にカンマ区切りで複数書ける） */
    private List<URI> urls = List.of();
    /** だれがどのサーバーにいるかの送り先（players_url、カンマ区切り。空なら送らない） */
    private List<URI> playersUrls = List.of();
    private String token = "";
    /** Dynmap の Web チャット欄での発言を取りに行く先（webchat_url。空なら取りに行かない） */
    private URI webChatUrl;
    private ScheduledTask webChatTimer;
    private final AtomicBoolean webChatBusy = new AtomicBoolean();
    private final AtomicBoolean webChatFailing = new AtomicBoolean();

    /** 入退室が続いたときにまとめて 1 回送るための予約 */
    private final AtomicBoolean playersPending = new AtomicBoolean();
    private ScheduledTask playersTimer;
    /** 一覧の送信に失敗し続けているか（ログを繰り返さないため） */
    private final AtomicBoolean playersFailing = new AtomicBoolean();

    @Inject
    public LunaChatWebhook(ProxyServer proxy, Logger logger, @DataDirectory Path dataDir) {
        this.proxy = proxy;
        this.logger = logger;
        this.dataDir = dataDir;
    }

    @Subscribe
    public void onInit(ProxyInitializeEvent event) {
        loadConfig();
        logger.info("LunaChatWebhook 起動：送り先 {}", urls);
        if (!playersUrls.isEmpty()) {
            logger.info("プレイヤー一覧の送り先 {}", playersUrls);
            // 前に落ちたときの古い一覧を消すため、起動したらすぐ送る。その後は決まった間隔で全員分を送る
            playersTimer = proxy.getScheduler().buildTask(this, this::sendPlayers)
                    .repeat(PLAYERS_INTERVAL_SECONDS, TimeUnit.SECONDS)
                    .schedule();
        }
        if (webChatUrl != null) {
            logger.info("Web チャットの取りに行く先 {}", webChatUrl);
            webChatTimer = proxy.getScheduler().buildTask(this, this::pollWebChat)
                    .repeat(WEBCHAT_INTERVAL_SECONDS, TimeUnit.SECONDS)
                    .schedule();
        }
    }

    /**
     * EastDynmapBridge にたまった Dynmap の Web チャット欄での発言を取りに行き、Velocity にいる全員に流す。
     */
    private void pollWebChat() {
        if (!webChatBusy.compareAndSet(false, true)) {
            return;
        }
        HttpRequest req = request(webChatUrl, new JsonObject(), Duration.ofSeconds(3));
        http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .whenComplete((res, err) -> {
                    webChatBusy.set(false);
                    if (err != null || res.statusCode() != 200) {
                        // 相手のサーバーが止まっている間は空振りする。ログは状態が変わったときだけ
                        if (webChatFailing.compareAndSet(false, true)) {
                            logger.warn("Web チャットを取りに行けませんでした（{}）: {}", webChatUrl,
                                    err != null ? err.toString() : "HTTP " + res.statusCode());
                        }
                        return;
                    }
                    if (webChatFailing.compareAndSet(true, false)) {
                        logger.info("Web チャットをまた取りに行けるようになりました（{}）", webChatUrl);
                    }
                    try {
                        JsonArray arr = JsonParser.parseString(res.body()).getAsJsonObject().getAsJsonArray("messages");
                        if (arr != null) {
                            for (JsonElement el : arr) {
                                JsonObject o = el.getAsJsonObject();
                                String name = o.has("name") ? o.get("name").getAsString() : "";
                                String message = o.has("message") ? o.get("message").getAsString() : "";
                                sendWebChat(name, message);
                            }
                        }
                    } catch (RuntimeException e) {
                        logger.warn("Web チャットの返事が読めませんでした: {}", e.toString());
                    }
                });
    }

    /** Velocity にいる全員に、ふつうのメッセージとして流す（LunaChat は通さない） */
    private void sendWebChat(String name, String message) {
        if (message.isBlank()) {
            return;
        }
        Component text = Component.text()
                .append(Component.text("[WEB] ", NamedTextColor.DARK_GREEN))
                .append(Component.text(name.isBlank() ? "" : name + ": ", NamedTextColor.WHITE))
                .append(Component.text(message, NamedTextColor.WHITE))
                .build();
        proxy.sendMessage(text);
    }

    /** サーバーに入った・移った（移り終わった後） */
    @Subscribe
    public void onServerPostConnect(ServerPostConnectEvent event) {
        schedulePlayers();
    }

    /** Velocity から抜けた（キックや、いたサーバーが止まって行き先が無かった場合も） */
    @Subscribe
    public void onDisconnect(DisconnectEvent event) {
        schedulePlayers();
    }

    /** Velocity が止まるときは、空の一覧を送って「だれもいない」と伝える */
    @Subscribe
    public void onShutdown(ProxyShutdownEvent event) {
        if (playersTimer != null) {
            playersTimer.cancel();
        }
        if (webChatTimer != null) {
            webChatTimer.cancel();
        }
        if (playersUrls.isEmpty()) {
            return;
        }
        JsonObject json = playersJson(true);
        for (URI url : playersUrls) {
            try {
                // 止まる直前なので、待って確実に送る（長くは待たない）
                http.send(request(url, json, Duration.ofSeconds(2)), HttpResponse.BodyHandlers.discarding());
            } catch (IOException | InterruptedException e) {
                logger.warn("終了の知らせを送れませんでした（{}）: {}", url, e.toString());
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /** 入退室は続けて起きやすいので、1 秒待ってからまとめて 1 回送る（抜けた人が一覧から消えた後になる） */
    private void schedulePlayers() {
        if (playersUrls.isEmpty() || !playersPending.compareAndSet(false, true)) {
            return;
        }
        proxy.getScheduler().buildTask(this, () -> {
            playersPending.set(false);
            sendPlayers();
        }).delay(1, TimeUnit.SECONDS).schedule();
    }

    private void sendPlayers() {
        JsonObject json = playersJson(false);
        for (URI url : playersUrls) {
            http.sendAsync(request(url, json, Duration.ofSeconds(5)), HttpResponse.BodyHandlers.discarding())
                    .whenComplete((res, err) -> {
                        // 送り先が止まっている間、30 秒ごとに同じ警告が出ないよう、変わったときだけ書く
                        boolean failed = err != null || res.statusCode() >= 300;
                        if (failed && playersFailing.compareAndSet(false, true)) {
                            logger.warn("プレイヤー一覧を送れませんでした（{}）: {}", url,
                                    err != null ? err.toString() : "HTTP " + res.statusCode());
                        } else if (!failed && playersFailing.compareAndSet(true, false)) {
                            logger.info("プレイヤー一覧をまた送れるようになりました（{}）", url);
                        }
                    });
        }
    }

    /**
     * だれがどのサーバーにいるか。
     * <pre>
     * players   [{name, uuid, server}]（サーバーにまだ入っていない人は入れない）
     * interval  全員分を送る間隔（秒）
     * shutdown  Velocity が止まるところか
     * time      作った時刻（ミリ秒）
     * </pre>
     */
    private JsonObject playersJson(boolean shutdown) {
        JsonArray players = new JsonArray();
        if (!shutdown) {
            for (Player p : proxy.getAllPlayers()) {
                p.getCurrentServer().ifPresent(conn -> {
                    JsonObject o = new JsonObject();
                    o.addProperty("name", p.getUsername());
                    o.addProperty("uuid", p.getUniqueId().toString());
                    o.addProperty("server", conn.getServerInfo().getName());
                    players.add(o);
                });
            }
        }
        JsonObject json = new JsonObject();
        json.add("players", players);
        json.addProperty("interval", PLAYERS_INTERVAL_SECONDS);
        json.addProperty("shutdown", shutdown);
        json.addProperty("time", System.currentTimeMillis());
        return json;
    }

    private void loadConfig() {
        Path file = dataDir.resolve("config.properties");
        Properties p = new Properties();
        try {
            Files.createDirectories(dataDir);
            if (Files.notExists(file)) {
                p.setProperty("url", "http://127.0.0.1:8261/chat");
                p.setProperty("players_url", "");
                p.setProperty("webchat_url", "");
                p.setProperty("token", "");
                try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                    p.store(w, "LunaChatWebhook: url = 発言の POST 先（カンマ区切りで複数可）, players_url = だれがどのサーバーにいるかの POST 先（空なら送らない）, webchat_url = Dynmap の Web チャットを取りに行く先（空なら取りに行かない）, token = Authorization: Bearer に付ける値（空なら付けない）");
                }
            }
            try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                p.load(r);
            }
        } catch (IOException e) {
            logger.error("config.properties を読めませんでした", e);
        }
        urls = parseUrls("url", p.getProperty("url", "http://127.0.0.1:8261/chat"));
        playersUrls = parseUrls("players_url", p.getProperty("players_url", ""));
        token = p.getProperty("token", "").trim();
        List<URI> wc = parseUrls("webchat_url", p.getProperty("webchat_url", ""));
        webChatUrl = wc.isEmpty() ? null : wc.get(0);
    }

    /**
     * LunaChat がチャンネルの発言を決めたとき（配る前）。ほかのプラグインが止めたかも分かるよう、最後に受ける。
     * 送る JSON：
     * <pre>
     * player    発言した人の名前
     * uuid      プレイヤーなら UUID（コンソールなどは null）
     * server    いるサーバー（分からなければ null）
     * channel   チャンネル名（/tell などの個人チャットもチャンネルになる）
     * personal  個人チャットか
     * global    LunaChat の config の globalChannel か
     * message   みんなに見える発言（NG ワードを伏せた後）
     * original  元の発言
     * cancelled ほかのプラグインに止められて、だれにも届かなかったか
     * time      受けた時刻（ミリ秒）
     * </pre>
     */
    @Subscribe(order = PostOrder.LAST)
    public void onChannelChat(LunaChatVelocityChannelChatEvent event) {
        ChannelMember member = event.getMember();
        if (member == null) {
            return;
        }
        // ロビーの LunaChat から回ってきた発言は ChannelMemberOther になり、Velocity のプレイヤーを持たないので名前で探す
        Player player = member instanceof ChannelMemberVelocity velocity
                ? velocity.getPlayer()
                : proxy.getPlayer(member.getName()).orElse(null);
        String server = member.getServerName();
        if ((server == null || server.isEmpty()) && player != null) {
            server = player.getCurrentServer().map(s -> s.getServerInfo().getName()).orElse(null);
        }
        Channel channel = event.getChannel();

        JsonObject json = new JsonObject();
        json.addProperty("player", member.getName());
        json.addProperty("uuid", player == null ? null : player.getUniqueId().toString());
        json.addProperty("server", server == null || server.isEmpty() ? null : server);
        json.addProperty("channel", event.getChannelName());
        json.addProperty("personal", channel != null && channel.isPersonalChat());
        json.addProperty("global", channel != null && channel.isGlobalChannel());
        json.addProperty("message", event.getNgMaskedMessage());
        json.addProperty("original", event.getOriginalMessage());
        json.addProperty("cancelled", event.isCancelled());
        json.addProperty("time", System.currentTimeMillis());

        send(json);
    }

    private List<URI> parseUrls(String key, String value) {
        List<URI> list = new ArrayList<>();
        for (String s : value.split(",")) {
            if (!s.isBlank()) {
                try {
                    list.add(URI.create(s.trim()));
                } catch (IllegalArgumentException e) {
                    logger.error("{} の書き方がおかしいので飛ばします: {}", key, s.trim());
                }
            }
        }
        return List.copyOf(list);
    }

    private void send(JsonObject json) {
        for (URI url : urls) {
            send(url, json);
        }
    }

    private HttpRequest request(URI url, JsonObject json, Duration timeout) {
        HttpRequest.Builder req = HttpRequest.newBuilder(url)
                .timeout(timeout)
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(json.toString(), StandardCharsets.UTF_8));
        if (!token.isEmpty()) {
            req.header("Authorization", "Bearer " + token);
        }
        return req.build();
    }

    private void send(URI url, JsonObject json) {
        http.sendAsync(request(url, json, Duration.ofSeconds(5)), HttpResponse.BodyHandlers.discarding())
                .whenComplete((res, err) -> {
                    if (err != null) {
                        logger.warn("送信失敗（{}）: {}", url, err.toString());
                    } else if (res.statusCode() >= 300) {
                        logger.warn("送信先がエラーを返しました（{}）: HTTP {}", url, res.statusCode());
                    }
                });
    }
}
