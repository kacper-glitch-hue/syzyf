package pl.szaman;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.block.Block;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDropItemEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.util.RayTraceResult;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

public final class SzamanPlugin extends JavaPlugin implements Listener, TabExecutor {

    private static final String ADMIN = "szaman.admin";
    private static final int GUI_SLOTS = 45;
    private static final int PERKS_VERSION = 3;

    // ================= modele =================

    static final class Perk {
        final String id;
        String name = "&f";
        List<String> description = new ArrayList<>();
        int maxLevel = 4;
        List<Double> values = new ArrayList<>();
        List<Integer> costs = new ArrayList<>();
        String bonusLine = "Bonus +{value}";
        boolean showLevelList = true;
        String currentStyle = "level";
        String currentBonusLine = "{value}";
        double chance = 0;
        double multiplier = 1.0;
        int decimals = 1;
        boolean comingSoon = false;

        Perk(String id) {
            this.id = id;
        }

        double value(int level) {
            if (level <= 0 || values.isEmpty()) return 0;
            return values.get(Math.min(level, values.size()) - 1);
        }

        int cost(int nextLevel) {
            if (costs.isEmpty()) return 1;
            return costs.get(Math.min(Math.max(nextLevel, 1), costs.size()) - 1);
        }

        String fmt(double v) {
            return String.format(Locale.US, "%." + Math.max(0, decimals) + "f", v);
        }
    }

    static final class Session {
        final boolean editor;
        String selected;

        Session(boolean editor) {
            this.editor = editor;
        }
    }

    // ================= stan =================

    private final Map<String, Perk> perks = new LinkedHashMap<>();
    private final Map<UUID, Map<String, Integer>> levels = new HashMap<>();
    private final Map<Integer, ItemStack> decor = new HashMap<>();
    private final Map<String, Integer> perkSlots = new HashMap<>();
    private final Map<String, ItemStack> perkIcons = new HashMap<>();
    private ItemStack currency;

    private final Map<Inventory, Session> sessions = new HashMap<>();
    private final Map<UUID, Long> frozen = new HashMap<>();
    private final Map<UUID, Long> immune = new HashMap<>();
    private final Set<UUID> debugOn = new HashSet<>();
    private final Map<String, Long> resetPending = new HashMap<>();

    private final Set<Material> dropBlocks = new HashSet<>();
    private boolean dropAll;
    private long immunityMs;

    private File perksFile;
    private File layoutFile;
    private File dataFile;
    private boolean dataDirty;
    private NamespacedKey healthKey;

    // ================= start / stop =================

    @Override
    public void onEnable() {
        saveDefaultConfig();
        getDataFolder().mkdirs();
        perksFile = new File(getDataFolder(), "perks.yml");
        layoutFile = new File(getDataFolder(), "layout.yml");
        dataFile = new File(getDataFolder(), "data.yml");
        if (!perksFile.exists()) saveResource("perks.yml", false);
        healthKey = new NamespacedKey(this, "perk_zycie");

        loadSettings();
        loadPerks();
        loadLayout();
        loadData();

        Bukkit.getPluginManager().registerEvents(this, this);
        var cmd = getCommand("szaman");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }

        for (Player p : Bukkit.getOnlinePlayers()) applyHealth(p);

        // zapis danych graczy tylko gdy cos sie zmienilo, plik zapisywany asynchronicznie
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (dataDirty) saveData(false);
        }, 600L, 600L);

        // sprzatanie wygaslych uwiezien
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            long now = System.currentTimeMillis();
            frozen.values().removeIf(t -> t <= now);
            immune.values().removeIf(t -> t <= now);
        }, 100L, 100L);

        // efekt wizualny na uwiezionych
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (frozen.isEmpty()) return;
            long now = System.currentTimeMillis();
            for (Map.Entry<UUID, Long> en : frozen.entrySet()) {
                if (en.getValue() <= now) continue;
                Player fp = Bukkit.getPlayer(en.getKey());
                if (fp != null) {
                    fp.getWorld().spawnParticle(Particle.SNOWFLAKE, fp.getLocation().add(0, 1, 0), 6, 0.4, 0.8, 0.4, 0.01);
                }
            }
        }, 10L, 10L);
    }

    @Override
    public void onDisable() {
        closeAllGuis();
        for (Player p : Bukkit.getOnlinePlayers()) {
            // zdejmij modyfikator zycia, zeby nie zostal po usunieciu pluginu (wroci przy wejsciu)
            AttributeInstance a = p.getAttribute(Attribute.MAX_HEALTH);
            if (a != null) removeHealthModifier(a);
        }
        saveLayout();
        saveData(true);
    }

    private void loadSettings() {
        dropBlocks.clear();
        dropAll = false;
        for (String s : getConfig().getStringList("drop-blocks")) {
            if (s.equals("*")) {
                dropAll = true;
                continue;
            }
            Material m = Material.matchMaterial(s);
            if (m != null) dropBlocks.add(m);
        }
        immunityMs = Math.max(0, getConfig().getLong("imprison-immunity-seconds", 3)) * 1000L;
    }

    private void saveDropBlocks() {
        List<String> names = new ArrayList<>();
        if (dropAll) names.add("*");
        List<String> mats = new ArrayList<>();
        for (Material m : dropBlocks) mats.add(m.name());
        Collections.sort(mats);
        names.addAll(mats);
        getConfig().set("drop-blocks", names);
        saveConfig();
    }

    private void dbg(Player p, String text) {
        p.sendMessage(color("&8[&7debug&8] &7" + text));
    }

    private void closeAllGuis() {
        for (Inventory inv : new ArrayList<>(sessions.keySet())) {
            for (var v : new ArrayList<>(inv.getViewers())) v.closeInventory();
        }
        sessions.clear();
    }

    // ================= pomocnicze =================

    private static Component color(String s) {
        return LegacyComponentSerializer.legacyAmpersand().deserialize(s);
    }

    private static Component line(String legacy) {
        return color(legacy).decoration(TextDecoration.ITALIC, false);
    }

    private static boolean isAir(ItemStack it) {
        return it == null || it.getType().isAir();
    }

    private static String strip(String s) {
        return s.replaceAll("(?i)&[0-9a-fk-or]", "");
    }

    private String tpl(String key, String def) {
        return getConfig().getString("lore." + key, def);
    }

    private String message(String key) {
        return getConfig().getString("messages." + key, "");
    }

    private void send(CommandSender s, String text) {
        s.sendMessage(color(getConfig().getString("messages.prefix", "") + text));
    }

    private int level(UUID id, String perk) {
        Map<String, Integer> m = levels.get(id);
        if (m == null) return 0;
        Integer l = m.get(perk);
        return l == null ? 0 : l;
    }

    private void setLevel(UUID id, String perk, int lvl) {
        levels.computeIfAbsent(id, k -> new HashMap<>()).put(perk, lvl);
        dataDirty = true;
    }

    private static boolean roll(double percent) {
        return ThreadLocalRandom.current().nextDouble() * 100.0 < percent;
    }

    private Perk perkAtSlot(int slot) {
        for (Map.Entry<String, Integer> en : perkSlots.entrySet()) {
            if (en.getValue() == slot) return perks.get(en.getKey());
        }
        return null;
    }

    // ================= wczytywanie / zapis =================

    private void loadPerks() {
        perks.clear();
        YamlConfiguration y = YamlConfiguration.loadConfiguration(perksFile);
        ConfigurationSection sec = y.getConfigurationSection("perks");
        if (sec == null) return;
        for (String id : sec.getKeys(false)) {
            ConfigurationSection c = sec.getConfigurationSection(id);
            if (c == null) continue;
            Perk p = new Perk(id);
            p.name = c.getString("name", "&f" + id);
            p.description = new ArrayList<>(c.getStringList("description"));
            p.maxLevel = Math.max(1, c.getInt("max-level", 4));
            p.values = new ArrayList<>(c.getDoubleList("values"));
            p.costs = new ArrayList<>(c.getIntegerList("costs"));
            p.bonusLine = c.getString("bonus-line", "Bonus +{value}");
            p.showLevelList = c.getBoolean("show-level-list", true);
            p.currentStyle = c.getString("current-style", "level").toLowerCase(Locale.ROOT);
            p.currentBonusLine = c.getString("current-bonus-line", "{value}");
            p.chance = c.getDouble("chance", 0);
            p.multiplier = c.getDouble("multiplier", 1.0);
            p.decimals = c.getInt("decimals", 1);
            p.comingSoon = c.getBoolean("coming-soon", false);
            while (p.values.size() < p.maxLevel) p.values.add(p.values.isEmpty() ? 0.0 : p.values.get(p.values.size() - 1));
            while (p.costs.size() < p.maxLevel) p.costs.add(p.costs.isEmpty() ? 1 : p.costs.get(p.costs.size() - 1));
            perks.put(id, p);
        }
        int ver = y.getInt("version", 1);
        if (ver < PERKS_VERSION) {
            if (ver < 2) {
                // koszty: jednakowe (np. 100/100/100/100) -> rosna o 50 na poziom; perk dropu zostaje staly
                for (Perk p : perks.values()) {
                    if (p.id.equals("drop")) continue;
                    boolean uniform = true;
                    for (int c : p.costs) {
                        if (c != p.costs.get(0)) uniform = false;
                    }
                    if (!uniform) continue;
                    int base = p.costs.get(0);
                    for (int i = 0; i < p.costs.size(); i++) p.costs.set(i, base + 50 * i);
                }
            }
            if (ver < 3) {
                // mniejsze procenty - ruszamy tylko wartosci, ktore nadal sa starymi domyslnymi
                Perk jail = perks.get("uwiezienie");
                if (jail != null && jail.chance == 15.0) jail.chance = 5.0;
                Perk vamp = perks.get("wampiryzm");
                if (vamp != null && vamp.chance == 25.0) vamp.chance = 10.0;
                Perk drop = perks.get("drop");
                if (drop != null && drop.values.equals(List.of(10.0, 20.0, 35.0, 50.0))) {
                    drop.values = new ArrayList<>(List.of(5.0, 10.0, 15.0, 20.0));
                }
            }
            savePerks();
        }
    }

    private void savePerks() {
        YamlConfiguration y = new YamlConfiguration();
        y.set("version", PERKS_VERSION);
        for (Perk p : perks.values()) {
            String b = "perks." + p.id + ".";
            y.set(b + "name", p.name);
            y.set(b + "description", p.description);
            y.set(b + "max-level", p.maxLevel);
            y.set(b + "values", p.values);
            y.set(b + "costs", p.costs);
            y.set(b + "multiplier", p.multiplier);
            y.set(b + "decimals", p.decimals);
            y.set(b + "chance", p.chance);
            y.set(b + "bonus-line", p.bonusLine);
            y.set(b + "show-level-list", p.showLevelList);
            y.set(b + "current-style", p.currentStyle);
            y.set(b + "current-bonus-line", p.currentBonusLine);
            y.set(b + "coming-soon", p.comingSoon);
        }
        try {
            y.save(perksFile);
        } catch (IOException ex) {
            getLogger().warning("Nie zapisano perks.yml: " + ex.getMessage());
        }
    }

    private void loadLayout() {
        decor.clear();
        perkSlots.clear();
        perkIcons.clear();
        currency = null;

        if (!layoutFile.exists()) {
            defaultLayout();
            saveLayout();
            return;
        }
        YamlConfiguration y = YamlConfiguration.loadConfiguration(layoutFile);
        ItemStack cur = y.getItemStack("currency");
        if (!isAir(cur)) currency = cur;

        ConfigurationSection d = y.getConfigurationSection("decor");
        if (d != null) {
            for (String k : d.getKeys(false)) {
                try {
                    int slot = Integer.parseInt(k);
                    ItemStack it = d.getItemStack(k);
                    if (!isAir(it)) decor.put(slot, it);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        ConfigurationSection ps = y.getConfigurationSection("perks");
        if (ps != null) {
            for (String id : ps.getKeys(false)) {
                int slot = ps.getInt(id + ".slot", -1);
                if (slot >= 0) perkSlots.put(id, slot);
                ItemStack ic = ps.getItemStack(id + ".icon");
                if (!isAir(ic)) perkIcons.put(id, ic);
            }
        }
        ensureIcons();
    }

    private void saveLayout() {
        YamlConfiguration y = new YamlConfiguration();
        if (!isAir(currency)) y.set("currency", currency);
        for (Map.Entry<Integer, ItemStack> en : decor.entrySet()) y.set("decor." + en.getKey(), en.getValue());
        for (Perk p : perks.values()) {
            Integer slot = perkSlots.get(p.id);
            if (slot != null) y.set("perks." + p.id + ".slot", slot);
            ItemStack ic = perkIcons.get(p.id);
            if (ic != null) y.set("perks." + p.id + ".icon", ic);
        }
        try {
            y.save(layoutFile);
        } catch (IOException ex) {
            getLogger().warning("Nie zapisano layout.yml: " + ex.getMessage());
        }
    }

    private ItemStack pane(Material m) {
        ItemStack it = new ItemStack(m);
        ItemMeta meta = it.getItemMeta();
        if (meta != null) {
            meta.displayName(Component.text(" "));
            it.setItemMeta(meta);
        }
        return it;
    }

    private Material defaultIconMaterial(String id) {
        return switch (id) {
            case "sila" -> Material.NETHERITE_SWORD;
            case "drop" -> Material.NETHERITE_PICKAXE;
            case "wampiryzm" -> Material.REDSTONE;
            case "zycie" -> Material.BUNDLE;
            case "uwiezienie" -> Material.LEAD;
            default -> Material.PAPER;
        };
    }

    private int defaultSlot(String id) {
        return switch (id) {
            case "sila" -> 20;
            case "drop" -> 21;
            case "wampiryzm" -> 22;
            case "zycie" -> 23;
            case "uwiezienie" -> 24;
            default -> -1;
        };
    }

    private void ensureIcons() {
        for (Perk p : perks.values()) {
            if (!perkIcons.containsKey(p.id)) perkIcons.put(p.id, new ItemStack(defaultIconMaterial(p.id)));
        }
    }

    /** Uklad jak na screenie: niebieskie rogi, szare tlo, szyny po bokach, perki w srodkowym rzedzie. */
    private void defaultLayout() {
        decor.clear();
        perkSlots.clear();
        perkIcons.clear();

        for (int i = 0; i < GUI_SLOTS; i++) decor.put(i, pane(Material.LIGHT_GRAY_STAINED_GLASS_PANE));
        for (int s : new int[]{0, 8, 36, 44}) decor.put(s, pane(Material.BLUE_STAINED_GLASS_PANE));
        for (int s : new int[]{1, 7, 9, 17, 27, 35, 37, 43}) decor.put(s, pane(Material.LIGHT_BLUE_STAINED_GLASS_PANE));
        decor.put(18, pane(Material.RAIL));
        decor.put(26, pane(Material.RAIL));

        for (Perk p : perks.values()) {
            int slot = defaultSlot(p.id);
            if (slot >= 0) {
                perkSlots.put(p.id, slot);
                decor.remove(slot);
            }
        }
        ensureIcons();
    }

    private void loadData() {
        levels.clear();
        if (!dataFile.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(dataFile);
        ConfigurationSection sec = y.getConfigurationSection("players");
        if (sec == null) return;
        for (String u : sec.getKeys(false)) {
            try {
                UUID id = UUID.fromString(u);
                ConfigurationSection pc = sec.getConfigurationSection(u);
                if (pc == null) continue;
                Map<String, Integer> m = new HashMap<>();
                for (String k : pc.getKeys(false)) m.put(k, pc.getInt(k));
                levels.put(id, m);
            } catch (IllegalArgumentException ignored) {
            }
        }
    }

    private void saveData(boolean sync) {
        YamlConfiguration y = new YamlConfiguration();
        for (Map.Entry<UUID, Map<String, Integer>> en : levels.entrySet()) {
            for (Map.Entry<String, Integer> pe : en.getValue().entrySet()) {
                if (pe.getValue() > 0) y.set("players." + en.getKey() + "." + pe.getKey(), pe.getValue());
            }
        }
        String str = y.saveToString();
        dataDirty = false;
        if (sync) {
            writeData(str);
        } else {
            Bukkit.getScheduler().runTaskAsynchronously(this, () -> writeData(str));
        }
    }

    private synchronized void writeData(String str) {
        try {
            Files.writeString(dataFile.toPath(), str, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            getLogger().warning("Nie zapisano data.yml: " + ex.getMessage());
        }
    }

    // ================= wyglad perkow =================

    private Component currencyName() {
        if (isAir(currency)) return Component.text("(brak odlamka)", NamedTextColor.RED);
        ItemMeta m = currency.getItemMeta();
        if (m != null && m.hasDisplayName() && m.displayName() != null) return m.displayName();
        return Component.translatable(currency.getType().translationKey());
    }

    private ItemStack perkItem(Perk perk, int level) {
        ItemStack base = perkIcons.get(perk.id);
        ItemStack it = isAir(base) ? new ItemStack(Material.PAPER) : base.clone();
        it.setAmount(1);
        ItemMeta m = it.getItemMeta();
        if (m == null) return it;
        m.displayName(line(perk.name));
        m.lore(buildLore(perk, level));
        it.setItemMeta(m);
        return it;
    }

    private List<Component> buildLore(Perk perk, int level) {
        List<Component> out = new ArrayList<>();
        boolean maxed = level >= perk.maxLevel;

        for (String d : perk.description) {
            out.add(line(tpl("description", "&7» &f{text}").replace("{text}", d)));
        }
        out.add(Component.empty());

        if ("bonus".equals(perk.currentStyle)) {
            String bonus = perk.currentBonusLine.replace("{value}", perk.fmt(perk.value(level)));
            out.add(line(tpl("current-bonus", "&7» Obecny bonus: &e{bonus}").replace("{bonus}", bonus)));
        } else if (level <= 0) {
            out.add(line(tpl("level-locked", "&7» Poziom: &cNIEODBLOKOWANE")));
        } else {
            out.add(line(tpl("level-unlocked", "&7» Poziom: &f{level}&a★").replace("{level}", String.valueOf(level))));
        }
        out.add(line(tpl("max-level", "&7» Maksymalny poziom: &f{max}&a★").replace("{max}", String.valueOf(perk.maxLevel))));
        out.add(Component.empty());

        if (!maxed) {
            String raw = tpl("cost", "&7» Koszt &f&l{amount}x &r{currency}")
                    .replace("{amount}", String.valueOf(perk.cost(level + 1)));
            Component cost = color(raw).replaceText(b -> b.matchLiteral("{currency}").replacement(currencyName()));
            out.add(cost.decoration(TextDecoration.ITALIC, false));
        } else {
            out.add(line(tpl("maxed", "&a» Osiągnięto maksymalny poziom!")));
        }
        out.add(Component.empty());

        if (perk.comingSoon) {
            out.add(line(tpl("soon", "&b&lTen perk pojawi się niedługo!")));
            out.add(Component.empty());
        }

        if (perk.showLevelList) {
            out.add(line(tpl("bonuses-header", "&7Bonusy za poziomy:")));
            for (int i = 1; i <= perk.maxLevel; i++) {
                String text = perk.bonusLine.replace("{value}", perk.fmt(perk.value(i)));
                String tmpl = level >= i
                        ? tpl("bonus-unlocked", "&a★ &a{text}")
                        : tpl("bonus-locked", "&c★ &7{text}");
                out.add(line(tmpl.replace("{text}", text)));
            }
            out.add(Component.empty());
        }

        if (!maxed && !perk.comingSoon) out.add(line(tpl("click", "&7» &aKliknij &a&lPPM &aaby zakupić perk!")));

        while (!out.isEmpty() && Component.empty().equals(out.get(out.size() - 1))) out.remove(out.size() - 1);
        return out;
    }

    // ================= GUI gracza =================

    private void openMain(Player p) {
        Inventory inv = Bukkit.createInventory(null, GUI_SLOTS, color(getConfig().getString("gui-title", "&8Szaman")));
        sessions.put(inv, new Session(false));
        renderMain(inv, p);
        p.openInventory(inv);
    }

    private void renderMain(Inventory inv, Player p) {
        inv.clear();
        for (Map.Entry<Integer, ItemStack> en : decor.entrySet()) {
            int s = en.getKey();
            if (s >= 0 && s < GUI_SLOTS) inv.setItem(s, en.getValue().clone());
        }
        for (Perk perk : perks.values()) {
            Integer slot = perkSlots.get(perk.id);
            if (slot == null || slot < 0 || slot >= GUI_SLOTS) continue;
            inv.setItem(slot, perkItem(perk, level(p.getUniqueId(), perk.id)));
        }
    }

    private int count(Player p, ItemStack ref) {
        int n = 0;
        for (ItemStack it : p.getInventory().getStorageContents()) {
            if (it != null && it.isSimilar(ref)) n += it.getAmount();
        }
        return n;
    }

    private void take(Player p, ItemStack ref, int amount) {
        ItemStack[] c = p.getInventory().getStorageContents();
        for (int i = 0; i < c.length && amount > 0; i++) {
            ItemStack it = c[i];
            if (it == null || !it.isSimilar(ref)) continue;
            int t = Math.min(amount, it.getAmount());
            if (t >= it.getAmount()) c[i] = null;
            else it.setAmount(it.getAmount() - t);
            amount -= t;
        }
        p.getInventory().setStorageContents(c);
    }

    private void tryBuy(Player p, Perk perk) {
        if (perk.comingSoon) {
            p.sendMessage(color(getConfig().getString("messages.prefix", "") + message("soon")));
            return;
        }
        if (isAir(currency)) {
            p.sendMessage(color(getConfig().getString("messages.prefix", "") + message("no-currency")));
            return;
        }
        int lvl = level(p.getUniqueId(), perk.id);
        if (lvl >= perk.maxLevel) {
            p.sendMessage(color(getConfig().getString("messages.prefix", "") + message("max-level")));
            return;
        }
        int cost = perk.cost(lvl + 1);
        if (count(p, currency) < cost) {
            p.sendMessage(color(getConfig().getString("messages.prefix", "")
                    + message("not-enough").replace("{cost}", String.valueOf(cost))));
            p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 1f, 1f);
            return;
        }
        take(p, currency, cost);
        setLevel(p.getUniqueId(), perk.id, lvl + 1);
        if (perk.id.equals("zycie")) applyHealth(p);
        p.sendMessage(color(getConfig().getString("messages.prefix", "")
                + message("bought").replace("{perk}", strip(perk.name)).replace("{level}", String.valueOf(lvl + 1))));
        p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1.2f);
    }

    // ================= GUI edytora =================

    private void openEditor(Player p) {
        Inventory inv = Bukkit.createInventory(null, 54, Component.text("Szaman - edytor ukladu"));
        Session s = new Session(true);
        sessions.put(inv, s);
        renderEditor(inv, s);
        p.openInventory(inv);
    }

    private void renderEditor(Inventory inv, Session s) {
        inv.clear();
        for (Map.Entry<Integer, ItemStack> en : decor.entrySet()) {
            int slot = en.getKey();
            if (slot >= 0 && slot < GUI_SLOTS) inv.setItem(slot, en.getValue().clone());
        }
        for (Perk perk : perks.values()) {
            Integer slot = perkSlots.get(perk.id);
            if (slot != null && slot >= 0 && slot < GUI_SLOTS) inv.setItem(slot, perkItem(perk, 0));
        }
        int i = 0;
        for (Perk perk : perks.values()) {
            if (i >= 8) break;
            inv.setItem(45 + i, paletteItem(perk, perk.id.equals(s.selected)));
            i++;
        }
        ItemStack reset = new ItemStack(Material.TNT);
        ItemMeta m = reset.getItemMeta();
        m.displayName(line("&c&lPrzywróć domyślny układ"));
        m.lore(List.of(line("&7Shift + klik"), line("&7Usuwa Twój układ i ustawia domyślny.")));
        reset.setItemMeta(m);
        inv.setItem(53, reset);
    }

    private ItemStack paletteItem(Perk perk, boolean selected) {
        ItemStack base = perkIcons.get(perk.id);
        ItemStack it = isAir(base) ? new ItemStack(Material.PAPER) : base.clone();
        it.setAmount(1);
        ItemMeta m = it.getItemMeta();
        if (m == null) return it;
        m.displayName(line(perk.name));
        Integer slot = perkSlots.get(perk.id);
        List<Component> lore = new ArrayList<>();
        lore.add(line("&7ID: &f" + perk.id));
        lore.add(line("&7Slot w GUI: &f" + (slot == null ? "brak" : String.valueOf(slot))));
        lore.add(Component.empty());
        lore.add(line("&eKliknij, aby wybrać ten perk,"));
        lore.add(line("&eponiżej kliknij slot w układzie."));
        lore.add(line("&7Trzymaj item na kursorze, aby"));
        lore.add(line("&7zmienić ikonę perka."));
        if (selected) {
            lore.add(Component.empty());
            lore.add(line("&a&lWYBRANY"));
        }
        m.lore(lore);
        it.setItemMeta(m);
        return it;
    }

    private void editorClick(Player p, Inventory top, Session s, InventoryClickEvent e) {
        int slot = e.getSlot();

        if (slot >= GUI_SLOTS) {
            if (slot == 53) {
                if (e.isShiftClick()) {
                    defaultLayout();
                    s.selected = null;
                    renderEditor(top, s);
                    send(p, "&aPrzywrócono domyślny układ.");
                } else {
                    send(p, "&7Przytrzymaj Shift, aby przywrócić domyślny układ.");
                }
                return;
            }
            int idx = slot - 45;
            List<Perk> list = new ArrayList<>(perks.values());
            if (idx >= 0 && idx < list.size() && idx < 8) {
                s.selected = list.get(idx).id;
                renderEditor(top, s);
                send(p, "&eWybrano perk &f" + strip(list.get(idx).name)
                        + "&e. Kliknij slot w układzie (z itemem na kursorze, jeśli chcesz zmienić ikonę).");
            }
            return;
        }

        ItemStack cur = e.getCursor();
        Perk atSlot = perkAtSlot(slot);

        if (s.selected != null) {
            Perk sel = perks.get(s.selected);
            if (sel != null) {
                if (atSlot != null && !atSlot.id.equals(sel.id)) perkSlots.remove(atSlot.id);
                perkSlots.put(sel.id, slot);
                decor.remove(slot);
                if (!isAir(cur)) {
                    ItemStack ic = cur.clone();
                    ic.setAmount(1);
                    perkIcons.put(sel.id, ic);
                }
                send(p, "&aUstawiono &f" + strip(sel.name) + "&a na slocie &f" + slot + "&a.");
            }
            s.selected = null;
            renderEditor(top, s);
            return;
        }

        if (e.isRightClick()) {
            if (atSlot != null) perkSlots.remove(atSlot.id);
            decor.remove(slot);
            renderEditor(top, s);
            return;
        }

        if (!isAir(cur)) {
            ItemStack d = cur.clone();
            d.setAmount(1);
            ItemMeta m = d.getItemMeta();
            if (m != null && !m.hasDisplayName()) {
                m.displayName(Component.text(" "));
                d.setItemMeta(m);
            }
            if (atSlot != null) perkSlots.remove(atSlot.id);
            decor.put(slot, d);
            renderEditor(top, s);
            return;
        }

        if (atSlot != null) {
            s.selected = atSlot.id;
            renderEditor(top, s);
            send(p, "&eWybrano perk &f" + strip(atSlot.name) + "&e - kliknij nowy slot, aby go przenieść.");
        }
    }

    // ================= eventy GUI =================

    @EventHandler
    public void onGuiClick(InventoryClickEvent e) {
        if (sessions.isEmpty()) return;
        Inventory top = e.getView().getTopInventory();
        Session s = sessions.get(top);
        if (s == null) return;
        if (!(e.getWhoClicked() instanceof Player p)) return;

        if (e.getAction() == InventoryAction.COLLECT_TO_CURSOR) {
            e.setCancelled(true);
            return;
        }
        Inventory clicked = e.getClickedInventory();
        if (clicked == null) {
            e.setCancelled(true);
            return;
        }
        if (clicked != top) {
            if (e.isShiftClick()) e.setCancelled(true);
            return;
        }

        e.setCancelled(true);
        if (s.editor) {
            if (!p.hasPermission(ADMIN)) return;
            editorClick(p, top, s, e);
            return;
        }

        Perk perk = perkAtSlot(e.getSlot());
        if (perk == null) return;
        if (e.isRightClick()) {
            tryBuy(p, perk);
            renderMain(top, p);
        } else {
            p.sendActionBar(color(message("hint")));
        }
    }

    @EventHandler
    public void onGuiDrag(InventoryDragEvent e) {
        if (sessions.isEmpty()) return;
        Inventory top = e.getView().getTopInventory();
        if (!sessions.containsKey(top)) return;
        for (int raw : e.getRawSlots()) {
            if (raw < top.getSize()) {
                e.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler
    public void onGuiClose(InventoryCloseEvent e) {
        if (sessions.isEmpty()) return;
        Session s = sessions.remove(e.getInventory());
        if (s != null && s.editor) saveLayout();
    }

    // ================= efekty perkow =================

    private Player resolveAttacker(Entity d) {
        if (d instanceof Player pl) return pl;
        if (d instanceof Projectile proj && proj.getShooter() instanceof Player sh) return sh;
        return null;
    }

    /** PERK SILY: dodatkowe obrazenia w walce wrecz. Uwiezieni gracze nie moga bic. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent e) {
        Player attacker = resolveAttacker(e.getDamager());
        if (attacker == null) return;

        if (!frozen.isEmpty() && getConfig().getBoolean("imprison-block-attack", true)) {
            Long fr = frozen.get(attacker.getUniqueId());
            if (fr != null && fr > System.currentTimeMillis()) {
                e.setCancelled(true);
                attacker.sendActionBar(color(getConfig().getString("messages.imprisoned-cant-hit",
                        "&cJesteś uwięziony, nie możesz bić!")));
                return;
            }
        }

        if (!(e.getDamager() instanceof Player)) return;
        if (!(e.getEntity() instanceof Player)) return;
        if (e.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK) return;
        Perk sila = perks.get("sila");
        if (sila == null || sila.comingSoon) return;
        int lvl = level(attacker.getUniqueId(), "sila");
        if (lvl <= 0) return;
        double bonus = sila.value(lvl) * sila.multiplier;
        e.setDamage(e.getDamage() + bonus);
        if (debugOn.contains(attacker.getUniqueId())) {
            dbg(attacker, "sila poz. " + lvl + ": +" + bonus + " obrazen (razem " + e.getDamage() + ")");
        }
    }

    /** WAMPIRYZM i UWIEZIENIE: po faktycznym trafieniu gracza. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (!(e.getEntity() instanceof Player victim)) return;
        Player attacker = resolveAttacker(e.getDamager());
        if (attacker == null || attacker.equals(victim)) return;
        boolean debugging = debugOn.contains(attacker.getUniqueId());

        Perk vamp = perks.get("wampiryzm");
        if (vamp != null && !vamp.comingSoon) {
            int l = level(attacker.getUniqueId(), "wampiryzm");
            if (l > 0) {
                boolean proc = roll(vamp.chance);
                if (debugging) {
                    dbg(attacker, "wampiryzm poz. " + l + ": szansa " + vamp.chance + "% -> " + (proc ? "WYPADLO" : "nie wypadlo"));
                }
                if (proc) {
                    double heal = vamp.value(l) * vamp.multiplier;
                    AttributeInstance a = attacker.getAttribute(Attribute.MAX_HEALTH);
                    double max = a == null ? 20.0 : a.getValue();
                    attacker.setHealth(Math.min(max, attacker.getHealth() + heal));
                    attacker.getWorld().spawnParticle(Particle.HEART, attacker.getLocation().add(0, 2, 0), 4, 0.3, 0.2, 0.3, 0);
                    String raw = message("vampirism");
                    if (!raw.isEmpty()) attacker.sendActionBar(color(raw.replace("{hp}", String.format(Locale.US, "%.1f", heal))));
                }
            }
        }

        Perk jail = perks.get("uwiezienie");
        if (jail != null && !jail.comingSoon) {
            int l = level(attacker.getUniqueId(), "uwiezienie");
            if (l > 0) {
                long now = System.currentTimeMillis();
                Long fr = frozen.get(victim.getUniqueId());
                Long im = immune.get(victim.getUniqueId());
                boolean busy = (fr != null && fr > now) || (im != null && im > now);
                if (victim.hasPermission("szaman.immune")) {
                    if (debugging) dbg(attacker, "uwiezienie: cel ma permisje szaman.immune");
                } else if (busy) {
                    if (debugging) dbg(attacker, "uwiezienie: cel jest juz uwieziony albo chwilowo odporny");
                } else {
                    boolean proc = roll(jail.chance);
                    if (debugging) {
                        dbg(attacker, "uwiezienie poz. " + l + ": szansa " + jail.chance + "% -> " + (proc ? "WYPADLO" : "nie wypadlo"));
                    }
                    if (proc) {
                        double secs = jail.value(l) * jail.multiplier;
                        long until = now + (long) (secs * 1000);
                        frozen.put(victim.getUniqueId(), until);
                        immune.put(victim.getUniqueId(), until + immunityMs);
                        victim.getWorld().spawnParticle(Particle.SNOWFLAKE, victim.getLocation().add(0, 1, 0), 30, 0.4, 0.8, 0.4, 0.02);
                        victim.getWorld().playSound(victim.getLocation(), Sound.BLOCK_GLASS_BREAK, 0.8f, 0.8f);
                        String ts = String.format(Locale.US, "%.1f", secs);
                        String ma = message("imprisoned-attacker");
                        String mv = message("imprisoned-victim");
                        if (!ma.isEmpty()) attacker.sendActionBar(color(ma.replace("{player}", victim.getName()).replace("{time}", ts)));
                        if (!mv.isEmpty()) victim.sendActionBar(color(mv.replace("{time}", ts)));
                    }
                }
            }
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        if (frozen.isEmpty() || e instanceof PlayerTeleportEvent) return;
        UUID id = e.getPlayer().getUniqueId();
        Long until = frozen.get(id);
        if (until == null) return;
        if (until <= System.currentTimeMillis()) {
            frozen.remove(id);
            return;
        }
        Location from = e.getFrom();
        Location to = e.getTo();
        if (to == null) return;
        if (from.getX() != to.getX() || from.getY() != to.getY() || from.getZ() != to.getZ()) {
            e.setTo(new Location(from.getWorld(), from.getX(), from.getY(), from.getZ(), to.getYaw(), to.getPitch()));
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent e) {
        if (frozen.isEmpty()) return;
        Long until = frozen.get(e.getPlayer().getUniqueId());
        if (until == null || until <= System.currentTimeMillis()) return;
        PlayerTeleportEvent.TeleportCause c = e.getCause();
        if (c == PlayerTeleportEvent.TeleportCause.ENDER_PEARL || c == PlayerTeleportEvent.TeleportCause.CHORUS_FRUIT) {
            e.setCancelled(true);
        }
    }

    private int extraAmount(int amount, double pct) {
        double d = amount * pct / 100.0;
        int extra = (int) Math.floor(d);
        if (ThreadLocalRandom.current().nextDouble() < d - extra) extra++;
        return extra;
    }

    /** Zwraca bonus w % dla gracza i bloku (0 = perk nie dziala). */
    private double dropPercent(Player p, Material type) {
        Perk perk = perks.get("drop");
        if (perk == null || perk.comingSoon) return 0;
        int lvl = level(p.getUniqueId(), "drop");
        if (lvl <= 0) return 0;
        if (!dropAll && !dropBlocks.contains(type)) return 0;
        return perk.value(lvl) * perk.multiplier;
    }

    /** PERK DROPU: dodatkowy drop przy kopaniu "generatorow" (zwykle dropy z bloku). */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDrops(BlockDropItemEvent e) {
        double pct = dropPercent(e.getPlayer(), e.getBlockState().getType());
        if (pct <= 0) return;

        Location where = e.getBlock().getLocation().add(0.5, 0.5, 0.5);
        for (Item item : new ArrayList<>(e.getItems())) {
            ItemStack st = item.getItemStack();
            int extra = extraAmount(st.getAmount(), pct);
            if (extra <= 0) continue;

            int max = st.getMaxStackSize();
            int total = st.getAmount() + extra;
            st.setAmount(Math.min(total, max));
            item.setItemStack(st);
            int left = total - st.getAmount();
            while (left > 0) {
                ItemStack more = st.clone();
                more.setAmount(Math.min(left, max));
                where.getWorld().dropItemNaturally(where, more);
                left -= more.getAmount();
            }
        }
    }

    /** Gdy inny plugin (np. generatory) wylaczyl dropy bloku, bonus trafia prosto do gracza. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreakNoDrops(BlockBreakEvent e) {
        if (e.isDropItems()) return;
        Player p = e.getPlayer();
        Block b = e.getBlock();
        double pct = dropPercent(p, b.getType());
        if (pct <= 0) return;

        for (ItemStack base : b.getDrops(p.getInventory().getItemInMainHand(), p)) {
            int extra = extraAmount(base.getAmount(), pct);
            if (extra <= 0) continue;
            ItemStack give = base.clone();
            give.setAmount(extra);
            for (ItemStack left : p.getInventory().addItem(give).values()) {
                p.getWorld().dropItemNaturally(p.getLocation(), left);
            }
        }
    }

    // ================= PERK ZYCIA =================

    private void removeHealthModifier(AttributeInstance a) {
        for (AttributeModifier m : new ArrayList<>(a.getModifiers())) {
            if (healthKey.equals(m.getKey())) a.removeModifier(m);
        }
    }

    private void applyHealth(Player p) {
        AttributeInstance a = p.getAttribute(Attribute.MAX_HEALTH);
        if (a == null) return;
        removeHealthModifier(a);
        Perk perk = perks.get("zycie");
        if (perk == null || perk.comingSoon) return;
        int lvl = level(p.getUniqueId(), "zycie");
        double extra = perk.value(lvl) * perk.multiplier;
        if (lvl > 0 && extra > 0) {
            a.addModifier(new AttributeModifier(healthKey, extra, AttributeModifier.Operation.ADD_NUMBER));
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        applyHealth(e.getPlayer());
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent e) {
        Player p = e.getPlayer();
        Bukkit.getScheduler().runTask(this, () -> {
            if (p.isOnline()) applyHealth(p);
        });
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        frozen.remove(id);
        immune.remove(id);
        debugOn.remove(id);
    }

    // ================= komendy =================

    private void help(CommandSender s) {
        send(s, "&eKomendy:");
        s.sendMessage(color("&b/szaman &7- otwiera GUI z perkami"));
        s.sendMessage(color("&b/szaman edytor &7- edytor ukladu GUI"));
        s.sendMessage(color("&b/szaman ustawodlamek &7- item w rece = odlamek (waluta)"));
        s.sendMessage(color("&b/szaman koszt <perk> <poziom> <ilosc>"));
        s.sendMessage(color("&b/szaman wartosc <perk> <poziom> <wartosc>"));
        s.sendMessage(color("&b/szaman szansa <perk> <procent>"));
        s.sendMessage(color("&b/szaman koszty <perk> <koszt_lvl1> <o_ile_rosnie> &7- np. sila 100 50 = 100,150,200,250"));
        s.sendMessage(color("&b/szaman generator dodaj|usun [BLOK] &7- bloki, ktore liczy perk dropu (patrz na blok)"));
        s.sendMessage(color("&b/szaman generator lista|wszystkie"));
        s.sendMessage(color("&b/szaman debug &7- pokazuje co robia perki podczas bicia"));
        s.sendMessage(color("&b/szaman reset <gracz> &7- kasuje perki jednego gracza"));
        s.sendMessage(color("&b/szaman reset wszyscy &7- kasuje perki WSZYSTKICH (z potwierdzeniem)"));
        s.sendMessage(color("&b/szaman poziom <gracz> <perk> <poziom> &7- ustaw poziom gracza"));
        s.sendMessage(color("&b/szaman reload"));
        s.sendMessage(color("&7Perki: &f" + String.join(", ", perks.keySet())));
    }

    private Perk perkArg(CommandSender s, String[] a, int idx) {
        if (a.length <= idx) {
            send(s, "&cPodaj perk: " + String.join(", ", perks.keySet()));
            return null;
        }
        Perk p = perks.get(a[idx].toLowerCase(Locale.ROOT));
        if (p == null) send(s, "&cNie ma takiego perka. Dostepne: " + String.join(", ", perks.keySet()));
        return p;
    }

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        if (a.length == 0) {
            if (!(s instanceof Player pl)) {
                send(s, "&cTylko gracz moze otworzyc GUI.");
                return true;
            }
            openMain(pl);
            return true;
        }
        if (!s.hasPermission(ADMIN)) {
            send(s, "&cBrak uprawnien.");
            return true;
        }

        switch (a[0].toLowerCase(Locale.ROOT)) {
            case "edytor" -> {
                if (!(s instanceof Player p)) {
                    send(s, "&cTylko gracz.");
                    return true;
                }
                openEditor(p);
                send(s, "&eWybierz perk z dolnego paska, potem kliknij slot. Z itemem na kursorze zmienisz ikonę perka "
                        + "albo ustawisz dekorację. PPM na slocie czyści go. Zapis po zamknięciu okna.");
            }
            case "ustawodlamek" -> {
                if (!(s instanceof Player p)) {
                    send(s, "&cTylko gracz.");
                    return true;
                }
                ItemStack held = p.getInventory().getItemInMainHand();
                if (isAir(held)) {
                    send(s, "&cWeź w rękę item, który ma być odłamkiem.");
                    return true;
                }
                currency = held.clone();
                currency.setAmount(1);
                saveLayout();
                send(s, "&aOdłamek ustawiony na item z ręki.");
            }
            case "koszt" -> {
                Perk perk = perkArg(s, a, 1);
                if (perk == null) return true;
                if (a.length < 4) {
                    send(s, "&cUzycie: /szaman koszt <perk> <poziom> <ilosc>");
                    return true;
                }
                try {
                    int lvl = Integer.parseInt(a[2]);
                    int cost = Integer.parseInt(a[3]);
                    if (lvl < 1 || lvl > perk.maxLevel || cost < 1) {
                        send(s, "&cPoziom 1-" + perk.maxLevel + ", koszt co najmniej 1.");
                        return true;
                    }
                    perk.costs.set(lvl - 1, cost);
                    savePerks();
                    send(s, "&aKoszt poziomu " + lvl + " perka " + strip(perk.name) + ": " + cost + "x.");
                } catch (NumberFormatException ex) {
                    send(s, "&cPoziom i ilosc musza byc liczbami.");
                }
            }
            case "wartosc" -> {
                Perk perk = perkArg(s, a, 1);
                if (perk == null) return true;
                if (a.length < 4) {
                    send(s, "&cUzycie: /szaman wartosc <perk> <poziom> <wartosc>");
                    return true;
                }
                try {
                    int lvl = Integer.parseInt(a[2]);
                    double v = Double.parseDouble(a[3].replace(',', '.'));
                    if (lvl < 1 || lvl > perk.maxLevel || v < 0) {
                        send(s, "&cPoziom 1-" + perk.maxLevel + ", wartosc nieujemna.");
                        return true;
                    }
                    perk.values.set(lvl - 1, v);
                    savePerks();
                    for (Player online : Bukkit.getOnlinePlayers()) {
                        if (perk.id.equals("zycie")) applyHealth(online);
                    }
                    send(s, "&aWartosc poziomu " + lvl + " perka " + strip(perk.name) + ": " + perk.fmt(v) + ".");
                } catch (NumberFormatException ex) {
                    send(s, "&cPoziom i wartosc musza byc liczbami.");
                }
            }
            case "szansa" -> {
                Perk perk = perkArg(s, a, 1);
                if (perk == null) return true;
                if (a.length < 3) {
                    send(s, "&cUzycie: /szaman szansa <perk> <procent>");
                    return true;
                }
                try {
                    double v = Double.parseDouble(a[2].replace(',', '.'));
                    perk.chance = Math.max(0, Math.min(100, v));
                    savePerks();
                    send(s, "&aSzansa perka " + strip(perk.name) + ": " + perk.chance + "%.");
                } catch (NumberFormatException ex) {
                    send(s, "&cProcent musi byc liczba.");
                }
            }
            case "koszty" -> {
                Perk perk = perkArg(s, a, 1);
                if (perk == null) return true;
                if (a.length < 4) {
                    send(s, "&cUzycie: /szaman koszty <perk> <koszt_poziomu_1> <o_ile_rosnie>");
                    return true;
                }
                try {
                    int start = Integer.parseInt(a[2]);
                    int step = Integer.parseInt(a[3]);
                    if (start < 1 || step < 0) {
                        send(s, "&cKoszt startowy co najmniej 1, wzrost nieujemny.");
                        return true;
                    }
                    for (int i = 0; i < perk.costs.size(); i++) perk.costs.set(i, start + step * i);
                    savePerks();
                    send(s, "&aKoszty perka " + strip(perk.name) + ": " + perk.costs);
                } catch (NumberFormatException ex) {
                    send(s, "&cLiczby, nie tekst.");
                }
            }
            case "generator" -> {
                String sub = a.length > 1 ? a[1].toLowerCase(Locale.ROOT) : "lista";
                switch (sub) {
                    case "dodaj", "usun" -> {
                        Material m = null;
                        if (a.length > 2) {
                            m = Material.matchMaterial(a[2]);
                        } else if (s instanceof Player p) {
                            RayTraceResult r = p.rayTraceBlocks(6);
                            if (r != null && r.getHitBlock() != null) m = r.getHitBlock().getType();
                        }
                        if (m == null || !m.isBlock()) {
                            send(s, "&cPatrz na blok (do 6 kratek) albo podaj nazwe: /szaman generator dodaj COBBLESTONE");
                            return true;
                        }
                        if (sub.equals("dodaj")) dropBlocks.add(m);
                        else dropBlocks.remove(m);
                        saveDropBlocks();
                        send(s, "&a" + (sub.equals("dodaj") ? "Dodano" : "Usunieto") + " blok " + m.name() + " (perk dropu).");
                    }
                    case "wszystkie" -> {
                        dropAll = !dropAll;
                        saveDropBlocks();
                        send(s, "&aPerk dropu na wszystkich blokach: " + (dropAll ? "TAK" : "NIE"));
                    }
                    default -> {
                        send(s, "&eBloki perka dropu" + (dropAll ? " (WSZYSTKIE)" : "") + ":");
                        List<String> mats = new ArrayList<>();
                        for (Material m : dropBlocks) mats.add(m.name());
                        Collections.sort(mats);
                        s.sendMessage(color("&7" + String.join(", ", mats)));
                    }
                }
            }
            case "debug" -> {
                if (!(s instanceof Player p)) {
                    send(s, "&cTylko gracz.");
                    return true;
                }
                if (debugOn.remove(p.getUniqueId())) {
                    send(s, "&7Debug perkow wylaczony.");
                } else {
                    debugOn.add(p.getUniqueId());
                    send(s, "&aDebug perkow wlaczony - podczas bicia graczy zobaczysz, co robia perki.");
                }
            }
            case "reset" -> {
                if (a.length < 2) {
                    send(s, "&cUzycie: /szaman reset <gracz>  albo  /szaman reset wszyscy");
                    return true;
                }
                if (a[1].equalsIgnoreCase("wszyscy")) {
                    String key = s.getName();
                    Long asked = resetPending.get(key);
                    boolean confirm = a.length >= 3 && a[2].equalsIgnoreCase("potwierdz");
                    if (!confirm || asked == null || System.currentTimeMillis() - asked > 30_000L) {
                        resetPending.put(key, System.currentTimeMillis());
                        send(s, "&c&lUWAGA! &cTo skasuje perki WSZYSTKICH graczy, bez zwrotu odlamkow. "
                                + "Aby potwierdzic, wpisz w ciagu 30 s: &f/szaman reset wszyscy potwierdz");
                        return true;
                    }
                    resetPending.remove(key);
                    int count = levels.size();
                    closeAllGuis();
                    levels.clear();
                    frozen.clear();
                    immune.clear();
                    saveData(true);
                    for (Player online : Bukkit.getOnlinePlayers()) {
                        applyHealth(online);
                        send(online, "&cTwoje perki zostaly zresetowane. Zaczynasz od nowa!");
                    }
                    send(s, "&aZresetowano perki wszystkich graczy (zapisanych: " + count + ").");
                } else {
                    Player online = Bukkit.getPlayerExact(a[1]);
                    UUID id = online != null ? online.getUniqueId() : null;
                    if (id == null) {
                        OfflinePlayer off = Bukkit.getOfflinePlayerIfCached(a[1]);
                        if (off != null) id = off.getUniqueId();
                    }
                    if (id == null) {
                        send(s, "&cNie znam takiego gracza.");
                        return true;
                    }
                    levels.remove(id);
                    dataDirty = true;
                    frozen.remove(id);
                    immune.remove(id);
                    if (online != null) {
                        if (sessions.containsKey(online.getOpenInventory().getTopInventory())) online.closeInventory();
                        applyHealth(online);
                        send(online, "&cTwoje perki zostaly zresetowane.");
                    }
                    send(s, "&aZresetowano perki gracza " + a[1] + ".");
                }
            }
            case "poziom" -> {
                if (a.length < 4) {
                    send(s, "&cUzycie: /szaman poziom <gracz> <perk> <poziom>");
                    return true;
                }
                Player target = Bukkit.getPlayerExact(a[1]);
                if (target == null) {
                    send(s, "&cGracz nie jest online.");
                    return true;
                }
                Perk perk = perkArg(s, a, 2);
                if (perk == null) return true;
                try {
                    int lvl = Integer.parseInt(a[3]);
                    if (lvl < 0 || lvl > perk.maxLevel) {
                        send(s, "&cPoziom 0-" + perk.maxLevel + ".");
                        return true;
                    }
                    setLevel(target.getUniqueId(), perk.id, lvl);
                    applyHealth(target);
                    send(s, "&a" + target.getName() + ": " + strip(perk.name) + " -> poziom " + lvl + ".");
                } catch (NumberFormatException ex) {
                    send(s, "&cPoziom musi byc liczba.");
                }
            }
            case "reload" -> {
                closeAllGuis();
                reloadConfig();
                loadSettings();
                loadPerks();
                loadLayout();
                for (Player online : Bukkit.getOnlinePlayers()) applyHealth(online);
                send(s, "&aPrzeladowano config.yml, perks.yml i layout.yml.");
            }
            default -> help(s);
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String alias, String[] a) {
        if (!s.hasPermission(ADMIN)) return List.of();
        List<String> out = new ArrayList<>();
        if (a.length == 1) {
            for (String x : List.of("edytor", "ustawodlamek", "koszt", "koszty", "wartosc", "szansa", "generator", "debug", "reset", "poziom", "reload")) {
                if (x.startsWith(a[0].toLowerCase(Locale.ROOT))) out.add(x);
            }
        } else if (a.length == 2 && List.of("koszt", "koszty", "wartosc", "szansa").contains(a[0].toLowerCase(Locale.ROOT))) {
            for (String id : perks.keySet()) {
                if (id.startsWith(a[1].toLowerCase(Locale.ROOT))) out.add(id);
            }
        } else if (a.length == 2 && a[0].equalsIgnoreCase("poziom")) {
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.getName().toLowerCase(Locale.ROOT).startsWith(a[1].toLowerCase(Locale.ROOT))) out.add(p.getName());
            }
        } else if (a.length == 2 && a[0].equalsIgnoreCase("reset")) {
            if ("wszyscy".startsWith(a[1].toLowerCase(Locale.ROOT))) out.add("wszyscy");
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.getName().toLowerCase(Locale.ROOT).startsWith(a[1].toLowerCase(Locale.ROOT))) out.add(p.getName());
            }
        } else if (a.length == 3 && a[0].equalsIgnoreCase("reset") && a[1].equalsIgnoreCase("wszyscy")) {
            out.add("potwierdz");
        } else if (a.length == 2 && a[0].equalsIgnoreCase("generator")) {
            for (String x : List.of("dodaj", "usun", "lista", "wszystkie")) {
                if (x.startsWith(a[1].toLowerCase(Locale.ROOT))) out.add(x);
            }
        } else if (a.length == 3 && a[0].equalsIgnoreCase("poziom")) {
            for (String id : perks.keySet()) {
                if (id.startsWith(a[2].toLowerCase(Locale.ROOT))) out.add(id);
            }
        }
        return out;
    }
}
