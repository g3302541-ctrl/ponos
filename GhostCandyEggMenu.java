package net.ghostcandy.eggmenu;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.UnsafeValues;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;

/**
 * GhostCandyEggMenu 3.0.0 (Paper 1.21.4, Java 21).
 *
 * /egg opens a clean 54-slot menu with four big eggs, a big virtual golden pickaxe
 * (or a big barrier when the player has none) and a guide book in the bottom-right corner.
 * Eggs are real inventory items. The pickaxe is a virtual counter: one pickaxe opens one egg.
 * Hatching is animated inside the menu. Each egg holds two pets (50/50), granted through EcoPets.
 */
public final class GhostCandyEggMenu extends JavaPlugin implements Listener {
    private static final String[] TIERS = {"common", "rare", "mythic", "legendary"};
    private static final Map<String, Integer> EGG_SLOTS = Map.of(
            "common", 19, "rare", 21, "mythic", 23, "legendary", 25);
    private static final int MENU_SIZE = 54;
    private static final int KEY_SLOT = 40;
    private static final int GUIDE_SLOT = 53;
    // The pet icon (and the egg in the simple fallback animation) stands on the pedestal of the background.
    private static final int ANIM_SLOT = 31;
    private static final char MENU_BG_CHAR = '\uE300';
    /** Slots around each big egg / the pickaxe: invisible items with the same tooltip and click, so the whole picture is clickable. */
    private static final Map<Integer, String> ZONE_SLOTS = buildZones();

    private static Map<Integer, String> buildZones() {
        Map<Integer, String> zones = new HashMap<>();
        int[][] cols = {{0, 1}, {2, 3}, {4, 5, 6}, {7, 8}};
        for (int i = 0; i < TIERS.length; i++) {
            for (int row = 1; row <= 3; row++) {
                for (int col : cols[i]) zones.put(row * 9 + col, TIERS[i]);
            }
        }
        for (int row = 4; row <= 5; row++) {
            for (int col = 3; col <= 5; col++) zones.put(row * 9 + col, "pickaxe");
        }
        zones.remove(GUIDE_SLOT);
        return zones;
    }
    private static final String BUILD = "2026-12-08 dup1";

    // First glyph of each tier in the resource pack font (assets/minecraft/font/default.json).
    // Every tier has FRAME_COUNT glyphs: base+0 ... base+19.
    private static final Map<String, Integer> FRAME_BASE = Map.of(
            "common", 0xE200, "rare", 0xE220, "mythic", 0xE240, "legendary", 0xE260);
    private static final int FRAME_COUNT = 20;
    private static final int FLASH_FRAME = 14;
    private static final int REVEAL_FRAME = 18;

    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();

    private final Set<UUID> opening = new HashSet<>();
    private final Set<UUID> duplicateRolls = new HashSet<>();
    private final Map<UUID, BukkitTask> hatchTasks = new HashMap<>();

    private NamespacedKey eggTierKey;
    private NamespacedKey oldEggTierKey;
    private NamespacedKey oldPickaxeKey;
    private File dataFile;
    private YamlConfiguration data;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        eggTierKey = new NamespacedKey(this, "egg_tier");
        oldEggTierKey = NamespacedKey.fromString("ghostcandyeggs:egg_tier");
        oldPickaxeKey = NamespacedKey.fromString("ghostcandyeggs:egg_pickaxe");
        loadData();
        importOldPluginData();
        installMissingEcoPetsDefinitions();
        Bukkit.getPluginManager().registerEvents(this, this);
        if (getCommand("egg") != null) getCommand("egg").setExecutor(this::handleCommand);
        getLogger().info("GhostCandyEggMenu " + getDescription().getVersion() + " enabled.");
        if (Bukkit.getPluginManager().getPlugin("GhostCandyEggs") != null) {
            getLogger().severe("Старый плагин GhostCandyEggs всё ещё установлен! Удалите его jar из plugins/, иначе команда /egg может открывать старое меню.");
        }
    }

    @Override
    public void onDisable() {
        for (BukkitTask task : hatchTasks.values()) task.cancel();
        hatchTasks.clear();
        opening.clear();
        saveData();
    }

    // ------------------------------------------------------------------ commands

    private boolean handleCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0 || args[0].equalsIgnoreCase("open")) {
            if (!(sender instanceof Player player)) {
                send(sender, "player-only");
                return true;
            }
            if (!player.hasPermission("ghostcandyeggs.use")) {
                send(sender, "no-permission");
                return true;
            }
            openMainMenu(player);
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);

        if (sub.equals("version")) {
            send(sender, "version", "%version%", getDescription().getVersion() + " (сборка " + BUILD + ")");
            if (Bukkit.getPluginManager().getPlugin("GhostCandyEggs") != null) send(sender, "old-plugin-warning");
            return true;
        }

        if (sub.equals("status") && sender instanceof Player player) {
            send(player, "status-eggs",
                    "%common%", String.valueOf(countEggs(player, "common")),
                    "%rare%", String.valueOf(countEggs(player, "rare")),
                    "%mythic%", String.valueOf(countEggs(player, "mythic")),
                    "%legendary%", String.valueOf(countEggs(player, "legendary")),
                    "%keys%", String.valueOf(getKeys(player.getUniqueId())));
            List<String> missing = new ArrayList<>();
            for (String tier : TIERS) {
                for (String petId : rewardsFor(tier)) {
                    if (findPetFile(petId) == null) missing.add(petId);
                }
            }
            send(player, "status-pets",
                    "%ecopets%", String.valueOf(Bukkit.getPluginManager().isPluginEnabled("EcoPets")),
                    "%missing%", missing.isEmpty() ? "нет" : String.join(", ", missing));
            return true;
        }

        if (sub.equals("give")) {
            if (!sender.hasPermission("ghostcandyeggs.admin")) {
                send(sender, "no-permission");
                return true;
            }
            if (args.length < 3) {
                send(sender, "usage");
                return true;
            }
            Player target = Bukkit.getPlayerExact(args[1]);
            if (target == null) {
                send(sender, "player-not-found");
                return true;
            }
            String type = normalizeType(args[2]);
            if (type == null) {
                send(sender, "invalid-type");
                return true;
            }
            int amount = parseAmount(args, 3, 1);
            if (amount < 1 || amount > 64) {
                send(sender, "invalid-amount");
                return true;
            }
            if (type.equals("pickaxe")) {
                int total = addKeys(target.getUniqueId(), amount);
                target.playSound(target.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 0.65f, 1.15f);
                send(target, "pickaxe-added", "%amount%", String.valueOf(total));
                if (!sender.equals(target)) {
                    send(sender, "given-keys", "%player%", target.getName(),
                            "%amount%", String.valueOf(amount), "%total%", String.valueOf(total));
                }
            } else {
                giveItem(target, createEgg(type, amount));
                send(sender, "given-eggs", "%player%", target.getName(), "%amount%", String.valueOf(amount),
                        "%type%", getConfig().getString("tiers." + type + ".display-name", type));
            }
            return true;
        }

        if (sub.equals("take")) {
            if (!sender.hasPermission("ghostcandyeggs.admin")) {
                send(sender, "no-permission");
                return true;
            }
            if (args.length < 3 || !args[2].equalsIgnoreCase("pickaxe")) {
                send(sender, "usage");
                return true;
            }
            Player target = Bukkit.getPlayerExact(args[1]);
            if (target == null) {
                send(sender, "player-not-found");
                return true;
            }
            int amount = parseAmount(args, 3, 1);
            if (amount < 1 || amount > 64) {
                send(sender, "invalid-amount");
                return true;
            }
            int current = getKeys(target.getUniqueId());
            int remaining = Math.max(0, current - amount);
            setKeys(target.getUniqueId(), remaining);
            send(sender, "taken-keys", "%player%", target.getName(),
                    "%amount%", String.valueOf(current - remaining), "%total%", String.valueOf(remaining));
            return true;
        }

        if (sub.equals("reload")) {
            if (!sender.hasPermission("ghostcandyeggs.admin")) {
                send(sender, "no-permission");
                return true;
            }
            reloadConfig();
            send(sender, "reloaded");
            return true;
        }

        send(sender, "usage");
        return true;
    }

    private int parseAmount(String[] args, int index, int fallback) {
        if (args.length <= index) return fallback;
        try {
            return Integer.parseInt(args[index]);
        } catch (NumberFormatException exception) {
            return -1;
        }
    }

    private String normalizeType(String input) {
        String value = input.toLowerCase(Locale.ROOT);
        if (value.equals("pickaxe") || value.equals("key") || value.equals("кирка") || value.equals("ключ")) return "pickaxe";
        if (value.equals("common") || value.equals("обычное")) return "common";
        if (value.equals("rare") || value.equals("редкое")) return "rare";
        if (value.equals("mythic") || value.equals("мифическое")) return "mythic";
        if (value.equals("legendary") || value.equals("легендарное")) return "legendary";
        return null;
    }

    // ------------------------------------------------------------------ main menu

    private void openMainMenu(Player player) {
        UUID uuid = player.getUniqueId();
        if (opening.contains(uuid)) {
            send(player, "already-opening");
            return;
        }
        migrateLegacyPickaxes(player);

        MenuHolder holder = new MenuHolder(uuid, false);
        Component title = getConfig().getBoolean("menu.use-background", true)
                ? LEGACY.deserialize("&f\uF808" + MENU_BG_CHAR)
                : component(getConfig().getString("menu.title", "&8Магазин &7| &eЯйца"));
        Inventory inventory = Bukkit.createInventory(holder, MENU_SIZE, title);
        holder.inventory = inventory;

        int keys = getKeys(uuid);
        for (Map.Entry<Integer, String> zone : ZONE_SLOTS.entrySet()) {
            inventory.setItem(zone.getKey(), asHitbox(zone.getValue().equals("pickaxe")
                    ? createKeyDisplay(keys)
                    : createMenuEgg(zone.getValue(), countEggs(player, zone.getValue()))));
        }
        for (String tier : TIERS) {
            inventory.setItem(EGG_SLOTS.get(tier), createMenuEgg(tier, countEggs(player, tier)));
        }
        inventory.setItem(KEY_SLOT, createKeyDisplay(keys));
        inventory.setItem(GUIDE_SLOT, createGuide());
        player.openInventory(inventory);
    }

    /** Same tooltip as the real item, but invisible (empty item model). */
    private ItemStack asHitbox(ItemStack source) {
        ItemStack item = source.clone();
        item.setType(Material.PAPER);
        ItemMeta meta = item.getItemMeta();
        applyItemModel(meta, "ghostcandy:eggmenu_hit");
        item.setItemMeta(meta);
        return item;
    }

    private ItemStack createMenuEgg(String tier, int amount) {
        ItemStack item = new ItemStack(Material.PAPER);
        ItemMeta meta = item.getItemMeta();
        applyItemModel(meta, "ghostcandy:eggmenu_egg_" + tier);
        meta.setDisplayName(color(getConfig().getString("tiers." + tier + ".display-name", "&fЯйцо")));
        List<String> lore = new ArrayList<>();
        lore.add("&7В инвентаре: &f" + amount);
        lore.add("");
        lore.addAll(getConfig().getStringList("tiers." + tier + ".contents-lore"));
        lore.add("");
        lore.add(amount > 0 ? "&aНажмите, чтобы открыть яйцо." : "&cУ вас пока нет такого яйца.");
        lore.add("&7Нужна одна золотая кирка.");
        meta.setLore(color(lore));
        item.setItemMeta(meta);
        return item;
    }

    /** A big pickaxe when the player owns one, otherwise a big barrier. Display only, never given to anyone. */
    private ItemStack createKeyDisplay(int keys) {
        boolean has = keys > 0;
        ItemStack item = new ItemStack(has ? Material.PAPER : Material.BARRIER);
        ItemMeta meta = item.getItemMeta();
        applyItemModel(meta, has ? "ghostcandy:eggmenu_pickaxe" : "ghostcandy:eggmenu_barrier");
        meta.setDisplayName(color(has
                ? getConfig().getString("menu.key-ready-name", "&6&lЗОЛОТАЯ КИРКА")
                : getConfig().getString("menu.key-empty-name", "&c&lКИРКИ НЕТ")));
        List<String> lore = getConfig().getStringList(has ? "menu.key-lore-ready" : "menu.key-lore-empty");
        List<String> filled = new ArrayList<>();
        for (String line : lore) filled.add(line.replace("%amount%", String.valueOf(keys)));
        meta.setLore(color(filled));
        item.setItemMeta(meta);
        return item;
    }

    private ItemStack createGuide() {
        ItemStack item = new ItemStack(Material.ENCHANTED_BOOK);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(color(getConfig().getString("menu.guide-name", "&dEGG GUIDE")));
        meta.setLore(color(getConfig().getStringList("menu.guide-lore")));
        item.setItemMeta(meta);
        return item;
    }

    private void applyItemModel(ItemMeta meta, String model) {
        NamespacedKey key = NamespacedKey.fromString(model);
        if (key == null) {
            getLogger().warning("Некорректный item model: " + model);
            return;
        }
        meta.setItemModel(key);
    }

    // ------------------------------------------------------------------ clicks

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        Inventory top = event.getView().getTopInventory();
        if (!(top.getHolder() instanceof MenuHolder holder)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player)) return;
        int raw = event.getRawSlot();
        if (raw < 0 || raw >= top.getSize()) return;
        if (!holder.owner.equals(player.getUniqueId()) || holder.hatch) return;

        String zone = ZONE_SLOTS.get(raw);
        if (zone != null && !zone.equals("pickaxe")) {
            beginHatch(player, zone);
            return;
        }
        if ("pickaxe".equals(zone)) {
            send(player, "key-status", "%amount%", String.valueOf(getKeys(player.getUniqueId())));
        }
        // The guide book is information only.
    }

    @EventHandler
    public void onInventoryDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof MenuHolder) event.setCancelled(true);
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        finishHatch(event.getPlayer().getUniqueId());
    }

    // ------------------------------------------------------------------ hatching

    private void beginHatch(Player player, String tier) {
        UUID uuid = player.getUniqueId();
        if (opening.contains(uuid)) {
            send(player, "already-opening");
            return;
        }
        if (countEggs(player, tier) < 1) {
            send(player, "no-eggs");
            deny(player);
            return;
        }
        if (getKeys(uuid) < 1) {
            send(player, "need-key");
            deny(player);
            return;
        }
        if (!Bukkit.getPluginManager().isPluginEnabled("EcoPets")) {
            send(player, "ecopets-missing");
            return;
        }

        List<String> candidates = new ArrayList<>();
        for (String petId : rewardsFor(tier)) {
            if (findPetFile(petId) == null) {
                send(player, "pet-config-missing", "%pet%", petId);
                return;
            }
            candidates.add(petId);
        }
        if (candidates.isEmpty()) {
            send(player, "pet-config-missing", "%pet%", tier);
            return;
        }
        List<String> claimed = getClaimed(uuid);
        List<String> available = new ArrayList<>(candidates);
        if (getConfig().getBoolean("pets.avoid-duplicates", false)) available.removeAll(claimed);
        if (available.isEmpty()) {
            send(player, "all-pets-unlocked");
            return;
        }

        // 50/50 between the pets that are still available.
        String petId = available.get(ThreadLocalRandom.current().nextInt(available.size()));

        // Commit: take the egg and the pickaxe, then ask EcoPets. Roll everything back if EcoPets refuses.
        if (!takeOneEgg(player, tier)) {
            send(player, "no-eggs");
            return;
        }
        setKeys(uuid, getKeys(uuid) - 1);
        boolean duplicate = claimed.contains(petId);
        boolean granted = duplicate || Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "ecopets give " + player.getName() + " " + petId);
        if (!granted) {
            giveItem(player, createEgg(tier, 1));
            addKeys(uuid, 1);
            send(player, "grant-failed");
            return;
        }
        if (!claimed.contains(petId)) {
            List<String> updated = new ArrayList<>(claimed);
            updated.add(petId);
            data.set(path(uuid) + ".claimed-pets", updated);
            saveData();
        }

        if (duplicate) duplicateRolls.add(uuid); else duplicateRolls.remove(uuid);
        opening.add(uuid);
        openHatchMenu(player, tier);
        runHatchAnimation(player, tier, petId);
    }

    private void deny(Player player) {
        player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 0.55f, 1.0f);
    }

    private boolean useTitleFrames() {
        return getConfig().getBoolean("animation.use-title-frames", true);
    }

    private String frameTitle(String tier, int offset) {
        // White colour so the bitmap glyph is not tinted; -8 shift puts the glyph at the left edge of the menu.
        return "§f" + (char) (FRAME_BASE.get(tier) + offset);
    }

    private void openHatchMenu(Player player, String tier) {
        MenuHolder holder = new MenuHolder(player.getUniqueId(), true);
        Component title = useTitleFrames()
                ? LEGACY.deserialize(frameTitle(tier, 0).replace('§', '&'))
                : component(getConfig().getString("menu.opening-title", "&8Открытие яйца"));
        Inventory inventory = Bukkit.createInventory(holder, MENU_SIZE, title);
        holder.inventory = inventory;
        if (!useTitleFrames()) {
            // Simple fallback: the egg itself stands in the middle. With title frames the egg is part of the picture.
            inventory.setItem(ANIM_SLOT, createMenuEgg(tier, 0));
            ItemStack egg = inventory.getItem(ANIM_SLOT);
            ItemMeta meta = egg.getItemMeta();
            meta.setLore(null);
            egg.setItemMeta(meta);
        }
        player.playSound(player.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.75f, 0.9f);
        player.openInventory(inventory);
    }

    private void runHatchAnimation(Player player, String tier, String petId) {
        UUID uuid = player.getUniqueId();
        int interval = Math.max(1, getConfig().getInt("animation.frame-interval-ticks", 3));
        int holdSteps = Math.max(1, getConfig().getInt("animation.hold-ticks", 50) / interval);

        BukkitTask task = new BukkitRunnable() {
            private int step = 0;
            private int hold = 0;

            @Override
            public void run() {
                if (!player.isOnline()) {
                    finishHatch(uuid);
                    return;
                }
                if (step < FRAME_COUNT - 1) {
                    step++;
                    showFrame(player, tier, petId, step);
                    return;
                }
                hold++;
                if (hold >= holdSteps) {
                    boolean viewing = isViewingHatch(player);
                    finishHatch(uuid);
                    if (viewing) openMainMenu(player);
                }
            }
        }.runTaskTimer(this, interval, interval);
        hatchTasks.put(uuid, task);
    }

    private void showFrame(Player player, String tier, String petId, int frame) {
        if (isViewingHatch(player)) {
            if (useTitleFrames()) player.getOpenInventory().setTitle(frameTitle(tier, frame));
            Inventory top = player.getOpenInventory().getTopInventory();
            if (frame == REVEAL_FRAME) {
                top.setItem(ANIM_SLOT, createPetIcon(petId));
            } else if (!useTitleFrames() && frame >= FLASH_FRAME) {
                top.setItem(ANIM_SLOT, null);
            }
        }
        if (frame == FLASH_FRAME) {
            player.playSound(player.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 0.8f, 1.15f);
            player.getWorld().spawnParticle(Particle.END_ROD, player.getLocation().add(0, 1.0, 0), 20, 0.35, 0.4, 0.35, 0.03);
        } else if (frame == REVEAL_FRAME) {
            player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.9f, 1.15f);
            player.getWorld().spawnParticle(Particle.TOTEM_OF_UNDYING, player.getLocation().add(0, 1.0, 0), 24, 0.55, 0.7, 0.55, 0.08);
            if (duplicateRolls.remove(player.getUniqueId())) {
                String prefix = getConfig().getString("messages.prefix", "&dGhostCandy &8» &r");
                String text = getConfig().getString("messages.duplicate",
                        "&eПовторка! Питомец %pet%&e у вас уже есть, яйцо и кирка потрачены.");
                player.sendMessage(color(prefix + text.replace("%pet%", color(petName(petId)))));
            } else {
                send(player, "reward", "%pet%", color(petName(petId)));
            }
        } else if (frame == 6 || frame == 8 || frame == 10) {
            // a crack appears
            player.playSound(player.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.55f, 0.55f);
        } else if (frame < FLASH_FRAME) {
            player.playSound(player.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.18f, 0.8f + frame * 0.04f);
        }
    }

    private boolean isViewingHatch(Player player) {
        InventoryHolder holder = player.getOpenInventory().getTopInventory().getHolder();
        return holder instanceof MenuHolder menu && menu.hatch && menu.owner.equals(player.getUniqueId());
    }

    private void finishHatch(UUID uuid) {
        BukkitTask task = hatchTasks.remove(uuid);
        if (task != null) task.cancel();
        opening.remove(uuid);
    }

    private ItemStack createPetIcon(String petId) {
        if (getConfig().getBoolean("animation.use-pet-pictures", true) && Set.of("tiger", "skeleton", "blaze", "sea_serpent",
                "ravager", "vampire", "mancubus", "ghost_wisp").contains(petId)) {
            ItemStack picture = new ItemStack(Material.PAPER);
            ItemMeta pm = picture.getItemMeta();
            applyItemModel(pm, "ghostcandy:hatch_pet_" + petId);
            pm.setDisplayName(color(petName(petId)));
            pm.setLore(color(List.of("&7Питомец добавлен в EcoPets.", "&7Откройте &f/pets&7, чтобы выбрать его.")));
            picture.setItemMeta(pm);
            return picture;
        }
        ItemStack item = new ItemStack(Material.PLAYER_HEAD);
        String texture = petTexture(petId);
        if (texture != null) {
            ItemStack textured = applyHeadTexture(item, texture);
            if (textured != null) item = textured;
        }
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(color(petName(petId)));
        meta.setLore(color(List.of("&7Питомец добавлен в EcoPets.", "&7Откройте &f/pets&7, чтобы выбрать его.")));
        item.setItemMeta(meta);
        return item;
    }

    /** Sets a skull texture through item components. Reflection keeps this independent of API changes. */
    private ItemStack applyHeadTexture(ItemStack item, String base64) {
        try {
            Method method = UnsafeValues.class.getMethod("modifyItemStack", ItemStack.class, String.class);
            Object result = method.invoke(Bukkit.getUnsafe(), item,
                    "[profile={properties:[{name:\"textures\",value:\"" + base64 + "\"}]}]");
            if (result instanceof ItemStack stack) return stack;
        } catch (Throwable throwable) {
            getLogger().fine("Не удалось применить текстуру головы: " + throwable.getMessage());
        }
        return null;
    }

    // ------------------------------------------------------------------ eggs and pickaxes

    private ItemStack createEgg(String tier, int amount) {
        ItemStack item = new ItemStack(Material.PAPER, amount);
        ItemMeta meta = item.getItemMeta();
        applyItemModel(meta, getConfig().getString("tiers." + tier + ".item-model", "ghostcandy:pet_egg_" + tier));
        meta.setDisplayName(color(getConfig().getString("tiers." + tier + ".display-name", "&fЯйцо питомца")));
        meta.setLore(color(List.of("&7Яйцо питомца GhostCandy.", "&7Откройте через команду &f/egg&7.")));
        meta.getPersistentDataContainer().set(eggTierKey, PersistentDataType.STRING, tier);
        item.setItemMeta(meta);
        return item;
    }

    private String getEggTier(ItemStack item) {
        if (item == null || item.getType().isAir() || !item.hasItemMeta()) return null;
        ItemMeta meta = item.getItemMeta();
        String tagged = meta.getPersistentDataContainer().get(eggTierKey, PersistentDataType.STRING);
        if (isTier(tagged)) return tagged;
        if (oldEggTierKey != null) {
            String old = meta.getPersistentDataContainer().get(oldEggTierKey, PersistentDataType.STRING);
            if (isTier(old)) return old;
        }
        NamespacedKey model = meta.getItemModel();
        if (model != null && model.getNamespace().equalsIgnoreCase("ghostcandy")) {
            String path = model.getKey().toLowerCase(Locale.ROOT);
            for (String tier : TIERS) {
                if (path.equals("pet_egg_" + tier) || path.equals("shop_egg_" + tier) || path.equals("eggmenu_egg_" + tier)) {
                    return tier;
                }
            }
        }
        if (meta.hasDisplayName()) {
            String name = ChatColor.stripColor(meta.getDisplayName()).toLowerCase(Locale.ROOT);
            if (name.contains("обычное яйцо")) return "common";
            if (name.contains("редкое яйцо")) return "rare";
            if (name.contains("мифическое яйцо")) return "mythic";
            if (name.contains("легендарное яйцо")) return "legendary";
        }
        return null;
    }

    private boolean isTier(String tier) {
        if (tier == null) return false;
        for (String candidate : TIERS) if (candidate.equals(tier)) return true;
        return false;
    }

    private int countEggs(Player player, String tier) {
        int amount = 0;
        for (ItemStack item : player.getInventory().getContents()) {
            if (tier.equals(getEggTier(item))) amount += item.getAmount();
        }
        return amount;
    }

    private boolean takeOneEgg(Player player, String tier) {
        ItemStack[] contents = player.getInventory().getContents();
        for (int slot = 0; slot < contents.length; slot++) {
            ItemStack item = contents[slot];
            if (item == null || !tier.equals(getEggTier(item))) continue;
            if (item.getAmount() <= 1) {
                player.getInventory().setItem(slot, null);
            } else {
                ItemStack updated = item.clone();
                updated.setAmount(item.getAmount() - 1);
                player.getInventory().setItem(slot, updated);
            }
            return true;
        }
        return false;
    }

    private void giveItem(Player player, ItemStack item) {
        Map<Integer, ItemStack> leftovers = player.getInventory().addItem(item);
        if (!leftovers.isEmpty()) {
            leftovers.values().forEach(left -> player.getWorld().dropItemNaturally(player.getLocation(), left));
            send(player, "inventory-full");
        }
    }

    /** Old versions sometimes gave a physical pickaxe. Convert it into virtual pickaxes. */
    private void migrateLegacyPickaxes(Player player) {
        int removed = 0;
        ItemStack[] contents = player.getInventory().getContents();
        for (int slot = 0; slot < contents.length; slot++) {
            if (isLegacyPickaxe(contents[slot])) {
                removed += Math.max(1, contents[slot].getAmount());
                player.getInventory().setItem(slot, null);
            }
        }
        ItemStack[] ender = player.getEnderChest().getContents();
        for (int slot = 0; slot < ender.length; slot++) {
            if (isLegacyPickaxe(ender[slot])) {
                removed += Math.max(1, ender[slot].getAmount());
                player.getEnderChest().setItem(slot, null);
            }
        }
        if (removed > 0) {
            int total = addKeys(player.getUniqueId(), removed);
            send(player, "legacy-pickaxe-migrated", "%amount%", String.valueOf(total));
        }
    }

    private boolean isLegacyPickaxe(ItemStack item) {
        if (item == null || item.getType().isAir() || !item.hasItemMeta()) return false;
        ItemMeta meta = item.getItemMeta();
        if (oldPickaxeKey != null) {
            Byte marker = meta.getPersistentDataContainer().get(oldPickaxeKey, PersistentDataType.BYTE);
            if (marker != null && marker == (byte) 1) return true;
        }
        NamespacedKey model = meta.getItemModel();
        return model != null && model.getNamespace().equalsIgnoreCase("ghostcandy")
                && (model.getKey().equalsIgnoreCase("pet_pickaxe") || model.getKey().equalsIgnoreCase("shop_egg_pickaxe"));
    }

    // ------------------------------------------------------------------ player data

    private String path(UUID uuid) {
        return "players." + uuid;
    }

    private int getKeys(UUID uuid) {
        return Math.max(0, data.getInt(path(uuid) + ".pickaxes", 0));
    }

    private void setKeys(UUID uuid, int amount) {
        data.set(path(uuid) + ".pickaxes", Math.max(0, amount));
        saveData();
    }

    private int addKeys(UUID uuid, int amount) {
        int total = Math.min(1_000_000, getKeys(uuid) + amount);
        setKeys(uuid, total);
        return total;
    }

    private List<String> getClaimed(UUID uuid) {
        return new ArrayList<>(new LinkedHashSet<>(data.getStringList(path(uuid) + ".claimed-pets")));
    }

    private void loadData() {
        if (!getDataFolder().exists() && !getDataFolder().mkdirs()) getLogger().warning("Не удалось создать папку данных.");
        dataFile = new File(getDataFolder(), "players.yml");
        data = YamlConfiguration.loadConfiguration(dataFile);
    }

    private void saveData() {
        if (data == null || dataFile == null) return;
        try {
            data.save(dataFile);
        } catch (IOException exception) {
            getLogger().severe("Не удалось сохранить players.yml: " + exception.getMessage());
        }
    }

    /** One-time import of pickaxe counters and claimed pets from the old GhostCandyEggs plugin. */
    private void importOldPluginData() {
        if (dataFile.exists()) return;
        File oldFile = new File(getDataFolder().getParentFile(), "GhostCandyEggs/players.yml");
        if (!oldFile.isFile()) return;
        YamlConfiguration old = YamlConfiguration.loadConfiguration(oldFile);
        ConfigurationSection players = old.getConfigurationSection("players");
        if (players == null) return;
        int imported = 0;
        for (String uuid : players.getKeys(false)) {
            String base = "players." + uuid;
            int keys = old.getInt(base + ".virtual-key-charges", old.getBoolean(base + ".virtual-pickaxe", false) ? 1 : 0);
            Set<String> pets = new LinkedHashSet<>(old.getStringList(base + ".claimed-pets"));
            pets.addAll(old.getStringList(base + ".pets"));
            if (keys > 0) data.set(base + ".pickaxes", keys);
            if (!pets.isEmpty()) data.set(base + ".claimed-pets", new ArrayList<>(pets));
            imported++;
        }
        saveData();
        getLogger().info("Импортированы данные " + imported + " игроков из старого GhostCandyEggs.");
    }

    // ------------------------------------------------------------------ EcoPets

    private List<String> rewardsFor(String tier) {
        return getConfig().getStringList("pets.rewards." + tier).stream()
                .filter(id -> id.matches("[a-z0-9_]+")).toList();
    }

    private File findPetFile(String petId) {
        Plugin ecoPets = Bukkit.getPluginManager().getPlugin("EcoPets");
        if (ecoPets == null) return null;
        File folder = new File(ecoPets.getDataFolder(), "pets");
        if (!folder.isDirectory()) return null;
        try (Stream<java.nio.file.Path> paths = java.nio.file.Files.walk(folder.toPath())) {
            return paths.filter(path -> path.getFileName().toString().equalsIgnoreCase(petId + ".yml"))
                    .filter(java.nio.file.Files::isRegularFile)
                    .map(java.nio.file.Path::toFile)
                    .filter(file -> YamlConfiguration.loadConfiguration(file).contains("name"))
                    .findFirst().orElse(null);
        } catch (IOException exception) {
            getLogger().warning("Не удалось проверить конфиг EcoPets для " + petId + ": " + exception.getMessage());
            return null;
        }
    }

    private String petName(String petId) {
        File file = findPetFile(petId);
        if (file == null) return petId;
        return YamlConfiguration.loadConfiguration(file).getString("name", petId);
    }

    private String petTexture(String petId) {
        File file = findPetFile(petId);
        if (file == null) return null;
        return YamlConfiguration.loadConfiguration(file).getString("entity-texture");
    }

    /** Copies the bundled pet configs into EcoPets/pets when they are missing. Existing files are never touched. */
    private void installMissingEcoPetsDefinitions() {
        Plugin ecoPets = Bukkit.getPluginManager().getPlugin("EcoPets");
        if (ecoPets == null || !ecoPets.isEnabled()) {
            getLogger().warning("EcoPets не включён. Конфиги питомцев пока не установлены.");
            return;
        }
        File folder = new File(ecoPets.getDataFolder(), "pets");
        if (!folder.exists() && !folder.mkdirs()) {
            getLogger().severe("Не удалось создать папку EcoPets/pets.");
            return;
        }
        int installed = 0;
        for (String id : new String[]{"tiger", "skeleton", "blaze", "sea_serpent", "ravager", "vampire", "mancubus", "ghost_wisp"}) {
            if (findPetFile(id) != null) continue;
            File target = new File(folder, id + ".yml");
            if (target.exists()) continue;
            try (InputStream input = getResource("ecopets-pets/" + id + ".yml")) {
                if (input == null) continue;
                java.nio.file.Files.copy(input, target.toPath());
                installed++;
                getLogger().info("Установлен конфиг питомца EcoPets: " + id + ".yml");
            } catch (IOException exception) {
                getLogger().severe("Не удалось установить конфиг питомца " + id + ": " + exception.getMessage());
            }
        }
        if (installed > 0) {
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (Bukkit.getPluginManager().isPluginEnabled("EcoPets")) {
                    Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "ecopets reload");
                }
            }, 1L);
        }
    }

    // ------------------------------------------------------------------ text helpers

    private void send(CommandSender sender, String key, String... replacements) {
        String prefix = getConfig().getString("messages.prefix", "&dGhostCandy &8» &r");
        String message = getConfig().getString("messages." + key, "&cСообщение не найдено: " + key);
        for (int i = 0; i + 1 < replacements.length; i += 2) message = message.replace(replacements[i], replacements[i + 1]);
        sender.sendMessage(color(prefix + message));
    }

    private String color(String text) {
        return ChatColor.translateAlternateColorCodes('&', text == null ? "" : text);
    }

    private List<String> color(List<String> lines) {
        List<String> out = new ArrayList<>();
        for (String line : lines) out.add(color(line));
        return out;
    }

    private Component component(String text) {
        return LEGACY.deserialize(text == null ? "" : text);
    }

    private static final class MenuHolder implements InventoryHolder {
        private final UUID owner;
        private final boolean hatch;
        private Inventory inventory;

        private MenuHolder(UUID owner, boolean hatch) {
            this.owner = owner;
            this.hatch = hatch;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }
}
