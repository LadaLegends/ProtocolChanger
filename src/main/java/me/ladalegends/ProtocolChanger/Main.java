package me.ladalegends.ProtocolChanger;

import com.google.inject.Inject;
import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.PostOrder;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyPingEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.ConsoleCommandSource;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.ServerPing;
import net.kyori.adventure.text.Component;
import org.bstats.velocity.Metrics;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.EnumMap;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Plugin(
        id = "protocolchanger",
        name = "ProtocolChanger",
        version = Main.VERSION,
        description = "Lightweight Velocity plugin for spoofing protocol version and server name in server pings.",
        authors = {"LadaLegends"}
)
public class Main {

    static final String VERSION = "1.3.2";

    private static final int BSTATS_PLUGIN_ID = 36123;

    private static final String DEFAULT_NAME = "Velocity Server";
    private static final int DEFAULT_PROTOCOL = 767;
    private static final String CONFIG_FILE_NAME = "config.properties";
    private static final String KEY_NAME = "name";
    private static final String KEY_PROTOCOL = "protocol";
    private static final String KEY_PROTOCOL_RANGE = "protocol-range";
    private static final String KEY_METRICS = "metrics";
    private static final String VERSIONS_PLACEHOLDER = "{versions}";

    private static final Pattern RANGE_PATTERN = Pattern.compile("(\\d+)(?:\\s*-\\s*(\\d+))?");

    private static final String TEMPLATE_NAME = """
            # Server name shown to clients with an incompatible version.
            # With protocol-range, {versions} is replaced by the game versions.
            # Without the placeholder, the versions are added after the name.
            name=Velocity Server
            """;
    private static final String TEMPLATE_PROTOCOL = """
            # Used only when protocol-range is empty
            protocol=767
            """;
    private static final String TEMPLATE_PROTOCOL_RANGE = """
            # Supported client protocols, for example 763-767. Overrides protocol.
            # A single number is also allowed. Empty value disables the range.
            # Works only for protocols known to your Velocity version.
            protocol-range=
            """;
    private static final String TEMPLATE_METRICS = """
            # Anonymous bStats metrics (true/false). Applied on /pc
            metrics=true
            """;

    private final Logger logger;
    private final Path dataDir;
    private final ProxyServer proxy;
    private final Metrics.Factory metricsFactory;

    private volatile Settings settings =
            Settings.create(DEFAULT_NAME, DEFAULT_PROTOCOL, ProtocolRange.DISABLED, false);
    private Metrics metrics;

    @Inject
    public Main(@DataDirectory Path dataDir, Logger logger, ProxyServer proxy, Metrics.Factory metricsFactory) {
        this.dataDir = dataDir;
        this.logger = logger;
        this.proxy = proxy;
        this.metricsFactory = metricsFactory;
    }

    @Subscribe
    public void onProxyInitialize(ProxyInitializeEvent event) {
        try {
            loadConfiguration();
        } catch (IOException e) {
            logger.error("Failed to load configuration, falling back to defaults ({}={}, {}={})",
                    KEY_NAME, DEFAULT_NAME, KEY_PROTOCOL, DEFAULT_PROTOCOL, e);
        }

        proxy.getCommandManager().register(
                proxy.getCommandManager().metaBuilder("protocolchanger")
                        .aliases("pc")
                        .plugin(this)
                        .build(),
                new ReloadCommand()
        );
    }

    @Subscribe
    public void onProxyShutdown(ProxyShutdownEvent event) {
        updateMetrics(false);
    }

    private synchronized void loadConfiguration() throws IOException {
        Files.createDirectories(dataDir);

        Path configFile = dataDir.resolve(CONFIG_FILE_NAME);
        String content = Files.exists(configFile)
                ? Files.readString(configFile, StandardCharsets.UTF_8)
                : "# ProtocolChanger config\n";

        Properties props = parse(content);
        String updated = appendIfMissing(content, props, KEY_NAME, TEMPLATE_NAME);
        updated = appendIfMissing(updated, props, KEY_PROTOCOL, TEMPLATE_PROTOCOL);
        updated = appendIfMissing(updated, props, KEY_PROTOCOL_RANGE, TEMPLATE_PROTOCOL_RANGE);
        updated = appendIfMissing(updated, props, KEY_METRICS, TEMPLATE_METRICS);

        if (!updated.equals(content) || Files.notExists(configFile)) {
            writeConfigAtomically(configFile, updated);
            props = parse(updated);
        }

        settings = Settings.create(
                props.getProperty(KEY_NAME, DEFAULT_NAME),
                parseProtocol(props.getProperty(KEY_PROTOCOL, "")),
                parseRange(props.getProperty(KEY_PROTOCOL_RANGE, "")),
                parseMetrics(props.getProperty(KEY_METRICS, "true")));

        updateMetrics(settings.metrics());
    }

    private static Properties parse(String content) throws IOException {
        Properties props = new Properties();
        try {
            props.load(new StringReader(content));
        } catch (IllegalArgumentException e) {
            throw new IOException("Malformed config file", e);
        }
        return props;
    }

    private static String appendIfMissing(String content, Properties props, String key, String block) {
        if (props.containsKey(key)) return content;
        String separator = content.endsWith("\n") ? "" : "\n";
        return content + separator + "\n" + block;
    }

    private void writeConfigAtomically(Path target, String content) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private int parseProtocol(String value) {
        try {
            int protocol = Integer.parseInt(value.trim());
            if (protocol >= 0) return protocol;
        } catch (NumberFormatException ignored) {
        }
        logger.warn("Invalid '{}' value '{}', falling back to {}", KEY_PROTOCOL, value, DEFAULT_PROTOCOL);
        return DEFAULT_PROTOCOL;
    }

    private ProtocolRange parseRange(String value) {
        String trimmed = value.trim();
        if (trimmed.isEmpty()) return ProtocolRange.DISABLED;

        Matcher matcher = RANGE_PATTERN.matcher(trimmed);
        if (matcher.matches()) {
            try {
                int min = Integer.parseInt(matcher.group(1));
                int max = matcher.group(2) == null ? min : Integer.parseInt(matcher.group(2));
                if (min <= max) return new ProtocolRange(min, max);
            } catch (NumberFormatException ignored) {
            }
        }
        logger.warn("Invalid '{}' value '{}' (expected for example 763-767), range disabled",
                KEY_PROTOCOL_RANGE, value);
        return ProtocolRange.DISABLED;
    }

    private boolean parseMetrics(String value) {
        String trimmed = value.trim();
        if (trimmed.equalsIgnoreCase("true")) return true;
        if (!trimmed.equalsIgnoreCase("false")) {
            logger.warn("Invalid '{}' value '{}', metrics disabled", KEY_METRICS, value);
        }
        return false;
    }

    private synchronized void updateMetrics(boolean enabled) {
        if (enabled && metrics == null) {
            try {
                metrics = metricsFactory.make(this, BSTATS_PLUGIN_ID);
            } catch (RuntimeException e) {
                logger.warn("Failed to start bStats metrics", e);
            }
        } else if (!enabled && metrics != null) {
            metrics.shutdown();
            metrics = null;
        }
    }

    @Subscribe(order = PostOrder.LAST)
    public void onProxyPing(ProxyPingEvent event) {
        ServerPing ping = event.getPing();
        if (ping == null) return;

        ServerPing.Version version = settings.versions().get(event.getConnection().getProtocolVersion());

        event.setPing(ping.asBuilder()
                .version(version)
                .build());
    }

    private static ServerPing.Version resolveVersion(String serverName, int fallback,
                                                     ProtocolRange range, int client) {
        if (!range.enabled()) {
            return new ServerPing.Version(fallback, serverName);
        }

        int protocol;
        if (range.contains(client)) {
            protocol = client;
        } else if (client >= 0 && client < range.min()) {
            protocol = range.min();
        } else {
            protocol = range.max();
        }

        String versions = describe(range);
        String name = serverName.contains(VERSIONS_PLACEHOLDER)
                ? serverName.replace(VERSIONS_PLACEHOLDER, versions)
                : (serverName + " " + versions).trim();
        return new ServerPing.Version(protocol, name);
    }

    private static String describe(ProtocolRange range) {
        ProtocolVersion min = ProtocolVersion.getProtocolVersion(range.min());
        ProtocolVersion max = ProtocolVersion.getProtocolVersion(range.max());
        String first = min.isUnknown() ? String.valueOf(range.min()) : min.getVersionIntroducedIn();
        String last = max.isUnknown() ? String.valueOf(range.max()) : max.getMostRecentSupportedVersion();
        return first.equals(last) ? first : first + "-" + last;
    }

    private record Settings(String name, int protocol, ProtocolRange range, boolean metrics,
                            Map<ProtocolVersion, ServerPing.Version> versions) {

        static Settings create(String name, int protocol, ProtocolRange range, boolean metrics) {
            Map<ProtocolVersion, ServerPing.Version> versions = new EnumMap<>(ProtocolVersion.class);
            for (ProtocolVersion client : ProtocolVersion.values()) {
                versions.put(client, resolveVersion(name, protocol, range, client.getProtocol()));
            }
            return new Settings(name, protocol, range, metrics, versions);
        }
    }

    private record ProtocolRange(int min, int max) {

        // Empty range: contains no protocol
        static final ProtocolRange DISABLED = new ProtocolRange(1, 0);

        boolean enabled() {
            return min <= max;
        }

        boolean contains(int protocol) {
            return protocol >= min && protocol <= max;
        }

        @Override
        public String toString() {
            if (min > max) return "disabled";
            return min + "-" + max;
        }
    }

    private class ReloadCommand implements SimpleCommand {

        @Override
        public void execute(Invocation invocation) {
            CommandSource source = invocation.source();
            if (!(source instanceof ConsoleCommandSource)) return;

            try {
                loadConfiguration();
                Settings current = settings;
                source.sendMessage(Component.text("ProtocolChanger " + VERSION
                        + " configuration reloaded: protocol=" + current.protocol()
                        + ", protocol-range=" + current.range()
                        + ", name=" + current.name()
                        + ", metrics=" + current.metrics()));
            } catch (IOException e) {
                logger.error("Failed to reload configuration", e);
                source.sendMessage(Component.text("Failed to reload configuration. Check console for details."));
            }
        }

        @Override
        public boolean hasPermission(Invocation invocation) {
            return invocation.source() instanceof ConsoleCommandSource;
        }
    }
}
