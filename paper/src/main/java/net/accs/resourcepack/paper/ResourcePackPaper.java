package net.accs.resourcepack.paper;

import net.accs.resourcepack.common.ConnectionSession;
import net.accs.resourcepack.common.BackendStatusProtocol;
import net.accs.resourcepack.common.MarkerCheckProtocol;
import net.accs.resourcepack.common.PackDistributionProtocol;
import net.accs.resourcepack.common.PublishedPackManifest;
import net.accs.resourcepack.common.ResourcePackConfig;
import net.accs.resourcepack.common.ResourcePackConfigKeys;
import net.accs.resourcepack.common.SessionRegistry;
import net.accs.resourcepack.common.VerificationMethod;
import net.accs.resourcepack.common.VerificationResult;
import net.accs.resourcepack.common.VerificationState;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.PluginMessageListener;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class ResourcePackPaper extends JavaPlugin implements Listener, CommandExecutor, PluginMessageListener {
    public static final String CHANNEL = "accs:resourcepack";
    public static final String MARKER_CHANNEL = "accs:rp_check";
    public static final String DISTRIBUTION_CHANNEL = "accs:pack_distribution";
    private final SessionRegistry sessions = new SessionRegistry();
    private final Map<UUID, PendingDelivery> pendingDelivery = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> proxyConnections = new ConcurrentHashMap<>();
    private final Map<UUID, PendingMarker> pendingMarkers = new ConcurrentHashMap<>();
    private final Map<UUID, PendingDistribution> pendingDistributions = new ConcurrentHashMap<>();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL).build();
    private ResourcePackConfig config;
    private URI manifestUri;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadValidatedConfig();
        getServer().getMessenger().registerIncomingPluginChannel(this, CHANNEL, this);
        getServer().getMessenger().registerOutgoingPluginChannel(this, CHANNEL);
        getServer().getMessenger().registerIncomingPluginChannel(this, MARKER_CHANNEL, this);
        getServer().getMessenger().registerOutgoingPluginChannel(this, MARKER_CHANNEL);
        getServer().getMessenger().registerIncomingPluginChannel(this, DISTRIBUTION_CHANNEL, this);
        getServer().getMessenger().registerOutgoingPluginChannel(this, DISTRIBUTION_CHANNEL);
        Bukkit.getPluginManager().registerEvents(this, this);
        if (getCommand("resourcepack") != null) getCommand("resourcepack").setExecutor(this);
    }

    private void loadValidatedConfig() {
        String url = getConfig().getString("resource-pack.download-url", "").trim();
        URI uri = url.isEmpty() ? null : URI.create(url);
        ResourcePackConfig loaded = new ResourcePackConfig(ResourcePackConfigKeys.TRANSLATION_KEY,
                getConfig().getString("resource-pack.required-version", "1.0.0"), Set.of(), uri,
                getConfig().getInt("verification.timeout-ms", 5000),
                getConfig().getInt("verification.max-retries", 1), false);
        config = loaded;
        String manifest = getConfig().getString("resource-pack.manifest-url", "").trim();
        manifestUri = manifest.isEmpty() ? null : URI.create(manifest);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        sessions.connect(event.getPlayer().getUniqueId(), config.requiredVersion());
        event.getPlayer().sendMessage(Component.text("[ACCS ResourcePack] Automatically checking only accs.resourcepack.version for compatibility."));
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (event.getPlayer().isOnline()) {
                try { startDistribution(event.getPlayer()); }
                catch (IllegalStateException exception) { event.getPlayer().sendMessage(Component.text(exception.getMessage())); }
            }
        }, 1L);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        sessions.disconnect(event.getPlayer().getUniqueId());
        pendingDelivery.remove(event.getPlayer().getUniqueId());
        proxyConnections.remove(event.getPlayer().getUniqueId());
        pendingMarkers.remove(event.getPlayer().getUniqueId());
        pendingDistributions.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onPackStatus(PlayerResourcePackStatusEvent event) {
        PendingDelivery expected = pendingDelivery.get(event.getPlayer().getUniqueId());
        if (expected == null || !expected.packId().equals(event.getID())) return;
        if (event.getStatus() == PlayerResourcePackStatusEvent.Status.SUCCESSFULLY_LOADED) {
            pendingDelivery.remove(event.getPlayer().getUniqueId(), expected);
            sessions.complete(event.getPlayer().getUniqueId(), expected.connectionId(),
                    VerificationResult.verified(VerificationMethod.VANILLA_RESOURCE_PACK,
                            config.requiredVersion()), config);
            reportStatus(event.getPlayer(), VerificationState.VERIFIED);
        } else if (event.getStatus() != PlayerResourcePackStatusEvent.Status.ACCEPTED
                && event.getStatus() != PlayerResourcePackStatusEvent.Status.DOWNLOADED) {
            pendingDelivery.remove(event.getPlayer().getUniqueId(), expected);
            sessions.complete(event.getPlayer().getUniqueId(), expected.connectionId(),
                    new VerificationResult(VerificationState.INCONCLUSIVE, VerificationMethod.VANILLA_RESOURCE_PACK,
                            Optional.empty(), event.getStatus().name()), config);
            reportStatus(event.getPlayer(), VerificationState.INCONCLUSIVE);
        }
    }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (MARKER_CHANNEL.equals(channel)) {
            onMarkerResponse(player, message);
            return;
        }
        if (DISTRIBUTION_CHANNEL.equals(channel)) {
            onDistributionResponse(player, message);
            return;
        }
        if (!CHANNEL.equals(channel) || message.length > 256) return;
        String secret = getConfig().getString("velocity.shared-secret", "");
        if (secret.length() < 32) return;
        try {
            BackendStatusProtocol.Decoded decoded = BackendStatusProtocol.decode(message, secret);
            if (decoded instanceof BackendStatusProtocol.Connection connection
                    && connection.playerId().equals(player.getUniqueId())) {
                proxyConnections.put(player.getUniqueId(), connection.connectionId());
            }
        } catch (IllegalArgumentException ignored) { /* Untrusted client input; reject silently. */ }
    }

    private void reportStatus(Player player, VerificationState state) {
        String secret = getConfig().getString("velocity.shared-secret", "");
        UUID connectionId = proxyConnections.get(player.getUniqueId());
        if (secret.length() < 32 || connectionId == null) return;
        byte[] payload = BackendStatusProtocol.encodeStatus(new BackendStatusProtocol.Status(
                player.getUniqueId(), connectionId, config.requiredVersion(), state), secret);
        player.sendPluginMessage(this, CHANNEL, payload);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("accs.resourcepack.use")) {
            sender.sendMessage(Component.text("You do not have permission to use this command."));
            return true;
        }
        if (!(sender instanceof Player player)) {
            sender.sendMessage(Component.text("This command requires a player."));
            return true;
        }
        ConnectionSession session = sessions.get(player.getUniqueId());
        if (session == null) session = sessions.connect(player.getUniqueId(), config.requiredVersion());
        if (args.length == 0 || args[0].equalsIgnoreCase("status")) {
            ConnectionSession.Snapshot snapshot = session.snapshot();
            player.sendMessage(Component.text("State: " + snapshot.state() + " | Required: " + snapshot.requiredVersion()));
            return true;
        }
        switch (args[0].toLowerCase()) {
            case "verify" -> {
                try { requestMarkerCheck(player, session); }
                catch (IllegalStateException exception) { player.sendMessage(Component.text(exception.getMessage())); }
            }
            case "delivery" -> sendPack(player, session);
            default -> player.sendMessage(Component.text("Usage: /resourcepack <verify|delivery|status>"));
        }
        return true;
    }

    private void requestMarkerCheck(Player player, ConnectionSession session) {
        session.begin(VerificationMethod.TRANSLATION_MARKER, config.requireConsent());
        UUID requestId = UUID.randomUUID();
        PendingMarker pending = new PendingMarker(requestId, session.connectionId());
        pendingMarkers.put(player.getUniqueId(), pending);
        // Reverification revokes any earlier success before the new response arrives.
        reportStatus(player, VerificationState.INCONCLUSIVE);
        player.sendPluginMessage(this, MARKER_CHANNEL, MarkerCheckProtocol.request(requestId));
        long ticks = Math.max(1, (config.timeoutMillis() + 49L) / 50L);
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (!pendingMarkers.remove(player.getUniqueId(), pending)) return;
            sessions.complete(player.getUniqueId(), pending.connectionId(),
                    new VerificationResult(VerificationState.TIMEOUT, VerificationMethod.TRANSLATION_MARKER,
                            Optional.empty(), "No client companion response before timeout"), config);
            reportStatus(player, VerificationState.INCONCLUSIVE);
            player.sendMessage(Component.text("ACCS marker check timed out. Confirm the client companion is installed."));
        }, ticks);
        player.sendMessage(Component.text("Requested the ACCS marker from your active resource stack."));
    }

    private void onMarkerResponse(Player player, byte[] message) {
        MarkerCheckProtocol.Message response;
        try { response = MarkerCheckProtocol.decode(message); }
        catch (IllegalArgumentException ignored) { return; }
        if (response.kind() != MarkerCheckProtocol.RESPONSE) return;
        PendingMarker pending = pendingMarkers.get(player.getUniqueId());
        if (pending == null || !pending.requestId().equals(response.requestId())
                || !pendingMarkers.remove(player.getUniqueId(), pending)) return;
        ConnectionSession session = sessions.get(player.getUniqueId());
        if (session == null) return;
        VerificationResult result = new VerificationResult(VerificationState.VERIFIED,
                VerificationMethod.TRANSLATION_MARKER, Optional.of(response.value()), "Client marker response");
        if (!sessions.complete(player.getUniqueId(), pending.connectionId(), result, config)) return;
        VerificationState state = session.snapshot().state();
        reportStatus(player, state);
        player.sendMessage(Component.text(state == VerificationState.VERIFIED
                ? "ACCS resource pack version verified." : "ACCS resource pack version does not match the required version."));
    }

    private record PendingMarker(UUID requestId, UUID connectionId) { }

    private void startDistribution(Player player) {
        if (manifestUri == null) {
            requestMarkerCheck(player, ensureSession(player));
            return;
        }
        PublishedPackManifest.fetch(http, manifestUri).whenComplete((manifest, failure) ->
                Bukkit.getScheduler().runTask(this, () -> {
                    if (!player.isOnline()) return;
                    if (failure != null) {
                        player.sendMessage(Component.text("ACCSCompanion | Resource pack manifest is unavailable; using the configured fallback version."));
                        requestMarkerCheck(player, ensureSession(player));
                        return;
                    }
                    config = new ResourcePackConfig(ResourcePackConfigKeys.TRANSLATION_KEY, manifest.version(), Set.of(),
                            manifest.downloadUri(), config.timeoutMillis(), config.maxRetries(), false);
                    ConnectionSession session = sessions.connect(player.getUniqueId(), config.requiredVersion());
                    UUID requestId = UUID.randomUUID();
                    PendingDistribution pending = new PendingDistribution(requestId, session.connectionId());
                    pendingDistributions.put(player.getUniqueId(), pending);
                    player.sendPluginMessage(this, DISTRIBUTION_CHANNEL, PackDistributionProtocol.offer(requestId, manifestUri));
                    player.sendMessage(Component.text("ACCSCompanion | Checking for resource pack updates."));
                    Bukkit.getScheduler().runTaskLater(this, () -> {
                        if (pendingDistributions.remove(player.getUniqueId(), pending))
                            player.sendMessage(Component.text("ACCSCompanion | Resource pack update timed out."));
                    }, 20L * 120L);
                }));
    }

    private ConnectionSession ensureSession(Player player) {
        ConnectionSession session = sessions.get(player.getUniqueId());
        return session == null ? sessions.connect(player.getUniqueId(), config.requiredVersion()) : session;
    }

    private void onDistributionResponse(Player player, byte[] data) {
        PackDistributionProtocol.Message message;
        try { message = PackDistributionProtocol.decode(data); }
        catch (IllegalArgumentException ignored) { return; }
        PendingDistribution pending = pendingDistributions.get(player.getUniqueId());
        if (pending == null || !pending.requestId().equals(message.requestId())
                || !pendingDistributions.remove(player.getUniqueId(), pending)) return;
        if (message.kind() == PackDistributionProtocol.FAILED) {
            player.sendMessage(Component.text("ACCSCompanion | Resource pack update failed: " + message.value()));
            return;
        }
        ConnectionSession session = sessions.get(player.getUniqueId());
        if (message.kind() == PackDistributionProtocol.READY && session != null
                && session.connectionId().equals(pending.connectionId())) requestMarkerCheck(player, session);
    }

    private record PendingDistribution(UUID requestId, UUID connectionId) { }

    private void sendPack(Player player, ConnectionSession session) {
        if (config.downloadUri() == null) {
            player.sendMessage(Component.text("Standard pack delivery is not configured."));
            return;
        }
        String sha1 = getConfig().getString("resource-pack.download-sha1", "").trim();
        byte[] hash;
        try {
            if (!sha1.matches("(?i)[0-9a-f]{40}")) throw new IllegalArgumentException();
            hash = HexFormat.of().parseHex(sha1);
        } catch (IllegalArgumentException exception) {
            player.sendMessage(Component.text("Configure a 40-character SHA-1 in resource-pack.download-sha1."));
            return;
        }
        try {
            session.begin(VerificationMethod.VANILLA_RESOURCE_PACK);
            UUID requestId = UUID.randomUUID();
            PendingDelivery pending = new PendingDelivery(requestId, session.connectionId());
            pendingDelivery.put(player.getUniqueId(), pending);
            player.addResourcePack(requestId, config.downloadUri().toString(), hash,
                    "ACCS ResourcePack " + config.requiredVersion(), false);
            long ticks = Math.max(1, (config.timeoutMillis() + 49L) / 50L);
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (!pendingDelivery.remove(player.getUniqueId(), pending)) return;
                sessions.complete(player.getUniqueId(), pending.connectionId(),
                        new VerificationResult(VerificationState.TIMEOUT, VerificationMethod.VANILLA_RESOURCE_PACK,
                                Optional.empty(), "No pack status response before timeout"), config);
                reportStatus(player, VerificationState.INCONCLUSIVE);
            }, ticks);
            player.sendMessage(Component.text("The standard Minecraft resource pack prompt was sent."));
        } catch (IllegalStateException exception) {
            player.sendMessage(Component.text("A verification request is already pending."));
        }
    }

    private record PendingDelivery(UUID packId, UUID connectionId) { }
}
