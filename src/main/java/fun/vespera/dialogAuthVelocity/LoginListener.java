package fun.vespera.dialogAuthVelocity;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.velocitypowered.api.event.EventTask;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.PreLoginEvent;
import com.velocitypowered.api.event.player.GameProfileRequestEvent;
import com.velocitypowered.api.util.GameProfile;
import net.kyori.adventure.text.minimessage.MiniMessage;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public class LoginListener {
    private final DialogAuthVelocity plugin;
    private final HttpClient httpClient;
    private final MiniMessage mm = MiniMessage.miniMessage();

    private final Cache<String, String> canonicalUsernames = CacheBuilder.newBuilder()
            .expireAfterWrite(1, TimeUnit.MINUTES)
            .maximumSize(10_000)
            .build();

    public LoginListener(DialogAuthVelocity plugin) {
        this.plugin = plugin;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
    }

    @Subscribe
    public EventTask onPreLogin(PreLoginEvent event) {
        return EventTask.async(() -> {
            String username = event.getUsername();
            String host = plugin.getConfig().node("api", "host").getString("127.0.0.1");
            int port = plugin.getConfig().node("api", "port").getInt(8080);
            String token = plugin.getConfig().node("api", "token").getString("");
            String denyMsg = plugin.getConfig().node("messages", "api_unavailable")
                    .getString("<red>Authentication server is temporarily unavailable. Please try again later.");

            String ip = event.getConnection().getRemoteAddress().getAddress().getHostAddress();

            try {
                String encodedUser = URLEncoder.encode(username, StandardCharsets.UTF_8);
                String encodedIp = URLEncoder.encode(ip, StandardCharsets.UTF_8);

                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create("http://" + host + ":" + port + "/api/isPremium?username=" + encodedUser + "&ip=" + encodedIp))
                        .header("Authorization", "Bearer " + token)
                        .timeout(Duration.ofSeconds(3))
                        .GET()
                        .build();

                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

                if (response.statusCode() == 200) {
                    if ("true".equalsIgnoreCase(response.body())) {
                        response.headers().firstValue("X-Canonical-Username").ifPresent(canonical ->
                                canonicalUsernames.put(username.toLowerCase(Locale.ROOT), canonical));
                        event.setResult(PreLoginEvent.PreLoginComponentResult.forceOnlineMode());
                        return;
                    } else if ("false".equalsIgnoreCase(response.body())) {
                        event.setResult(PreLoginEvent.PreLoginComponentResult.forceOfflineMode());
                        return;
                    }
                } else if (response.statusCode() == 401) {
                    plugin.getLogger().error("Unauthorized API request, check if API-tokens match in Paper and Velocity configs");
                } else {
                    plugin.getLogger().error("Unexpected API response code {} for {}", response.statusCode(), username);
                }
            } catch (Exception e) {
                plugin.getLogger().error("Cant connect to API to check: " + username, e);
            }

            // fail-closed: deny login when API cannot verify premium status
            event.setResult(PreLoginEvent.PreLoginComponentResult.denied(mm.deserialize(denyMsg)));
        });
    }

    // spoofing UUID so offline progress persists after linking /license
    @Subscribe
    public void onGameProfileRequest(GameProfileRequestEvent event) {
        String key = event.getUsername().toLowerCase(Locale.ROOT);
        String canonical = canonicalUsernames.asMap().remove(key);
        String targetName = (canonical != null) ? canonical : event.getUsername();

        String offlineIdString = "OfflinePlayer:" + targetName;
        UUID offlineUUID = UUID.nameUUIDFromBytes(offlineIdString.getBytes(StandardCharsets.UTF_8));

        GameProfile originalProfile = event.getGameProfile();
        event.setGameProfile(originalProfile.withId(offlineUUID));
    }
}
