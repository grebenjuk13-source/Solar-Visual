package ua.minesmp.mi6;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.command.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.sql.SQLException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;

public final class Mi6Plugin extends JavaPlugin implements CommandExecutor, Listener {
    private YamlConfiguration db;
    private File dbFile;
    private final Map<UUID, String> pendingGui = new HashMap<>();
    private Object zmClansApi;
    private SqliteSnapshotStore sqliteStore;

    @Override public void onEnable() {
        if (!getDataFolder().exists() && !getDataFolder().mkdirs()) {
            getLogger().severe("Cannot create data folder; disabling Mi6.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        dbFile = new File(getDataFolder(), "records.yml");
        saveDefaultConfig();
        loadDatabase();
        hookZmClans();
        PluginCommand cmd = getCommand("mi6");
        if (cmd != null) cmd.setExecutor(this);
        getServer().getPluginManager().registerEvents(this, this);
        getLogger().info("Mi6 loaded. SQLite storage: " + (sqliteStore != null ? "enabled" : "compatibility YAML"));
        getServer().getScheduler().runTaskTimer(this, this::expireTruces, 1200L, 1200L);
    }

    @Override public void onDisable() {
        saveDb();
        if (sqliteStore != null) {
            try { sqliteStore.close(); }
            catch (IOException e) { getLogger().severe("Could not close SQLite: " + e.getMessage()); }
        }
    }

    private void loadDatabase() {
        String storage = getConfig().getString("storage.type", "sqlite");
        if (storage.equalsIgnoreCase("sqlite")) {
            try {
                sqliteStore = new SqliteSnapshotStore(getDataFolder().toPath().resolve("mi6.db"));
                sqliteStore.open();
                Optional<String> snapshot = sqliteStore.load();
                if (snapshot.isPresent()) {
                    db = new YamlConfiguration();
                    db.loadFromString(snapshot.get());
                } else {
                    db = YamlConfiguration.loadConfiguration(dbFile);
                    sqliteStore.save(db.saveToString());
                }
                if (getConfig().getBoolean("storage.backup-on-start", true)) {
                    Path backup = getDataFolder().toPath().resolve("backups")
                        .resolve("mi6-" + System.currentTimeMillis() + ".db");
                    sqliteStore.backup(backup);
                    pruneBackups();
                }
                getLogger().info("SQLite storage is active.");
                return;
            } catch (Exception ex) {
                getLogger().severe("SQLite could not be opened; falling back to records.yml: " + ex.getMessage());
                if (sqliteStore != null) {
                    try { sqliteStore.close(); } catch (IOException ignored) {}
                    sqliteStore = null;
                }
            }
        }
        db = YamlConfiguration.loadConfiguration(dbFile);
        getLogger().info("YAML compatibility storage is active.");
    }

    private void pruneBackups() {
        File folder = new File(getDataFolder(), "backups");
        File[] files = folder.listFiles((dir, name) -> name.endsWith(".db"));
        if (files == null) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        int keep = Math.max(1, getConfig().getInt("storage.backup-retention", 14));
        for (int i = keep; i < files.length; i++) {
            if (!files[i].delete()) getLogger().warning("Could not delete old backup: " + files[i].getName());
        }
    }

    private void expireTruces() {
        boolean changed = expireProposals();
        ConfigurationSection truces = db.getConfigurationSection("relations.truce");
        if (truces == null) { if (changed) saveDb(); return; }
        for (String clan : truces.getKeys(false)) {
            ConfigurationSection pair = truces.getConfigurationSection(clan);
            if (pair == null) continue;
            for (String other : pair.getKeys(false)) {
                String base = "relations.truce." + clan + "." + other;
                String expires = db.getString(base + ".expiresAt");
                if ("SIGNED".equals(db.getString(base + ".status")) && expires != null) {
                    try {
                        if (Instant.parse(expires).isBefore(Instant.now())) {
                            db.set(base + ".status", "EXPIRED");
                            changed = true;
                            notifyClan(clan, "Перемир\u0027я з " + other + " завершилося.");
                        }
                    } catch (Exception ignored) { getLogger().warning("Invalid truce expiry: " + base); }
                }
            }
        }
        if (changed) saveDb();
    }

    private boolean expireProposals() {
        boolean changed = false;
        Instant cutoff = Instant.now();
        int warHours = Math.max(1, getConfig().getInt("diplomacy.war.proposal-expiry-hours", 72));
        int treatyHours = Math.max(1, getConfig().getInt("diplomacy.treaties.proposal-expiry-hours", 72));
        ConfigurationSection wars = db.getConfigurationSection("wars");
        if (wars != null) for (String clan : wars.getKeys(false)) {
            String base = "wars." + clan;
            if (!"PROPOSED".equals(db.getString(base + ".status"))) continue;
            if (isExpired(db.getString(base + ".createdAt"), warHours, cutoff)) {
                db.set(base + ".status", "EXPIRED");
                notifyClan(db.getString(base + ".attacker", ""), "Пропозиція війни проти " + clan + " завершилася.");
                notifyClan(clan, "Пропозиція війни від " + db.getString(base + ".attacker", "невідомого клану") + " завершилася.");
                changed = true;
            }
        }
        ConfigurationSection peace = db.getConfigurationSection("peace");
        if (peace != null) for (String from : peace.getKeys(false)) {
            ConfigurationSection targets = peace.getConfigurationSection(from);
            if (targets == null) continue;
            for (String to : targets.getKeys(false)) {
                String base = "peace." + from + "." + to;
                if ("PROPOSED".equals(db.getString(base + ".status")) &&
                    isExpired(db.getString(base + ".createdAt"), treatyHours, cutoff)) {
                    db.set(base + ".status", "EXPIRED");
                    changed = true;
                }
            }
        }
        ConfigurationSection relations = db.getConfigurationSection("relations");
        if (relations != null) for (String type : relations.getKeys(false)) {
            ConfigurationSection sources = relations.getConfigurationSection(type);
            if (sources == null) continue;
            for (String from : sources.getKeys(false)) {
                ConfigurationSection targets = relations.getConfigurationSection(type + "." + from);
                if (targets == null) continue;
                for (String to : targets.getKeys(false)) {
                    String base = "relations." + type + "." + from + "." + to;
                    if ("PROPOSED".equals(db.getString(base + ".status")) &&
                        isExpired(db.getString(base + ".createdAt"), treatyHours, cutoff)) {
                        db.set(base + ".status", "EXPIRED");
                        changed = true;
                    }
                }
            }
        }
        return changed;
    }

    private boolean isExpired(String createdAt, int hours, Instant now) {
        if (createdAt == null) return false;
        try { return Instant.parse(createdAt).plusSeconds(hours * 3600L).isBefore(now); }
        catch (Exception ex) { getLogger().warning("Invalid proposal date: " + createdAt); return false; }
    }

    private void saveDb() {
        if (db == null || dbFile == null) return;
        try {
            if (sqliteStore != null) sqliteStore.save(db.saveToString());
            db.save(dbFile);
        } catch (SQLException | IOException e) {
            getLogger().severe("Could not persist Mi6 data: " + e.getMessage());
        }
    }

    private String n(String s) { return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "_"); }
    private String clanPath(String clan) { return "clans." + n(clan); }
    private String memberPath(UUID id) { return "members." + id; }
    private String warPath(String clan) { return "wars." + n(clan); }
    private String treatyPath(String type, String clan) { return "relations." + n(type) + "." + n(clan); }
    private void msg(CommandSender s, String text) {
        s.sendMessage(ChatColor.DARK_GRAY + "[" + ChatColor.RED + "Mi6" + ChatColor.DARK_GRAY + "] " + ChatColor.WHITE + text);
    }
    private boolean admin(CommandSender s) {
        if (s.isOp() || s.hasPermission("mi6.admin")) return true;
        msg(s, "Недостатньо прав. Потрібен mi6.admin.");
        return false;
    }
    private void hookZmClans() {
        org.bukkit.plugin.Plugin plugin = getServer().getPluginManager().getPlugin("zMClans");
        if (plugin == null || !plugin.isEnabled()) {
            getLogger().warning("zMClans not found; manual Mi6 clan registry fallback is active.");
            return;
        }
        try {
            zmClansApi = plugin.getClass().getMethod("getAPI").invoke(plugin);
            getLogger().info("Connected to zMClans public API using runtime adapter.");
        } catch (ReflectiveOperationException ex) {
            getLogger().warning("zMClans detected, but its public API could not be accessed: " + ex.getMessage());
        }
    }

    private Object zmClanFor(Player p) {
        if (zmClansApi == null) return null;
        try {
            Object result = zmClansApi.getClass().getMethod("getClanByPlayer", UUID.class).invoke(zmClansApi, p.getUniqueId());
            if (result instanceof Optional<?> optional) return optional.orElse(null);
        } catch (ReflectiveOperationException ex) {
            getLogger().warning("zMClans player lookup failed: " + ex.getMessage());
        }
        return null;
    }

    private String playerClan(Player p) {
        Object clan = zmClanFor(p);
        if (clan != null) {
            try { return Objects.toString(clan.getClass().getMethod("name").invoke(clan), null); }
            catch (ReflectiveOperationException ex) { getLogger().warning("Cannot read zMClans clan name: " + ex.getMessage()); }
        }
        return db.getString(memberPath(p.getUniqueId()) + ".clan");
    }

    private boolean clanExists(String name) {
        if (zmClansApi != null) {
            try {
                Object result = zmClansApi.getClass().getMethod("getClanByName", String.class).invoke(zmClansApi, name);
                if (result instanceof Optional<?> optional) return optional.isPresent();
            } catch (ReflectiveOperationException ex) {
                getLogger().warning("zMClans clan lookup failed: " + ex.getMessage());
            }
        }
        return db.contains(clanPath(name));
    }
    private boolean isLeader(Player p, String clan) {
        if (p.isOp() || p.hasPermission("mi6.admin")) return true;
        Object snapshot = zmClanFor(p);
        if (snapshot != null) {
            try {
                String actual = Objects.toString(snapshot.getClass().getMethod("name").invoke(snapshot), "");
                Object leader = snapshot.getClass().getMethod("leaderId").invoke(snapshot);
                return n(actual).equals(n(clan)) && p.getUniqueId().equals(leader);
            } catch (ReflectiveOperationException ex) {
                getLogger().warning("Cannot verify zMClans leader: " + ex.getMessage());
            }
        }
        return p.getUniqueId().toString().equals(db.getString(clanPath(clan) + ".leader"));
    }
    private boolean canManage(Player p) {
        String clan = playerClan(p);
        if (clan == null) { msg(p, "Твій клан не прив'язаний до Mi6. Звернись до адміністратора."); return false; }
        if (!isLeader(p, clan)) { msg(p, "Дипломатичні дії може виконувати лише лідер клану."); return false; }
        return true;
    }
    private void notifyClan(String clan, String message) {
        for (Player p : Bukkit.getOnlinePlayers()) if (n(Objects.toString(playerClan(p), "")).equals(n(clan))) msg(p, message);
    }
    private void document(String type, String from, String to, String status, String details, String actor) {
        int id = db.getInt("meta.next-document", 1);
        db.set("meta.next-document", id + 1);
        String p = "documents." + id;
        db.set(p + ".id", id);
        db.set(p + ".type", type);
        db.set(p + ".from", from);
        db.set(p + ".to", to);
        db.set(p + ".status", status);
        db.set(p + ".details", details);
        db.set(p + ".actor", actor);
        db.set(p + ".createdAt", Instant.now().toString());
        saveDb();
    }
    private ItemStack item(Material material, String title, String... lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.setDisplayName(ChatColor.GOLD + title);
        List<String> lines = new ArrayList<>();
        for (String line : lore) lines.add(ChatColor.GRAY + line);
        meta.setLore(lines);
        stack.setItemMeta(meta);
        return stack;
    }

    private final class Menu implements InventoryHolder {
        private final Inventory inventory;
        private final String category;
        private final int page;
        Menu(String title, String category) { this(title, category, 0); }
        Menu(String title, String category, int page) {
            this.category = category;
            this.page = page;
            this.inventory = Bukkit.createInventory(this, 54, ChatColor.DARK_RED + title);
        }
        @Override public Inventory getInventory() { return inventory; }
    }

    private void openMain(Player p) {
        Menu menu = new Menu("Mi6 • Архів дипломатії", "main");
        Inventory inv = menu.getInventory();
        inv.setItem(10, item(Material.IRON_SWORD, "Війни", "Активні воєнні записи"));
        inv.setItem(12, item(Material.WRITABLE_BOOK, "Мирні договори", "Пропозиції та підписані угоди"));
        inv.setItem(14, item(Material.GOLDEN_HELMET, "Дипломатія", "Союзи, перемир'я, ненапад"));
        inv.setItem(16, item(Material.BOOKSHELF, "Реєстр документів", "Відкрити останні документи"));
        inv.setItem(22, item(Material.BARRIER, "Закрити"));
        p.openInventory(inv);
    }

    private void openList(Player p, String category) { openList(p, category, 0); }

    private void openList(Player p, String category, int page) {
        int safePage = Math.max(0, page);
        Menu menu = new Menu("Mi6 • " + category, category, safePage);
        Inventory inv = menu.getInventory();
        int shown = 0;
        List<String> matching = new ArrayList<>();
        ConfigurationSection docs = db.getConfigurationSection("documents");
        if (docs != null) {
            List<String> ids = new ArrayList<>(docs.getKeys(false));
            ids.sort((a,b) -> Integer.compare(Integer.parseInt(b), Integer.parseInt(a)));
            for (String id : ids) {
                String base = "documents." + id;
                String type = db.getString(base + ".type", "");
                if (!category.equals("Усі документи") && !matchesCategory(category, type)) continue;
                matching.add(id);
                shown++;
            }
        }
        int pageSize = 45;
        int start = safePage * pageSize;
        int end = Math.min(matching.size(), start + pageSize);
        for (int i = start; i < end; i++) {
            String id = matching.get(i), base = "documents." + id;
            inv.setItem(i - start, item(Material.PAPER, "#" + id + " • " + db.getString(base + ".type", ""),
                db.getString(base + ".from", "?") + " → " + db.getString(base + ".to", "?"),
                "Статус: " + db.getString(base + ".status", "?"),
                "Натисни, щоб отримати книгу-документ"));
        }
        if (shown == 0) inv.setItem(22, item(Material.GRAY_DYE, "Документів поки немає"));
        inv.setItem(45, item(Material.ARROW, "Назад"));
        if (safePage > 0) inv.setItem(48, item(Material.SPECTRAL_ARROW, "Попередня сторінка"));
        if (end < matching.size()) inv.setItem(50, item(Material.SPECTRAL_ARROW, "Наступна сторінка"));
        inv.setItem(53, item(Material.PAPER, "Сторінка " + (safePage + 1), "Документів: " + matching.size()));
        p.openInventory(inv);
    }

    private boolean matchesCategory(String category, String type) {
        if (category.equals("Війни")) return type.equals("WAR");
        if (category.equals("Мирні договори")) return type.equals("PEACE");
        if (category.equals("Дипломатія")) return type.equals("ALLIANCE") || type.equals("TRUCE") || type.equals("NON_AGGRESSION");
        return true;
    }

    private ItemStack makeBook(String id) {
        String p = "documents." + id;
        ItemStack book = new ItemStack(Material.WRITTEN_BOOK);
        BookMeta meta = (BookMeta) book.getItemMeta();
        meta.setTitle("Mi6 документ #" + id);
        meta.setAuthor("Mi6 • Архів");
        List<String> pages = new ArrayList<>();
        pages.add("MI6 • ОФІЦІЙНИЙ ДОКУМЕНТ\n\nНомер: #" + id +
            "\nТип: " + db.getString(p + ".type") +
            "\nСтатус: " + db.getString(p + ".status"));
        pages.add("Сторони:\n" + db.getString(p + ".from") + "\nта\n" + db.getString(p + ".to") +
            "\n\nАвтор запису: " + db.getString(p + ".actor"));
        pages.add("Умови / примітки:\n" + db.getString(p + ".details", "Не вказано") +
            "\n\nСтворено:\n" + db.getString(p + ".createdAt"));
        meta.setPages(pages);
        book.setItemMeta(meta);
        return book;
    }

    @EventHandler public void onChestUse(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK || e.getClickedBlock() == null) return;
        String loc = locationKey(e.getClickedBlock());
        String category = db.getString("archive-chests." + loc);
        if (category == null) return;
        e.setCancelled(true);
        Player player = e.getPlayer();
        switch (category.toLowerCase(Locale.ROOT)) {
            case "war" -> openList(player, "Війни");
            case "peace" -> openList(player, "Мирні договори");
            case "diplomacy" -> openList(player, "Дипломатія");
            default -> openList(player, "Усі документи");
        }
    }

    @EventHandler public void onArchiveChestBreak(BlockBreakEvent e) {
        String loc = locationKey(e.getBlock());
        if (db.contains("archive-chests." + loc)) {
            e.setCancelled(true);
            msg(e.getPlayer(), "Ця скриня є частиною дипломатичного архіву. Спочатку відв'яжи її через /mi6 chest remove.");
        }
    }

    @EventHandler public void onArchiveChestEntityExplosion(EntityExplodeEvent e) {
        if (!getConfig().getBoolean("archive.chests.protect-from-explosion", true)) return;
        e.blockList().removeIf(block -> db.contains("archive-chests." + locationKey(block)));
    }

    @EventHandler public void onArchiveChestBlockExplosion(BlockExplodeEvent e) {
        if (!getConfig().getBoolean("archive.chests.protect-from-explosion", true)) return;
        e.blockList().removeIf(block -> db.contains("archive-chests." + locationKey(block)));
    }

    private String locationKey(Block b) {
        return b.getWorld().getName() + "," + b.getX() + "," + b.getY() + "," + b.getZ();
    }

    @EventHandler public void onMenuClick(InventoryClickEvent e) {
        if (!(e.getInventory().getHolder() instanceof Mi6Plugin.Menu menu)) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p)) return;
        ItemStack clicked = e.getCurrentItem();
        if (clicked == null || !clicked.hasItemMeta()) return;
        String title = ChatColor.stripColor(clicked.getItemMeta().getDisplayName());
        if (menu.category.equals("main")) {
            switch (title) {
                case "Війни" -> openList(p, "Війни");
                case "Мирні договори" -> openList(p, "Мирні договори");
                case "Дипломатія" -> openList(p, "Дипломатія");
                case "Реєстр документів" -> openList(p, "Усі документи");
                case "Закрити" -> p.closeInventory();
            }
            return;
        }
        if (title.equals("Назад")) { openMain(p); return; }
        if (title.equals("Попередня сторінка")) { openList(p, menu.category, menu.page - 1); return; }
        if (title.equals("Наступна сторінка")) { openList(p, menu.category, menu.page + 1); return; }
        if (title.startsWith("#")) {
            String id = title.substring(1).split(" ")[0];
            if (db.contains("documents." + id)) {
                Map<Integer, ItemStack> leftover = p.getInventory().addItem(makeBook(id));
                leftover.values().forEach(it -> p.getWorld().dropItemNaturally(p.getLocation(), it));
                msg(p, "Документ #" + id + " видано у вигляді підписаної архівної книги.");
            }
        }
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] a) {
        if (a.length == 0 || a[0].equalsIgnoreCase("help")) { help(sender); return true; }
        if (a[0].equalsIgnoreCase("menu") || a[0].equalsIgnoreCase("gui")) {
            if (sender instanceof Player p) openMain(p); else msg(sender, "Ця команда доступна лише гравцю.");
            return true;
        }
        if (a[0].equalsIgnoreCase("status")) {
            int activeWars = 0, signed = 0, docs = db.getConfigurationSection("documents") == null ? 0 : db.getConfigurationSection("documents").getKeys(false).size();
            ConfigurationSection wars = db.getConfigurationSection("wars");
            if (wars != null) for (String k : wars.getKeys(false)) if ("ACTIVE".equals(db.getString("wars." + k + ".status"))) activeWars++;
            ConfigurationSection rel = db.getConfigurationSection("relations");
            if (rel != null) for (String type : rel.getKeys(false)) {
                ConfigurationSection entries = rel.getConfigurationSection(type);
                if (entries != null) for (String k : entries.getKeys(false)) if ("SIGNED".equals(db.getString("relations." + type + "." + k + ".status"))) signed++;
            }
            msg(sender, "Активних воєн: " + activeWars + "; чинних дипломатичних угод: " + signed + "; документів: " + docs + ".");
            return true;
        }
        if (a[0].equalsIgnoreCase("clan")) { clanCommand(sender, a); return true; }
        if (a[0].equalsIgnoreCase("chest")) { chestCommand(sender, a); return true; }
        if (a[0].equalsIgnoreCase("war")) { warCommand(sender, a); return true; }
        if (a[0].equalsIgnoreCase("peace")) { peaceCommand(sender, a); return true; }
        if (a[0].equalsIgnoreCase("relation")) { relationCommand(sender, a); return true; }
        if (a[0].equalsIgnoreCase("admin")) {
            if (!admin(sender)) return true;
            if (a.length > 1 && a[1].equalsIgnoreCase("reload")) {
                if (sqliteStore != null) {
                    try {
                        Optional<String> snapshot = sqliteStore.load();
                        db = new YamlConfiguration();
                        if (snapshot.isPresent()) db.loadFromString(snapshot.get());
                        msg(sender, "Дані перечитано з SQLite.");
                    } catch (Exception ex) { msg(sender, "Помилка читання бази: " + ex.getMessage()); }
                } else { db = YamlConfiguration.loadConfiguration(dbFile); msg(sender, "Дані перечитано з YAML."); }
            } else msg(sender, "Адмін: /mi6 admin reload");
            return true;
        }
        help(sender);
        return true;
    }

    private void clanCommand(CommandSender s, String[] a) {
        if (!admin(s)) return;
        if (a.length < 4 || !(a[1].equalsIgnoreCase("set") || a[1].equalsIgnoreCase("leader"))) {
            msg(s, "Використання: /mi6 clan set <гравець> <клан> або /mi6 clan leader <гравець> <клан>"); return;
        }
        Player target = Bukkit.getPlayerExact(a[2]);
        if (target == null) { msg(s, "Гравець має бути онлайн."); return; }
        String clan = a[3];
        db.set(memberPath(target.getUniqueId()) + ".clan", clan);
        db.set(clanPath(clan) + ".name", clan);
        if (a[1].equalsIgnoreCase("leader")) db.set(clanPath(clan) + ".leader", target.getUniqueId().toString());
        saveDb();
        msg(s, a[1].equalsIgnoreCase("leader")
            ? target.getName() + " призначений лідером " + clan + "."
            : "Гравця " + target.getName() + " прив'язано до клану " + clan + ".");
    }

    private void chestCommand(CommandSender s, String[] a) {
        if (!admin(s)) return;
        if (a.length < 2) { msg(s, "/mi6 chest set <war|peace|diplomacy|history> | list | remove"); return; }
        if (a[1].equalsIgnoreCase("list")) {
            ConfigurationSection sec = db.getConfigurationSection("archive-chests");
            if (sec == null || sec.getKeys(false).isEmpty()) { msg(s, "Архівні скрині не налаштовані."); return; }
            for (String k : sec.getKeys(false)) msg(s, k + " — " + sec.getString(k));
            return;
        }
        if (!(s instanceof Player p)) { msg(s, "Команда доступна лише гравцю."); return; }
        Block b = p.getTargetBlockExact(6);
        if (b == null || (b.getType() != Material.CHEST && b.getType() != Material.TRAPPED_CHEST)) {
            msg(s, "Подивись на звичайну або пастку-скриню на відстані до 6 блоків."); return;
        }
        String key = locationKey(b);
        if (a[1].equalsIgnoreCase("remove")) { db.set("archive-chests." + key, null); saveDb(); msg(s, "Архівну скриню відв'язано."); return; }
        if (a[1].equalsIgnoreCase("set") && a.length >= 3) {
            String type = n(a[2]);
            if (!Set.of("war", "peace", "diplomacy", "history").contains(type)) { msg(s, "Тип: war, peace, diplomacy або history."); return; }
            db.set("archive-chests." + key, type); saveDb(); msg(s, "Скриню призначено архівом Mi6 (" + type + ")."); return;
        }
        msg(s, "Використання: /mi6 chest set <type> | list | remove");
    }

    private boolean validOtherClan(Player p, String own, String other) {
        if (other == null || other.isBlank() || n(own).equals(n(other))) {
            msg(p, "Потрібно вказати інший клан."); return false;
        }
        if (!clanExists(other)) { msg(p, "Клан не знайдено."); return false; }
        return true;
    }

    private int activeWarCount(String clan) {
        int count = 0;
        ConfigurationSection wars = db.getConfigurationSection("wars");
        if (wars == null) return 0;
        for (String key : wars.getKeys(false)) {
            String status = db.getString("wars." + key + ".status", "");
            String attacker = db.getString("wars." + key + ".attacker", "");
            String defender = db.getString("wars." + key + ".defender", key);
            if (("ACTIVE".equals(status) || "PROPOSED".equals(status)) &&
                (n(clan).equals(n(attacker)) || n(clan).equals(n(defender)))) count++;
        }
        return count;
    }

    private boolean warCooldownReady(Player p, String clan) {
        String last = db.getString(clanPath(clan) + ".lastWarProposalAt");
        if (last == null) return true;
        try {
            long hours = Math.max(0, getConfig().getLong("diplomacy.war.cooldown-hours", 24));
            Instant readyAt = Instant.parse(last).plusSeconds(hours * 3600L);
            if (Instant.now().isBefore(readyAt)) {
                long minutes = Math.max(1, (readyAt.getEpochSecond() - Instant.now().getEpochSecond() + 59) / 60);
                msg(p, "Потрібно зачекати ще приблизно " + minutes + " хв. перед новою пропозицією війни.");
                return false;
            }
            return true;
        } catch (Exception ex) {
            getLogger().warning("Invalid war cooldown timestamp for " + clan);
            return true;
        }
    }

    private void warCommand(CommandSender s, String[] a) {
        if (a.length == 2 && a[1].equalsIgnoreCase("list")) {
            ConfigurationSection sec = db.getConfigurationSection("wars");
            if (sec == null) { msg(s, "Записів війни немає."); return; }
            for (String clan : sec.getKeys(false)) msg(s, clan + " — " + db.getString("wars." + clan + ".status"));
            return;
        }
        if (!(s instanceof Player p) || a.length < 3) { msg(s, "Використання: /mi6 war declare|accept|reject <клан> або /mi6 war list"); return; }
        if (!canManage(p)) return;
        String own = playerClan(p);
        if (a[1].equalsIgnoreCase("accept") || a[1].equalsIgnoreCase("reject")) {
            String attacker = a[2], wp = warPath(own);
            if (!n(db.getString(wp + ".attacker", "")).equals(n(attacker)) || !"PROPOSED".equals(db.getString(wp + ".status"))) {
                msg(p, "Очікуваної пропозиції війни від цього клану немає."); return;
            }
            boolean accepted = a[1].equalsIgnoreCase("accept");
            db.set(wp + ".status", accepted ? "ACTIVE" : "REJECTED");
            db.set(wp + ".resolvedAt", Instant.now().toString());
            document("WAR", attacker, own, accepted ? "ACTIVE" : "REJECTED", accepted ? "Оголошення війни підтверджено" : "Оголошення війни відхилено", p.getName());
            notifyClan(attacker, accepted ? "Клан " + own + " підтвердив війну." : "Клан " + own + " відхилив оголошення війни.");
            saveDb(); msg(p, accepted ? "Війну підтверджено." : "Оголошення війни відхилено."); return;
        }
        if (!a[1].equalsIgnoreCase("declare")) { msg(p, "Доступно: declare, accept, reject, list."); return; }
        String target = a[2];
        if (!validOtherClan(p, own, target)) return;
        int maxWars = Math.max(1, getConfig().getInt("diplomacy.war.max-active-wars-per-clan", 3));
        if (activeWarCount(own) >= maxWars) { msg(p, "Твій клан уже досяг ліміту активних/очікуваних воєн (" + maxWars + ")."); return; }
        if (activeWarCount(target) >= maxWars) { msg(p, "Цільовий клан уже досяг ліміту активних/очікуваних воєн."); return; }
        if (!warCooldownReady(p, own)) return;
        String wp = warPath(target);
        if (Set.of("ACTIVE", "PROPOSED").contains(db.getString(wp + ".status", ""))) { msg(p, "Для цього клану вже є активна або очікувана війна."); return; }
        db.set(wp + ".status", "PROPOSED"); db.set(wp + ".attacker", own); db.set(wp + ".defender", target);
        db.set(wp + ".createdAt", Instant.now().toString()); db.set(wp + ".createdBy", p.getName());
        db.set(clanPath(own) + ".lastWarProposalAt", Instant.now().toString());
        document("WAR", own, target, "PROPOSED", "Пропозиція оголошення війни", p.getName());
        notifyClan(target, "Клан " + own + " надіслав пропозицію війни. Лідер може прийняти /mi6 war accept " + own + " або відхилити /mi6 war reject " + own);
        saveDb(); msg(p, "Пропозицію війни надіслано клану " + target + ".");
    }

    private void peaceCommand(CommandSender s, String[] a) {
        if (!(s instanceof Player p) || a.length < 3) { msg(s, "Використання: /mi6 peace propose|accept|reject <клан>"); return; }
        if (!canManage(p)) return;
        String own = playerClan(p), other = a[2];
        if (!validOtherClan(p, own, other)) return;
        String key = "peace." + n(own) + "." + n(other);
        if (a[1].equalsIgnoreCase("propose")) {
            if ("PROPOSED".equals(db.getString(key + ".status"))) { msg(p, "Ти вже надіслав цю пропозицію."); return; }
            db.set(key + ".status", "PROPOSED"); db.set(key + ".from", own); db.set(key + ".to", other);
            db.set(key + ".createdAt", Instant.now().toString()); db.set(key + ".createdBy", p.getName());
            document("PEACE", own, other, "PROPOSED", "Пропозиція мирної угоди", p.getName());
            notifyClan(other, "Клан " + own + " запропонував мир. Лідер може прийняти: /mi6 peace accept " + own);
            saveDb(); msg(p, "Пропозицію миру надіслано."); return;
        }
        if (a[1].equalsIgnoreCase("reject")) {
            String incoming = "peace." + n(other) + "." + n(own);
            if (!"PROPOSED".equals(db.getString(incoming + ".status"))) { msg(p, "Вхідної пропозиції від цього клану немає."); return; }
            db.set(incoming + ".status", "REJECTED");
            document("PEACE", other, own, "REJECTED", "Мирну пропозицію відхилено", p.getName());
            notifyClan(other, "Клан " + own + " відхилив пропозицію миру.");
            saveDb(); msg(p, "Пропозицію миру відхилено."); return;
        }
        if (a[1].equalsIgnoreCase("accept")) {
            String incoming = "peace." + n(other) + "." + n(own);
            if (!"PROPOSED".equals(db.getString(incoming + ".status"))) { msg(p, "Вхідної пропозиції від цього клану немає."); return; }
            db.set(incoming + ".status", "SIGNED"); db.set(incoming + ".signedAt", Instant.now().toString());
            String ownWar = warPath(own), otherWar = warPath(other);
            if ("ACTIVE".equals(db.getString(ownWar + ".status")) &&
                n(db.getString(ownWar + ".attacker", "")).equals(n(other))) db.set(ownWar + ".status", "ENDED_BY_PEACE");
            if ("ACTIVE".equals(db.getString(otherWar + ".status")) &&
                n(db.getString(otherWar + ".attacker", "")).equals(n(own))) db.set(otherWar + ".status", "ENDED_BY_PEACE");
            document("PEACE", other, own, "SIGNED", "Мирну угоду підписано обома сторонами", p.getName());
            notifyClan(other, "Мирну угоду з кланом " + own + " підписано.");
            saveDb(); msg(p, "Мирну угоду підписано."); return;
        }
        msg(p, "Доступно: propose або accept.");
    }

    private void relationCommand(CommandSender s, String[] a) {
        if (!(s instanceof Player p) || a.length < 4) { msg(s, "/mi6 relation propose|accept|reject <alliance|truce|non_aggression> <клан> [дні]"); return; }
        if (!canManage(p)) return;
        String action = a[1].toLowerCase(Locale.ROOT), type = a[2].toLowerCase(Locale.ROOT), own = playerClan(p), other = a[3];
        if (!Set.of("alliance", "truce", "non_aggression").contains(type)) { msg(p, "Тип: alliance, truce або non_aggression."); return; }
        if (!validOtherClan(p, own, other)) return;
        String incoming = treatyPath(type, other) + "." + n(own);
        String outgoing = treatyPath(type, own) + "." + n(other);
        if (action.equals("propose")) {
            if ("PROPOSED".equals(db.getString(outgoing + ".status"))) { msg(p, "Така пропозиція вже очікує відповіді."); return; }
            int days = 0;
            if (type.equals("truce") && a.length >= 5) try { days = Math.max(1, Math.min(365, Integer.parseInt(a[4]))); } catch (NumberFormatException ignored) {}
            db.set(outgoing + ".status", "PROPOSED"); db.set(outgoing + ".from", own); db.set(outgoing + ".to", other);
            db.set(outgoing + ".days", days); db.set(outgoing + ".createdAt", Instant.now().toString());
            document(type.toUpperCase(Locale.ROOT), own, other, "PROPOSED", days > 0 ? "Тривалість: " + days + " днів" : "Дипломатична пропозиція", p.getName());
            notifyClan(other, "Клан " + own + " надіслав пропозицію " + type + ". Прийняти: /mi6 relation accept " + type + " " + own);
            saveDb(); msg(p, "Дипломатичну пропозицію надіслано."); return;
        }
        if (action.equals("reject")) {
            if (!"PROPOSED".equals(db.getString(incoming + ".status"))) { msg(p, "Вхідної пропозиції цього типу немає."); return; }
            db.set(incoming + ".status", "REJECTED");
            document(type.toUpperCase(Locale.ROOT), other, own, "REJECTED", "Дипломатичну пропозицію відхилено", p.getName());
            notifyClan(other, "Клан " + own + " відхилив пропозицію " + type + ".");
            saveDb(); msg(p, "Пропозицію відхилено."); return;
        }
        if (action.equals("accept")) {
            if (!"PROPOSED".equals(db.getString(incoming + ".status"))) { msg(p, "Вхідної пропозиції цього типу немає."); return; }
            db.set(incoming + ".status", "SIGNED"); db.set(incoming + ".signedAt", Instant.now().toString());
            int days = db.getInt(incoming + ".days", 0);
            if (type.equals("truce") && days > 0) db.set(incoming + ".expiresAt", Instant.now().plusSeconds(days * 86400L).toString());
            document(type.toUpperCase(Locale.ROOT), other, own, "SIGNED", "Угоду прийнято" + (days > 0 ? " на " + days + " днів" : ""), p.getName());
            notifyClan(other, "Клан " + own + " прийняв вашу угоду " + type + ".");
            saveDb(); msg(p, "Дипломатичну угоду підписано."); return;
        }
        msg(p, "Доступно: propose або accept.");
    }

    private void help(CommandSender s) {
        msg(s, "§6Mi6 • Кланова дипломатія");
        msg(s, "/mi6 menu — відкрити архівне меню");
        msg(s, "/mi6 clan set <гравець> <клан> | leader <гравець> <клан> — адмін-прив'язка");
        msg(s, "/mi6 war declare <клан> | /mi6 war list");
        msg(s, "/mi6 peace propose|accept|reject <клан>");
        msg(s, "/mi6 relation propose|accept|reject <alliance|truce|non_aggression> <клан> [дні]");
        msg(s, "/mi6 chest set <war|peace|diplomacy|history> | list | remove");
        msg(s, "/mi6 status | /mi6 admin reload");
        msg(s, "§cКланова прив'язка зараз керується Mi6 вручну; адаптер zMClans ще не підключений.");
    }
}
