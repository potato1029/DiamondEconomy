package ir.realsmp.diamondeconomy;

import net.milkbowl.vault.economy.AbstractEconomy;
import net.milkbowl.vault.economy.EconomyResponse;
import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.event.Listener;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.PlayerJoinEvent;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;
import net.kyori.adventure.text.minimessage.MiniMessage;

import java.sql.*;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.bukkit.configuration.file.YamlConfiguration;
import java.time.format.DateTimeFormatter;
import java.time.ZoneId;
import java.util.*;
import java.math.BigDecimal;

public final class DiamondEconomyPlugin extends JavaPlugin implements CommandExecutor, TabCompleter, Listener {
    private final MiniMessage mini = MiniMessage.miniMessage();
    private String prefix;
    private String accountsTable, transactionsTable;
    private Economy vaultProvider;
    private PlaceholderExpansion placeholderExpansion;
    private final Map<UUID, Long> balanceCache = new java.util.concurrent.ConcurrentHashMap<>();

    @Override public void onEnable() {
        saveDefaultConfig();
        migrateConfigDefaults();
        prefix = getConfig().getString("messages.prefix", "");
        String p = getConfig().getString("database.table-prefix", "de_");
        if (!p.matches("[A-Za-z0-9_]+")) {
            getLogger().severe("Invalid database table prefix. Disabling plugin.");
            getServer().getPluginManager().disablePlugin(this); return;
        }
        accountsTable = p + "accounts";
        transactionsTable = p + "transactions";
        try {
            Class.forName("org.mariadb.jdbc.Driver");
            initializeDatabase();
        } catch (Exception ex) {
            getLogger().log(java.util.logging.Level.SEVERE, "Could not initialize MariaDB. Plugin disabled.", ex);
            getServer().getPluginManager().disablePlugin(this); return;
        }
        for (String name : List.of("bal", "pay", "deposit", "withdraw", "eco", "baltop", "dia")) {
            PluginCommand cmd = getCommand(name);
            if (cmd != null) { cmd.setExecutor(this); cmd.setTabCompleter(this); }
        }
        if (getServer().getPluginManager().getPlugin("Vault") != null) {
            vaultProvider = new DiamondVaultEconomy();
            getServer().getServicesManager().register(Economy.class, vaultProvider, this, org.bukkit.plugin.ServicePriority.High);
            getLogger().info("Registered Diamond Economy as the Vault economy provider.");
        } else getLogger().warning("Vault was not found. Commands work, but Vault integrations are unavailable.");
        getServer().getPluginManager().registerEvents(this, this);
        if (getServer().getPluginManager().getPlugin("PlaceholderAPI") != null) {
            placeholderExpansion = new DiamondExpansion();
            placeholderExpansion.register();
            getLogger().info("Registered PlaceholderAPI expansion: %diamondeconomy_balance%");
        } else getLogger().info("PlaceholderAPI not found; economy placeholders are unavailable.");
        long refreshTicks = Math.max(20L, getConfig().getLong("cache.refresh-interval-ticks", 40L));
        getServer().getScheduler().runTaskTimer(this, () -> {
            List<Map.Entry<UUID, String>> online = Bukkit.getOnlinePlayers().stream()
                    .map(player -> Map.entry(player.getUniqueId(), player.getName())).toList();
            getServer().getScheduler().runTaskAsynchronously(this, () -> {
                for (Map.Entry<UUID, String> entry : online) {
                    try { balanceCache.put(entry.getKey(), balance(entry.getKey(), entry.getValue())); }
                    catch (SQLException ex) { getLogger().fine("Could not refresh cached balance for " + entry.getValue()); }
                }
            });
        }, 20L, refreshTicks);
        getLogger().info("DiamondEconomy enabled. Currency uses whole Diamonds only.");
    }

    /**
     * Adds only missing settings from the bundled config to the server's existing
     * plugins/DiamondEconomy/config.yml. Existing values are never overwritten.
     */
    private void migrateConfigDefaults() {
        try (InputStream input = getResource("config.yml")) {
            if (input == null) {
                getLogger().warning("Could not load bundled config.yml; config migration was skipped.");
                return;
            }
            YamlConfiguration defaults = YamlConfiguration.loadConfiguration(
                    new InputStreamReader(input, StandardCharsets.UTF_8));
            boolean changed = false;

            for (String path : defaults.getKeys(true)) {
                if (defaults.isConfigurationSection(path)) continue;
                if (!getConfig().isSet(path)) {
                    getConfig().set(path, defaults.get(path));
                    changed = true;
                    getLogger().info("Added missing config option: " + path);
                }
            }

            // Explicit footer safety net for older server config files.
            // These paths are added only when absent; custom footer values are preserved.
            if (!getConfig().isSet("baltop.footer.enabled")) {
                getConfig().set("baltop.footer.enabled", true);
                changed = true;
            }
            if (!getConfig().isSet("baltop.footer.blank-lines")) {
                getConfig().set("baltop.footer.blank-lines", 1);
                changed = true;
            }
            if (!getConfig().isSet("baltop.footer.text")) {
                String footer = defaults.getString("baltop.footer.text",
                        "<gradient:#FFD361:#F72094>✦ ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━ ✦</gradient>");
                getConfig().set("baltop.footer.text", footer);
                changed = true;
            }

            // Migrate the previous uniform font default back to the normal Minecraft font.
            // Keep custom fonts selected by server owners.
            if ("minecraft:uniform".equals(getConfig().getString("baltop.alignment.font", ""))) {
                getConfig().set("baltop.alignment.font", "");
                changed = true;
            }

            // Remove the colon from the old default baltop row format without
            // changing any other custom formatting.
            String baltopLine = getConfig().getString("messages.baltop-line", "");
            if (baltopLine.contains("<dark_gray>:</dark_gray>")) {
                baltopLine = baltopLine.replace("<dark_gray>:</dark_gray>", "");
                changed = true;
            }
            if (baltopLine.contains("{balance}") && baltopLine.indexOf("{balance}") < baltopLine.indexOf("◆")) {
                baltopLine = "<#38BDF8>•</#38BDF8> <#E5E7EB>{player}</#E5E7EB> <#F5C96B>◆</#F5C96B> <#7DD3FC>{balance}</#7DD3FC>";
                changed = true;
            }
            getConfig().set("messages.baltop-line", baltopLine);

            if (changed) {
                saveConfig();
                getLogger().info("Missing configuration options were added. Existing config values were preserved.");
            }
        } catch (IOException ex) {
            getLogger().log(java.util.logging.Level.SEVERE, "Could not migrate default configuration options.", ex);
        }
    }

    @Override public void onDisable() {
        if (vaultProvider != null) getServer().getServicesManager().unregister(Economy.class, vaultProvider);
        if (placeholderExpansion != null) placeholderExpansion.unregister();
        balanceCache.clear();
    }

    private Connection connect() throws SQLException {
        String host = getConfig().getString("database.host", "127.0.0.1");
        int port = getConfig().getInt("database.port", 3306);
        String db = getConfig().getString("database.name", "realsmp");
        String user = getConfig().getString("database.username", "realsmp");
        String pass = getConfig().getString("database.password", "");
        boolean ssl = getConfig().getBoolean("database.use-ssl", false);
        return DriverManager.getConnection("jdbc:mariadb://" + host + ":" + port + "/" + db + "?sslMode=" + (ssl ? "verify-full" : "disable"), user, pass);
    }

    private void initializeDatabase() throws SQLException {
        initializeDatabase(accountsTable, transactionsTable);
    }

    private void initializeDatabase(String accounts, String transactions) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE IF NOT EXISTS " + accounts + " (uuid CHAR(36) PRIMARY KEY, username VARCHAR(16) NOT NULL, balance BIGINT NOT NULL DEFAULT 0, created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP, INDEX idx_balance (balance DESC)) ENGINE=InnoDB");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS " + transactions + " (id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, player_uuid CHAR(36) NOT NULL, player_name VARCHAR(16) NOT NULL, actor_uuid CHAR(36) NULL, actor_name VARCHAR(16) NOT NULL, type VARCHAR(32) NOT NULL, amount BIGINT NOT NULL, balance_after BIGINT NOT NULL, note VARCHAR(255) NULL, created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, INDEX idx_player_history (player_uuid, id), INDEX idx_created (created_at)) ENGINE=InnoDB");
        }
    }

    private void refreshOnlineBalanceCache() {
        List<Map.Entry<UUID, String>> online = Bukkit.getOnlinePlayers().stream()
                .map(player -> Map.entry(player.getUniqueId(), player.getName())).toList();
        getServer().getScheduler().runTaskAsynchronously(this, () -> {
            for (Map.Entry<UUID, String> entry : online) {
                try { balanceCache.put(entry.getKey(), balance(entry.getKey(), entry.getValue())); }
                catch (SQLException ex) { getLogger().warning("Could not refresh balance cache for " + entry.getValue() + " after reload."); }
            }
        });
    }

    private void ensureAccount(Connection c, UUID uuid, String name) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT IGNORE INTO " + accountsTable + " (uuid,username,balance) VALUES (?,?,0)")) {
            ps.setString(1, uuid.toString()); ps.setString(2, safeName(name)); ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("UPDATE " + accountsTable + " SET username=? WHERE uuid=?")) {
            ps.setString(1, safeName(name)); ps.setString(2, uuid.toString()); ps.executeUpdate();
        }
    }

    private String safeName(String name) { return name == null || name.isBlank() ? "Unknown" : name.substring(0, Math.min(16, name.length())); }
    private long balance(UUID uuid, String name) throws SQLException {
        try (Connection c = connect()) {
            ensureAccount(c, uuid, name);
            try (PreparedStatement ps = c.prepareStatement("SELECT balance FROM " + accountsTable + " WHERE uuid=?")) {
                ps.setString(1, uuid.toString());
                try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getLong(1) : 0L; }
            }
        }
    }

    private long safeBalance(UUID uuid, String name) { try { return balance(uuid, name); } catch (SQLException ex) { getLogger().log(java.util.logging.Level.SEVERE, "Could not read balance after a failed transaction", ex); return 0L; } }

    private void log(Connection c, UUID player, String playerName, UUID actor, String actorName, String type, long amount, long after, String note) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + transactionsTable + " (player_uuid,player_name,actor_uuid,actor_name,type,amount,balance_after,note) VALUES (?,?,?,?,?,?,?,?)")) {
            ps.setString(1, player.toString()); ps.setString(2, safeName(playerName));
            if (actor == null) ps.setNull(3, Types.CHAR); else ps.setString(3, actor.toString());
            ps.setString(4, safeName(actorName)); ps.setString(5, type); ps.setLong(6, amount); ps.setLong(7, after); ps.setString(8, note); ps.executeUpdate();
        }
    }

    private long change(UUID target, String targetName, UUID actor, String actorName, String type, long delta, String note) throws SQLException {
        try (Connection c = connect()) {
            c.setAutoCommit(false);
            try {
                ensureAccount(c, target, targetName);
                long before;
                try (PreparedStatement ps = c.prepareStatement("SELECT balance FROM " + accountsTable + " WHERE uuid=? FOR UPDATE")) {
                    ps.setString(1, target.toString());
                    try (ResultSet rs = ps.executeQuery()) { if (!rs.next()) throw new SQLException("Account missing"); before = rs.getLong(1); }
                }
                long after = Math.addExact(before, delta);
                if (after < 0) throw new IllegalStateException("INSUFFICIENT");
                try (PreparedStatement ps = c.prepareStatement("UPDATE " + accountsTable + " SET balance=? WHERE uuid=?")) {
                    ps.setLong(1, after); ps.setString(2, target.toString()); ps.executeUpdate();
                }
                log(c, target, targetName, actor, actorName, type, Math.abs(delta), after, note);
                c.commit(); balanceCache.put(target, after); return after;
            } catch (Exception ex) { c.rollback(); if (ex instanceof SQLException se) throw se; if (ex instanceof RuntimeException re) throw re; throw new SQLException(ex); }
            finally { c.setAutoCommit(true); }
        }
    }

    private void transfer(Player from, UUID toUuid, String toName, long amount) throws SQLException {
        try (Connection c = connect()) {
            c.setAutoCommit(false);
            try {
                ensureAccount(c, from.getUniqueId(), from.getName());
                UUID first = from.getUniqueId().compareTo(toUuid) < 0 ? from.getUniqueId() : toUuid;
                UUID second = first.equals(from.getUniqueId()) ? toUuid : from.getUniqueId();
                long fb, tb;
                try (PreparedStatement ps = c.prepareStatement("SELECT uuid,balance FROM " + accountsTable + " WHERE uuid IN (?,?) ORDER BY uuid FOR UPDATE")) {
                    ps.setString(1, first.toString()); ps.setString(2, second.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        Map<String,Long> m = new HashMap<>(); while (rs.next()) m.put(rs.getString(1), rs.getLong(2));
                        Long fromBalance = m.get(from.getUniqueId().toString());
                        Long toBalance = m.get(toUuid.toString());
                        if (fromBalance == null || toBalance == null) throw new IllegalStateException("TARGET_NOT_FOUND");
                        fb = fromBalance; tb = toBalance;
                    }
                }
                if (fb < amount) throw new IllegalStateException("INSUFFICIENT");
                long fAfter = fb - amount, tAfter = Math.addExact(tb, amount);
                try (PreparedStatement ps = c.prepareStatement("UPDATE " + accountsTable + " SET balance=? WHERE uuid=?")) {
                    ps.setLong(1, fAfter); ps.setString(2, from.getUniqueId().toString()); ps.executeUpdate();
                    ps.setLong(1, tAfter); ps.setString(2, toUuid.toString()); ps.executeUpdate();
                }
                log(c, from.getUniqueId(), from.getName(), from.getUniqueId(), from.getName(), "PAY_SENT", amount, fAfter, "To " + toName);
                log(c, toUuid, toName, from.getUniqueId(), from.getName(), "PAY_RECEIVED", amount, tAfter, "From " + from.getName());
                c.commit();
                balanceCache.put(from.getUniqueId(), fAfter);
                balanceCache.put(toUuid, tAfter);
            } catch (Exception ex) { c.rollback(); if (ex instanceof SQLException se) throw se; throw ex; }
            finally { c.setAutoCommit(true); }
        }
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        String name = event.getPlayer().getName();
        getServer().getScheduler().runTaskAsynchronously(this, () -> {
            try { balanceCache.put(uuid, balance(uuid, name)); }
            catch (SQLException ex) { getLogger().fine("Could not load balance cache for " + name); }
        });
    }

    private String normalizeLegacyColors(String input) {
        StringBuilder out = new StringBuilder(input.length() + 32);
        for (int i = 0; i < input.length(); i++) {
            char marker = input.charAt(i);
            if ((marker == '&' || marker == '§') && i + 1 < input.length()) {
                // &#RRGGBB
                if (input.charAt(i + 1) == '#' && i + 7 < input.length()) {
                    String hex = input.substring(i + 2, i + 8);
                    if (hex.matches("[0-9a-fA-F]{6}")) {
                        out.append("<#").append(hex).append(">");
                        i += 7;
                        continue;
                    }
                }
                // &x&R&R&G&G&B&B / §x§R§R§G§G§B§B
                if ((input.charAt(i + 1) == 'x' || input.charAt(i + 1) == 'X') && i + 13 < input.length()) {
                    StringBuilder hex = new StringBuilder(6);
                    int pos = i + 2;
                    boolean valid = true;
                    for (int n = 0; n < 6; n++) {
                        if (pos + 1 >= input.length() || input.charAt(pos) != marker
                                || Character.digit(input.charAt(pos + 1), 16) < 0) {
                            valid = false;
                            break;
                        }
                        hex.append(input.charAt(pos + 1));
                        pos += 2;
                    }
                    if (valid) {
                        out.append("<#").append(hex).append(">");
                        i = pos - 1;
                        continue;
                    }
                }
                char code = Character.toLowerCase(input.charAt(i + 1));
                String tag = switch (code) {
                    case '0' -> "black"; case '1' -> "dark_blue"; case '2' -> "dark_green";
                    case '3' -> "dark_aqua"; case '4' -> "dark_red"; case '5' -> "dark_purple";
                    case '6' -> "gold"; case '7' -> "gray"; case '8' -> "dark_gray";
                    case '9' -> "blue"; case 'a' -> "green"; case 'b' -> "aqua";
                    case 'c' -> "red"; case 'd' -> "light_purple"; case 'e' -> "yellow";
                    case 'f' -> "white"; case 'k' -> "obfuscated"; case 'l' -> "bold";
                    case 'm' -> "strikethrough"; case 'n' -> "underlined"; case 'o' -> "italic";
                    case 'r' -> "reset"; default -> null;
                };
                if (tag != null) {
                    out.append('<').append(tag).append('>');
                    i++;
                    continue;
                }
            }
            out.append(marker);
        }
        return out.toString();
    }

    // Approximate vanilla Minecraft default-font pixel widths for ASCII chat text.
    // MiniMessage <space:n> inserts padding without changing the text font or size.
    private int minecraftTextWidth(String value) {
        int width = 0;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == ' ') width += 4;
            else if (",.:;!|ilI".indexOf(ch) >= 0) width += 2;
            else if ("ft()[]{}rk".indexOf(ch) >= 0) width += 4;
            else width += 6;
        }
        return width;
    }

    private String padRight(String value, int width) {
        if (value.length() >= width) return value;
        return value + " ".repeat(width - value.length());
    }
    private String padLeft(String value, int width) {
        if (value.length() >= width) return value;
        return " ".repeat(width - value.length()) + value;
    }

    private void msg(CommandSender sender, String key, Map<String,String> vars) {
        String fallback = key.equals("reload-success")
                ? "<green>DiamondEconomy configuration reloaded successfully.</green>"
                : "<red>Missing message: " + key + "</red>";
        String raw;
        if (key.equals("baltop-footer")) {
            raw = getConfig().getString("baltop.footer.text");
            if (raw == null || raw.isBlank()) {
                raw = getConfig().getString("messages.baltop-footer",
                        "<gradient:#FFD361:#F72094>✦ ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━ ✦</gradient>");
            }
        } else {
            raw = getConfig().getString("messages." + key, fallback);
        }
        Map<String, String> replacements = new HashMap<>(vars);
        boolean alignedBaltopLine = key.equals("baltop-line")
                && getConfig().getBoolean("baltop.alignment.enabled", true);
        if (alignedBaltopLine) {
            int playerWidthPixels = Math.max(1, getConfig().getInt("baltop.alignment.player-width-pixels", 96));
            int gapPixels = Math.max(0, getConfig().getInt("baltop.alignment.gap-pixels", 12));
            try {
                playerWidthPixels = Math.max(playerWidthPixels, Integer.parseInt(replacements.getOrDefault("_alignment-player-width-pixels", "0")));
            } catch (NumberFormatException ignored) { }
            replacements.remove("_alignment-player-width-pixels");
            String player = replacements.getOrDefault("player", "");
            int paddingPixels = Math.max(0, playerWidthPixels - minecraftTextWidth(player)) + gapPixels;
            int paddingSpaces = (paddingPixels + 3) / 4;
            replacements.put("player", player + " ".repeat(paddingSpaces));
        }
        for (var e : replacements.entrySet()) raw = raw.replace("{" + e.getKey() + "}", e.getValue());
        if (alignedBaltopLine) {
            String font = getConfig().getString("baltop.alignment.font", "").trim();
            if (!font.isEmpty()) raw = "<font:" + font + ">" + raw + "</font>";
        }
        boolean isBaltopMessage = key.equals("baltop-header") || key.equals("baltop-line")
                || key.equals("baltop-empty") || key.equals("baltop-footer");
        sender.sendMessage(mini.deserialize(normalizeLegacyColors((isBaltopMessage ? "" : prefix) + raw)));
    }
    private void msg(CommandSender sender, String key) { msg(sender, key, Map.of()); }
    private String n(long amount) {
        String pattern = getConfig().getString("format.number-pattern", "#,##0");
        try {
            java.text.DecimalFormat formatter = new java.text.DecimalFormat(pattern,
                    java.text.DecimalFormatSymbols.getInstance(Locale.US));
            formatter.setRoundingMode(java.math.RoundingMode.DOWN);
            return formatter.format(amount);
        } catch (IllegalArgumentException ex) {
            return String.format(Locale.US, "%,d", amount);
        }
    }
    private Long amount(String raw) { try { if (!raw.matches("[0-9]+")) return null; return Long.parseLong(raw); } catch (NumberFormatException e) { return null; } }
    private record KnownPlayer(UUID uuid, String name) {}

    /**
     * Resolve /pay recipients only from accounts already registered by a previous join.
     * LOWER() makes lookup case-insensitive and the stored username/UUID remain canonical.
     * This method never creates an account.
     */
    private KnownPlayer findKnownPayRecipient(String input) throws SQLException {
        try (Connection c = connect();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT uuid,username FROM " + accountsTable +
                     " WHERE LOWER(username)=LOWER(?) ORDER BY created_at ASC LIMIT 2")) {
            ps.setString(1, input);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                String uuidText = rs.getString("uuid");
                String canonicalName = rs.getString("username");
                if (rs.next()) {
                    getLogger().warning("Ambiguous case-insensitive /pay recipient name in accounts table: " + input);
                    return null;
                }
                try {
                    return new KnownPlayer(UUID.fromString(uuidText), canonicalName);
                } catch (IllegalArgumentException ex) {
                    throw new SQLException("Invalid UUID stored for player " + canonicalName, ex);
                }
            }
        }
    }

    private OfflinePlayer offline(String name) {
        Player online = Bukkit.getOnlinePlayers().stream()
                .filter(player -> player.getName().equalsIgnoreCase(name))
                .findFirst().orElse(null);
        return online != null ? online : Bukkit.getOfflinePlayer(name);
    }
    private void noPerm(CommandSender s) { msg(s, "no-permission"); }
    private void dbError(CommandSender s, Exception ex) { getLogger().log(java.util.logging.Level.SEVERE, "Economy database operation failed", ex); msg(s, "database-error"); }

    @Override public boolean onCommand(CommandSender s, Command command, String label, String[] a) {
        String cmd = command.getName().toLowerCase(Locale.ROOT);
        if (cmd.equals("dia")) {
            if (a.length == 0) { msg(s, "dia-help"); return true; }
            cmd = a[0].toLowerCase(Locale.ROOT);
            a = Arrays.copyOfRange(a, 1, a.length);
        }
        if (cmd.equals("reload")) {
            if (!s.hasPermission("diamondeconomy.reload") && !s.hasPermission("diamondeconomy.admin")) { noPerm(s); return true; }
            try {
                // Load the file first so edits to commands.reload-enabled are applied immediately.
                reloadConfig();
                migrateConfigDefaults();
                if (!getConfig().getBoolean("commands.reload-enabled", true)) {
                    msg(s, "reload-disabled");
                    return true;
                }

                String tablePrefix = getConfig().getString("database.table-prefix", "de_");
                if (tablePrefix == null || !tablePrefix.matches("[A-Za-z0-9_]+")) {
                    throw new IllegalArgumentException("Invalid database table prefix. Use only letters, numbers and underscores.");
                }

                String nextAccountsTable = tablePrefix + "accounts";
                String nextTransactionsTable = tablePrefix + "transactions";

                // Verify the new database settings and create/check tables before switching active table names.
                initializeDatabase(nextAccountsTable, nextTransactionsTable);

                accountsTable = nextAccountsTable;
                transactionsTable = nextTransactionsTable;
                prefix = getConfig().getString("messages.prefix", "");
                refreshOnlineBalanceCache();

                msg(s, "reload-success");
                getLogger().info("Configuration reloaded by " + s.getName() + ".");
            } catch (Exception ex) {
                getLogger().log(java.util.logging.Level.SEVERE, "DiamondEconomy reload failed; active table names were not changed.", ex);
                msg(s, "database-error");
            }
            return true;
        }
        if (cmd.equals("bal")) {
            if (!s.hasPermission("diamondeconomy.balance")) { noPerm(s); return true; }
            OfflinePlayer target = a.length > 0 && s.hasPermission("diamondeconomy.admin") ? offline(a[0]) : (s instanceof Player pl ? pl : null);
            if (target == null) { msg(s, "usage", Map.of("usage", "/bal [player]")); return true; }
            try { long b = balance(target.getUniqueId(), target.getName()); msg(s, target.getUniqueId().equals(s instanceof Player pl ? pl.getUniqueId() : target.getUniqueId()) ? "balance-self" : "balance-other", Map.of("balance", n(b), "player", safeName(target.getName()))); }
            catch (Exception ex) { dbError(s, ex); } return true;
        }
        if (cmd.equals("pay")) {
            if (!s.hasPermission("diamondeconomy.pay")) { noPerm(s); return true; }
            if (!(s instanceof Player p)) { msg(s, "players-only"); return true; }
            if (a.length != 2) { msg(s, "usage", Map.of("usage", "/pay <player> <amount>")); return true; }
            Long value = amount(a[1]);
            long min = getConfig().getLong("limits.pay-minimum", 1), max = getConfig().getLong("limits.pay-maximum", 1000000);
            if (value == null || value < min || value > max) { msg(s, "pay-limits", Map.of("min", n(min), "max", n(max))); return true; }
            try {
                KnownPlayer target = findKnownPayRecipient(a[0]);
                if (target == null) {
                    msg(s, "pay-player-not-found", Map.of("player", a[0]));
                    return true;
                }
                if (target.uuid().equals(p.getUniqueId())) { msg(s, "pay-self"); return true; }
                transfer(p, target.uuid(), target.name(), value);
                msg(p, "pay-success", Map.of("amount", n(value), "player", target.name()));
                Player onlineTarget = Bukkit.getPlayer(target.uuid());
                if (onlineTarget != null) msg(onlineTarget, "pay-received", Map.of("amount", n(value), "player", p.getName()));
            } catch (IllegalStateException ex) {
                if ("INSUFFICIENT".equals(ex.getMessage())) msg(s, "pay-insufficient", Map.of("amount", n(value), "balance", n(safeBalance(p.getUniqueId(), p.getName()))));
                else if ("TARGET_NOT_FOUND".equals(ex.getMessage())) msg(s, "pay-player-not-found", Map.of("player", a[0]));
                else dbError(s, ex);
            } catch (Exception ex) { dbError(s, ex); } return true;
        }
        if (cmd.equals("deposit")) {
            if (!s.hasPermission("diamondeconomy.deposit")) { noPerm(s); return true; }
            if (!(s instanceof Player p)) { msg(s, "players-only"); return true; }
            long diamonds = 0, blocks = 0;
            for (ItemStack it : p.getInventory().getStorageContents()) if (it != null) {
                if (it.getType() == Material.DIAMOND && getConfig().getBoolean("physical.deposit-diamonds", true)) diamonds += it.getAmount();
                if (it.getType() == Material.DIAMOND_BLOCK && getConfig().getBoolean("physical.deposit-diamond-blocks", true)) blocks += it.getAmount();
            }
            long value;
            try { value = Math.addExact(diamonds, Math.multiplyExact(blocks, getConfig().getLong("physical.diamond-block-value", 9))); }
            catch (ArithmeticException ex) { msg(s, "invalid-amount"); return true; }
            if (value <= 0) { msg(s, "deposit-empty"); return true; }
            for (int i=0;i<p.getInventory().getStorageContents().length;i++) {
                ItemStack it=p.getInventory().getItem(i); if (it==null) continue;
                if ((it.getType()==Material.DIAMOND && getConfig().getBoolean("physical.deposit-diamonds",true)) || (it.getType()==Material.DIAMOND_BLOCK && getConfig().getBoolean("physical.deposit-diamond-blocks",true))) p.getInventory().setItem(i,null);
            }
            try { change(p.getUniqueId(),p.getName(),p.getUniqueId(),p.getName(),"DEPOSIT",value,"Physical deposit"); msg(s,"deposit-success",Map.of("amount",n(value))); }
            catch (Exception ex) {
                // Restore removed physical currency if the database write fails.
                givePhysical(p, diamonds, blocks); dbError(s,ex);
            }
            return true;
        }
        if (cmd.equals("withdraw")) {
            if (!s.hasPermission("diamondeconomy.withdraw")) { noPerm(s); return true; }
            if (!(s instanceof Player p)) { msg(s,"players-only"); return true; }
            if (a.length!=1) { msg(s,"usage",Map.of("usage","/withdraw <amount>")); return true; }
            Long value=amount(a[0]);
            long min=getConfig().getLong("limits.withdraw-minimum",1);
            long max=getConfig().getLong("limits.withdraw-maximum",1000000);
            if (value==null || value<min || value>max) {
                msg(s,"withdraw-limits",Map.of("min",n(min),"max",n(max)));
                return true;
            }
            try { change(p.getUniqueId(),p.getName(),p.getUniqueId(),p.getName(),"WITHDRAW",-value,"Physical withdrawal"); givePhysical(p,value,0); msg(s,"withdraw-success",Map.of("amount",n(value))); }
            catch (IllegalStateException ex) { if ("INSUFFICIENT".equals(ex.getMessage())) msg(s,"pay-insufficient",Map.of("amount",n(value),"balance",n(safeBalance(p.getUniqueId(),p.getName())))); else dbError(s,ex); }
            catch (Exception ex) { dbError(s,ex); } return true;
        }
        if (cmd.equals("eco")) {
            if (!s.hasPermission("diamondeconomy.admin")) { noPerm(s); return true; }
            if (a.length>=2 && a[0].equalsIgnoreCase("history")) { showHistory(s,offline(a[1])); return true; }
            if (a.length!=3) { msg(s,"usage",Map.of("usage","/eco <give|take|set> <player> <amount> | /eco history <player>")); return true; }
            OfflinePlayer target=offline(a[1]); Long value=amount(a[2]);
            if (value==null) { msg(s,"invalid-amount"); return true; }
            try {
                long delta; String type=a[0].toUpperCase(Locale.ROOT);
                long current=balance(target.getUniqueId(),target.getName());
                if (type.equals("GIVE")) delta=value;
                else if (type.equals("TAKE")) delta=-value;
                else if (type.equals("SET")) delta=Math.subtractExact(value,current);
                else { msg(s,"usage",Map.of("usage","/eco <give|take|set> <player> <amount>")); return true; }
                long after=change(target.getUniqueId(),target.getName(),s instanceof Player pl?pl.getUniqueId():null,s.getName(),"ADMIN_"+type,delta,"Admin command");
                msg(s,"eco-success",Map.of("player",safeName(target.getName()),"balance",n(after)));
            } catch (IllegalStateException ex) { msg(s,"pay-insufficient",Map.of("amount",n(value),"balance",n(0))); }
            catch (Exception ex) { dbError(s,ex); } return true;
        }
        if (cmd.equals("baltop")) {
            if (!s.hasPermission("diamondeconomy.baltop")) { noPerm(s); return true; }
            int page=1; if(a.length>0) try {page=Math.max(1,Integer.parseInt(a[0]));}catch(NumberFormatException ignored){}
            showTop(s,page); return true;
        }
        return true;
    }

    private void givePhysical(Player p,long diamonds,long blocks) {
        while (diamonds>0) { int count=(int)Math.min(64,diamonds); deliver(p,new ItemStack(Material.DIAMOND,count)); diamonds-=count; }
        while (blocks>0) { int count=(int)Math.min(64,blocks); deliver(p,new ItemStack(Material.DIAMOND_BLOCK,count)); blocks-=count; }
    }
    private void deliver(Player p,ItemStack item) {
        Map<Integer,ItemStack> overflow=p.getInventory().addItem(item);
        for(ItemStack extra:overflow.values()) p.getWorld().dropItemNaturally(p.getLocation(),extra);
    }
    private void showHistory(CommandSender s,OfflinePlayer p) {
        int historyLimit = Math.max(1, Math.min(100, getConfig().getInt("history.max-entries", 10)));
        String datePattern = getConfig().getString("history.date-format", "yyyy-MM-dd HH:mm");
        try(Connection c=connect();PreparedStatement ps=c.prepareStatement("SELECT id,type,amount,created_at FROM "+transactionsTable+" WHERE player_uuid=? ORDER BY id DESC LIMIT ?")) {
            ps.setString(1,p.getUniqueId().toString());
            ps.setInt(2,historyLimit);
            msg(s,"eco-history-header",Map.of("player",safeName(p.getName())));
            try(ResultSet rs=ps.executeQuery()) { while(rs.next()) {
                String date;
                try {
                    date=rs.getTimestamp("created_at").toInstant().atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern(datePattern));
                } catch (IllegalArgumentException ex) {
                    date=rs.getTimestamp("created_at").toInstant().atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
                }
                msg(s,"history-line",Map.of("id",Long.toString(rs.getLong("id")),"type",rs.getString("type"),"amount",n(rs.getLong("amount")),"date",date));
            }}
        } catch(Exception ex){dbError(s,ex);}
    }
    private void showTop(CommandSender s,int page) {
        int pageSize = Math.max(1, Math.min(100, getConfig().getInt("baltop.entries-per-page", 10)));
        String orderBy = getConfig().getString("baltop.order-by", "balance").toLowerCase(Locale.ROOT);
        if (!orderBy.equals("balance") && !orderBy.equals("username")) orderBy = "balance";
        String direction = getConfig().getString("baltop.order", "DESC").toUpperCase(Locale.ROOT);
        if (!direction.equals("ASC") && !direction.equals("DESC")) direction = "DESC";
        String secondary = orderBy.equals("balance") ? ",username ASC" : "";
        long offsetLong = (long)(Math.max(1, page) - 1) * pageSize;
        int offset = (int)Math.min(Integer.MAX_VALUE, offsetLong);
        String sql = "SELECT username,balance FROM " + accountsTable + " ORDER BY " + orderBy + " " + direction + secondary + " LIMIT ? OFFSET ?";
        try(Connection c=connect();PreparedStatement ps=c.prepareStatement(sql)) {
            ps.setInt(1,pageSize);
            ps.setInt(2,offset);
            List<String[]> rows = new ArrayList<>();
            int playerWidthPixels = 0;
            try(ResultSet rs=ps.executeQuery()) {
                while(rs.next()) {
                    String player = rs.getString(1);
                    String balance = n(rs.getLong(2));
                    playerWidthPixels = Math.max(playerWidthPixels, minecraftTextWidth(player));
                    rows.add(new String[]{player, balance});
                }
            }
            msg(s,"baltop-header",Map.of("page",Integer.toString(page),"entries",Integer.toString(pageSize),"start",Integer.toString(offset+1),"end",Integer.toString(offset+pageSize)));
            if(rows.isEmpty()) {
                msg(s,"baltop-empty");
            } else {
                int rank = offset;
                for (String[] row : rows) {
                    rank++;
                    msg(s,"baltop-line",Map.of(
                            "rank",Integer.toString(rank),
                            "player",row[0],
                            "balance",row[1],
                            "_alignment-player-width-pixels",Integer.toString(playerWidthPixels)
                    ));
                }
                if (getConfig().getBoolean("baltop.footer.enabled", true)) {
                    int blankLines = Math.max(0, Math.min(5, getConfig().getInt("baltop.footer.blank-lines", 1)));
                    for (int i=0;i<blankLines;i++) s.sendMessage(net.kyori.adventure.text.Component.empty());
                    msg(s,"baltop-footer");
                }
            }
        } catch(Exception ex){dbError(s,ex);}
    }

    @Override public List<String> onTabComplete(CommandSender s,Command c,String alias,String[] a) {
        String commandName = c.getName().toLowerCase(Locale.ROOT);
        if (commandName.equals("dia")) {
            if (a.length == 1) return filter(List.of("bal", "pay", "deposit", "withdraw", "eco", "baltop", "reload"), a[0]);
            if (a.length > 1) {
                commandName = a[0].toLowerCase(Locale.ROOT);
                a = Arrays.copyOfRange(a, 1, a.length);
            }
        }
        if (commandName.equals("pay") && a.length == 1 && getConfig().getBoolean("commands.pay-tab-complete-online-players", true)) {
            String token = a[0].toLowerCase(Locale.ROOT);
            return Bukkit.getOnlinePlayers().stream().map(Player::getName)
                    .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(token))
                    .sorted(String.CASE_INSENSITIVE_ORDER).toList();
        }
        if(commandName.equals("eco") && s.hasPermission("diamondeconomy.admin")) {
            if(a.length==1)return filter(List.of("give","take","set","history"),a[0]);
            if(a.length==2 && !a[0].equalsIgnoreCase("history"))return null;
        }
        return Collections.emptyList();
    }
    private List<String> filter(List<String> values,String token){return values.stream().filter(v->v.toLowerCase(Locale.ROOT).startsWith(token.toLowerCase(Locale.ROOT))).toList();}

    private final class DiamondExpansion extends PlaceholderExpansion {
        @Override public String getIdentifier() { return "diamondeconomy"; }
        @Override public String getAuthor() { return "REAL SMP"; }
        @Override public String getVersion() { return getPluginMeta().getVersion(); }
        @Override public boolean persist() { return true; }
        @Override public String onRequest(OfflinePlayer player, String params) {
            if (player == null) return "";
            long amount = balanceCache.getOrDefault(player.getUniqueId(), 0L);
            return switch (params.toLowerCase(Locale.ROOT)) {
                case "balance", "balance_formatted" -> n(amount);
                case "balance_raw" -> Long.toString(amount);
                case "balance_with_symbol" -> n(amount) + " " + getConfig().getString("currency.symbol", "💎");
                default -> null;
            };
        }
    }

    private final class DiamondVaultEconomy extends AbstractEconomy {
        private OfflinePlayer player(String name) { return Bukkit.getOfflinePlayer(name); }
        /**
         * Vault exposes amounts as doubles, but DiamondEconomy stores whole Diamonds.
         * Convert only exact positive integral values that fit in a signed long.
         * BigDecimal.longValueExact() also rejects the double representation of
         * 2^63, which compares equal to Long.MAX_VALUE as a double and would
         * otherwise overflow when converted to long.
         */
        private Long wholeAmount(double amount) {
            if (!Double.isFinite(amount) || amount <= 0) return null;
            try {
                return BigDecimal.valueOf(amount).longValueExact();
            } catch (ArithmeticException ex) {
                return null;
            }
        }
        @Override public boolean isEnabled(){return DiamondEconomyPlugin.this.isEnabled();}
        @Override public String getName(){return "DiamondEconomy";}
        @Override public boolean hasBankSupport(){return false;}
        @Override public int fractionalDigits(){return 0;}
        @Override public String format(double amount){return String.format(Locale.US,"%,.0f %s",amount,getConfig().getString("currency.plural","Diamonds"));}
        @Override public String currencyNamePlural(){return getConfig().getString("currency.plural","Diamonds");}
        @Override public String currencyNameSingular(){return getConfig().getString("currency.singular","Diamond");}
        @Override public boolean hasAccount(String name){try{balance(player(name).getUniqueId(),name);return true;}catch(Exception e){return false;}}
        @Override public boolean hasAccount(OfflinePlayer p){try{balance(p.getUniqueId(),p.getName());return true;}catch(Exception e){return false;}}
        @Override public double getBalance(String name){try{return balance(player(name).getUniqueId(),name);}catch(Exception e){return 0;}}
        @Override public double getBalance(OfflinePlayer p){try{return balance(p.getUniqueId(),p.getName());}catch(Exception e){return 0;}}
        @Override public boolean has(String name,double amount){Long value=wholeAmount(amount);return value!=null&&getBalance(name)>=value;}
        @Override public boolean has(OfflinePlayer p,double amount){Long value=wholeAmount(amount);return value!=null&&getBalance(p)>=value;}
        @Override public EconomyResponse withdrawPlayer(String name,double amount){return withdrawPlayer(player(name),amount);}
        @Override public EconomyResponse withdrawPlayer(OfflinePlayer p,double amount){
            Long value=wholeAmount(amount);
            if(value==null)return response(0,getBalance(p),EconomyResponse.ResponseType.FAILURE,"Only positive whole Diamond amounts within the supported range are allowed.");
            try{long after=change(p.getUniqueId(),p.getName(),null,"Vault","VAULT_WITHDRAW",-value,"Vault withdrawal");return response(value,after,EconomyResponse.ResponseType.SUCCESS,null);}
            catch(Exception e){return response(value,getBalance(p),EconomyResponse.ResponseType.FAILURE,e.getMessage());}
        }
        @Override public EconomyResponse depositPlayer(String name,double amount){return depositPlayer(player(name),amount);}
        @Override public EconomyResponse depositPlayer(OfflinePlayer p,double amount){
            if(!Double.isFinite(amount) || amount <= 0) {
                return response(0,getBalance(p),EconomyResponse.ResponseType.FAILURE,"Deposit amount must be positive.");
            }
            final long value;
            try {
                // EMF calculates fish sale worth as a double (often fractional).
                // Keep balances integral while rounding Vault deposits to the nearest Diamond.
                value=BigDecimal.valueOf(amount).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact();
            } catch(ArithmeticException ex) {
                return response(0,getBalance(p),EconomyResponse.ResponseType.FAILURE,"Deposit amount is outside the supported range.");
            }
            if(value<=0)return response(0,getBalance(p),EconomyResponse.ResponseType.FAILURE,"Deposit amount rounds to less than one Diamond.");
            try{long after=change(p.getUniqueId(),p.getName(),null,"Vault","VAULT_DEPOSIT",value,"Vault deposit");return response(value,after,EconomyResponse.ResponseType.SUCCESS,null);}
            catch(Exception e){return response(value,getBalance(p),EconomyResponse.ResponseType.FAILURE,e.getMessage());}
        }
        @Override public boolean createPlayerAccount(String name){try{balance(player(name).getUniqueId(),name);return true;}catch(Exception e){return false;}}
        @Override public boolean createPlayerAccount(OfflinePlayer p){try{balance(p.getUniqueId(),p.getName());return true;}catch(Exception e){return false;}}
        @Override public boolean hasAccount(String name,String world){return hasAccount(name);}
        @Override public boolean hasAccount(OfflinePlayer p,String world){return hasAccount(p);}
        @Override public double getBalance(String name,String world){return getBalance(name);}
        @Override public double getBalance(OfflinePlayer p,String world){return getBalance(p);}
        @Override public boolean has(String name,String world,double amount){return has(name,amount);}
        @Override public boolean has(OfflinePlayer p,String world,double amount){return has(p,amount);}
        @Override public EconomyResponse withdrawPlayer(String name,String world,double amount){return withdrawPlayer(name,amount);}
        @Override public EconomyResponse withdrawPlayer(OfflinePlayer p,String world,double amount){return withdrawPlayer(p,amount);}
        @Override public EconomyResponse depositPlayer(String name,String world,double amount){return depositPlayer(name,amount);}
        @Override public EconomyResponse depositPlayer(OfflinePlayer p,String world,double amount){return depositPlayer(p,amount);}
        @Override public EconomyResponse createBank(String name,String player){return response(0,0,EconomyResponse.ResponseType.NOT_IMPLEMENTED,"Banks are not supported.");}
        @Override public EconomyResponse deleteBank(String name){return response(0,0,EconomyResponse.ResponseType.NOT_IMPLEMENTED,"Banks are not supported.");}
        @Override public EconomyResponse bankBalance(String name){return response(0,0,EconomyResponse.ResponseType.NOT_IMPLEMENTED,"Banks are not supported.");}
        @Override public EconomyResponse bankHas(String name,double amount){return response(0,0,EconomyResponse.ResponseType.NOT_IMPLEMENTED,"Banks are not supported.");}
        @Override public EconomyResponse bankWithdraw(String name,double amount){return response(0,0,EconomyResponse.ResponseType.NOT_IMPLEMENTED,"Banks are not supported.");}
        @Override public EconomyResponse bankDeposit(String name,double amount){return response(0,0,EconomyResponse.ResponseType.NOT_IMPLEMENTED,"Banks are not supported.");}
        @Override public EconomyResponse isBankOwner(String name,String player){return response(0,0,EconomyResponse.ResponseType.NOT_IMPLEMENTED,"Banks are not supported.");}
        @Override public EconomyResponse isBankMember(String name,String player){return response(0,0,EconomyResponse.ResponseType.NOT_IMPLEMENTED,"Banks are not supported.");}
        @Override public List<String> getBanks(){return Collections.emptyList();}
        @Override public boolean createPlayerAccount(String name,String world){return createPlayerAccount(name);}
        @Override public boolean createPlayerAccount(OfflinePlayer p,String world){return createPlayerAccount(p);}
        private EconomyResponse response(double amount,double balance,EconomyResponse.ResponseType type,String error){return new EconomyResponse(amount,balance,type,error);}
    }
}
