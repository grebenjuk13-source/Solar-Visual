package ua.minesmp.mi6;

import org.bukkit.ChatColor;
import org.bukkit.command.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

public final class Mi6Plugin extends JavaPlugin implements CommandExecutor {
    private YamlConfiguration store;
    private File storeFile;

    @Override public void onEnable() {
        if (!getDataFolder().exists() && !getDataFolder().mkdirs()) {
            getLogger().severe("Cannot create plugin data directory.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        storeFile = new File(getDataFolder(), "records.yml");
        store = YamlConfiguration.loadConfiguration(storeFile);
        PluginCommand command = getCommand("mi6");
        if (command != null) command.setExecutor(this);
        getLogger().info("Mi6 enabled. Data file: " + storeFile.getName());
    }

    @Override public void onDisable() { saveStore(); }

    private void saveStore() {
        if (store == null || storeFile == null) return;
        try { store.save(storeFile); }
        catch (IOException ex) { getLogger().severe("Could not save records.yml: " + ex.getMessage()); }
    }

    private String norm(String value) {
        return value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "_");
    }
    private String path(String category, String clan) { return category + "." + norm(clan); }
    private void msg(CommandSender sender, String text) {
        sender.sendMessage(ChatColor.DARK_GRAY + "[" + ChatColor.RED + "Mi6" + ChatColor.DARK_GRAY + "] " + ChatColor.WHITE + text);
    }
    private boolean admin(CommandSender sender) {
        if (sender.hasPermission("mi6.admin") || sender.isOp()) return true;
        msg(sender, "Для цієї дії потрібен дозвіл mi6.admin.");
        return false;
    }
    private void usage(CommandSender s) {
        msg(s, "§6Команди Mi6:");
        msg(s, "/mi6 war declare <clan> — оголосити війну (адмін)");
        msg(s, "/mi6 war list — список воєн");
        msg(s, "/mi6 peace propose <clan> — запропонувати мир");
        msg(s, "/mi6 peace accept <clan> — підписати мир");
        msg(s, "/mi6 status — коротка статистика");
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0 || args[0].equalsIgnoreCase("help")) { usage(sender); return true; }
        if (args[0].equalsIgnoreCase("status")) {
            int wars = 0, treaties = 0;
            for (String k : store.getKeys(true)) {
                if (k.endsWith(".status") && "ACTIVE".equals(store.getString(k))) wars++;
                if (k.endsWith(".status") && "SIGNED".equals(store.getString(k))) treaties++;
            }
            msg(sender, "Активні записи війни: " + wars + "; підписані мирні угоди: " + treaties + ".");
            return true;
        }
        if (args[0].equalsIgnoreCase("admin")) {
            if (!admin(sender)) return true;
            if (args.length > 1 && args[1].equalsIgnoreCase("reload")) {
                store = YamlConfiguration.loadConfiguration(storeFile);
                msg(sender, "Дані перезавантажено.");
            } else msg(sender, "Адмін-команда: /mi6 admin reload");
            return true;
        }
        if (args[0].equalsIgnoreCase("war")) {
            if (args.length == 2 && args[1].equalsIgnoreCase("list")) {
                Set<String> clans = store.getConfigurationSection("wars") == null
                    ? Set.of() : store.getConfigurationSection("wars").getKeys(false);
                msg(sender, "Записи війни:");
                for (String clan : clans) msg(sender, clan + " — " + store.getString(path("wars", clan) + ".status", "UNKNOWN"));
                return true;
            }
            if (args.length < 3) { usage(sender); return true; }
            if (!args[1].equalsIgnoreCase("declare")) { msg(sender, "Підтримується: /mi6 war declare <clan>"); return true; }
            if (!admin(sender)) return true;
            String clan = args[2], p = path("wars", clan);
            store.set(p + ".status", "ACTIVE");
            store.set(p + ".target", clan);
            store.set(p + ".createdAt", Instant.now().toString());
            store.set(p + ".createdBy", sender.getName());
            saveStore();
            msg(sender, "Запис війни проти " + clan + " створено.");
            return true;
        }
        if (args[0].equalsIgnoreCase("peace")) {
            if (args.length < 3) { usage(sender); return true; }
            if (!admin(sender)) return true;
            String action = args[1].toLowerCase(Locale.ROOT), clan = args[2], p = path("treaties", clan);
            if (action.equals("propose")) {
                store.set(p + ".status", "PROPOSED");
                store.set(p + ".createdAt", Instant.now().toString());
                store.set(p + ".createdBy", sender.getName());
                saveStore();
                msg(sender, "Пропозицію миру для " + clan + " записано.");
                return true;
            }
            if (action.equals("accept")) {
                if (!"PROPOSED".equals(store.getString(p + ".status"))) {
                    msg(sender, "Для цього клану немає пропозиції миру.");
                    return true;
                }
                store.set(p + ".status", "SIGNED");
                store.set(p + ".signedAt", Instant.now().toString());
                store.set(p + ".signedBy", sender.getName());
                String war = path("wars", clan);
                if ("ACTIVE".equals(store.getString(war + ".status"))) store.set(war + ".status", "ENDED_BY_PEACE");
                saveStore();
                msg(sender, "Мирну угоду підписано. Запис війни завершено, якщо він був активний.");
                return true;
            }
            msg(sender, "Підтримується: propose або accept.");
            return true;
        }
        usage(sender);
        return true;
    }
}