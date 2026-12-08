package com.example.bossprogression.util;

import com.example.bossprogression.BossProgressionPlugin;
import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;

import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Centralized access to {@code messages.yml}. All player-facing strings live there.
 */
public final class Messages {

    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\{\\w+\\}");

    private final BossProgressionPlugin plugin;
    private volatile YamlConfiguration yaml;

    public Messages(BossProgressionPlugin plugin) {
        this.plugin = plugin;
        reload();
    }

    public void reload() {
        File file = new File(plugin.getDataFolder(), "messages.yml");
        if (!file.exists()) {
            plugin.saveResource("messages.yml", false);
        }
        this.yaml = YamlConfiguration.loadConfiguration(file);
    }

    /** Raw message with prefix and color codes translated. */
    public String raw(String key) {
        // Issue #35: bind the yaml reference once so value and prefix are read
        // from the same snapshot — a concurrent reload can never mix versions.
        YamlConfiguration y = this.yaml;
        String value = y.getString(key, "&cMissing message: " + key);
        return translatePrefix(y) + ChatColor.translateAlternateColorCodes('&', value);
    }

    /** Raw message with placeholders replaced and color codes translated. */
    public String raw(String key, Map<String, String> placeholders) {
        YamlConfiguration y = this.yaml;
        String value = substitute(y.getString(key, "&cMissing message: " + key), placeholders);
        return translatePrefix(y) + ChatColor.translateAlternateColorCodes('&', value);
    }

    /** Raw message without prefix, color codes translated (for GUI titles / item names). */
    public String plain(String key) {
        YamlConfiguration y = this.yaml;
        String value = y.getString(key, "&cMissing message: " + key);
        return ChatColor.translateAlternateColorCodes('&', value);
    }

    /** Raw message without prefix, placeholders replaced, color codes translated. */
    public String plain(String key, Map<String, String> placeholders) {
        YamlConfiguration y = this.yaml;
        String value = substitute(y.getString(key, "&cMissing message: " + key), placeholders);
        return ChatColor.translateAlternateColorCodes('&', value);
    }

    /**
     * Single-pass placeholder substitution: every {@code {key}} in the original
     * string is replaced exactly once via {@link Matcher#appendReplacement}.
     * Placeholder values are never re-scanned, so values containing
     * {@code {other}}-style text are inserted verbatim (no recursion, no
     * order-dependence on the map). Unknown keys are left unchanged in the
     * output.
     */
    private static String substitute(String value, Map<String, String> placeholders) {
        if (placeholders == null || placeholders.isEmpty()) {
            return value;
        }
        Matcher m = PLACEHOLDER_PATTERN.matcher(value);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String key = m.group().substring(1, m.group().length() - 1);
            String replacement = placeholders.getOrDefault(key, m.group());
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    public String prefix() {
        return translatePrefix(this.yaml);
    }

    /**
     * Translated prefix from the given yaml snapshot (Issue #35: callers that
     * also read a message value must pass the same snapshot they read the
     * value from, so a reload cannot mix value and prefix versions).
     */
    private static String translatePrefix(YamlConfiguration y) {
        String p = y.getString("prefix", "");
        return ChatColor.translateAlternateColorCodes('&', p);
    }

    // ---- Convenience senders ----

    public void send(CommandSender sender, String key) {
        sender.sendMessage(raw(key));
    }

    public void send(CommandSender sender, String key, Map<String, String> placeholders) {
        sender.sendMessage(raw(key, placeholders));
    }

    public void broadcast(String key) {
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            // Disconnect guard: a player may quit between the server snapshot
            // and this send (Issue #34) — skip anyone no longer online.
            if (p.isOnline()) {
                p.sendMessage(raw(key));
            }
        }
    }

    public void broadcast(String key, Map<String, String> placeholders) {
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            if (p.isOnline()) {
                p.sendMessage(raw(key, placeholders));
            }
        }
    }
}
