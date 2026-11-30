package fun.vespera.dialogAuthVelocity;

import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ServerConnection;
import net.kyori.adventure.text.minimessage.MiniMessage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

public class LicenseCommand implements SimpleCommand {
    private final DialogAuthVelocity plugin;
    private final MiniMessage mm = MiniMessage.miniMessage();
    private final HttpClient httpClient;

    public LicenseCommand(DialogAuthVelocity plugin) {
        this.plugin = plugin;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    private String getMessage(String path, String def) {
        return plugin.getConfig().node("messages", path).getString(def);
    }

    @Override
    public void execute(Invocation invocation) {
        CommandSource source = invocation.source();
        if (!(source instanceof Player player)) return;

        Optional<ServerConnection> serverOpt = player.getCurrentServer();
        if (serverOpt.isEmpty()) {
            player.sendMessage(mm.deserialize(getMessage("license_api_error", "<red>Internal error: Failed to contact the game server to save status. Please contact administration.")));
            return;
        }

        // ask Paper plugin to open the password-protected license Dialog
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             DataOutputStream out = new DataOutputStream(baos)) {
            out.writeUTF("OPEN_DIALOG");
            serverOpt.get().sendPluginMessage(DialogAuthVelocity.LICENSE_CHANNEL, baos.toByteArray());
        } catch (IOException e) {
            plugin.getLogger().error("Failed to send OPEN_DIALOG plugin message for " + player.getUsername(), e);
            player.sendMessage(mm.deserialize(getMessage("license_api_error", "<red>Internal error: Failed to contact the game server to save status. Please contact administration.")));
        }
    }

    @Subscribe
    public void onPluginMessage(PluginMessageEvent event) {
        if (!DialogAuthVelocity.LICENSE_CHANNEL.equals(event.getIdentifier())) {
            return;
        }

        // block client-originated messages on this channel
        if (!(event.getSource() instanceof ServerConnection serverConn)) {
            event.setResult(PluginMessageEvent.ForwardResult.handled());
            return;
        }

        event.setResult(PluginMessageEvent.ForwardResult.handled());
        Player player = serverConn.getPlayer();

        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(event.getData()))) {
            String action = in.readUTF();
            if (!"VERIFY_LINK".equals(action)) {
                return;
            }

            String username = player.getUsername();
            player.sendMessage(mm.deserialize(getMessage("checking_license", "<yellow>Checking license...")));

            checkMojangAPI(username).thenAccept(hasLicense -> {
                if (hasLicense) {
                    setPremiumViaAPI(username, true).thenAccept(success -> {
                        if (success) {
                            player.sendMessage(mm.deserialize(getMessage("license_confirmed", "<green>License successfully verified! <yellow>Please reconnect to the server for changes to take effect.")));
                        } else {
                            player.sendMessage(mm.deserialize(getMessage("license_api_error", "<red>Internal error: Failed to contact the game server to save status. Please contact administration.")));
                        }
                    });
                } else {
                    player.sendMessage(mm.deserialize(getMessage("no_license_found", "<red>Couldn't find a Minecraft license account with this nickname!")));
                }
            });
        } catch (IOException e) {
            plugin.getLogger().error("Failed to read license plugin message from backend", e);
        }
    }

    // asking mojang: is there premium player with this username?
    private CompletableFuture<Boolean> checkMojangAPI(String username) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                String encoded = URLEncoder.encode(username, StandardCharsets.UTF_8);
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create("https://api.mojang.com/users/profiles/minecraft/" + encoded))
                        .timeout(Duration.ofSeconds(5))
                        .GET()
                        .build();
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                return response.statusCode() == 200;
            } catch (Exception e) {
                plugin.getLogger().error("an error occurred while checking license with Mojang API (is mojang/microsoft down?)", e);
                return false;
            }
        });
    }

    // asking paper plugin to change isPremium in db
    private CompletableFuture<Boolean> setPremiumViaAPI(String username, boolean status) {
        String host = plugin.getConfig().node("api", "host").getString("127.0.0.1");
        int port = plugin.getConfig().node("api", "port").getInt(8080);
        String token = plugin.getConfig().node("api", "token").getString("");

        return CompletableFuture.supplyAsync(() -> {
            try {
                String requestBody = "username=" + URLEncoder.encode(username, StandardCharsets.UTF_8)
                        + "&status=" + status;

                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create("http://" + host + ":" + port + "/api/setPremium"))
                        .header("Authorization", "Bearer " + token)
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .timeout(Duration.ofSeconds(3))
                        .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                        .build();

                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

                if (response.statusCode() == 401) {
                    plugin.getLogger().error("Unauthorized API request, check if API-tokens match in Paper and Velocity configs");
                    return false;
                }

                return response.statusCode() == 200 && "success".equals(response.body());
            } catch (Exception e) {
                plugin.getLogger().error("Cant connect to API, check plugin settings", e);
                return false;
            }
        });
    }
}
