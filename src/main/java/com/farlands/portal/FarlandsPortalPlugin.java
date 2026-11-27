name: Build Plugin

on:
  push:
    branches: [ main, master ]
  workflow_dispatch:

jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - name: Kodu indir
        uses: actions/checkout@v4

      - name: Java 21 kur
        uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: '21'
          cache: maven

      - name: Derle
        run: mvn -B clean package

      - name: Jar'ı yükle
        uses: actions/upload-artifact@v4
        with:
          name: FarlandsPortal
          path: target/FarlandsPortal.jar

package com.farlands.portal;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Farlands Portal sistemi.
 *
 * Tek bir zamanlayici (saniyede 1 kez) durumu yonetir. Isinlanma/parcacik gorevi
 * yalnizca portal aktifken calisir, portal kapaliyken hicbir ek gorev yoktur.
 */
public final class FarlandsPortalPlugin extends JavaPlugin implements Listener, TabExecutor {

    private static final TextColor PURPLE = TextColor.fromHexString("#AA55FF");
    private static final TextColor WHITE = TextColor.fromHexString("#FFFFFF");

    private static final long COOLDOWN_NANOS = 3_000_000_000L;

    // --- Ayarlar ---
    private long intervalMs;
    private long durationMs;
    private boolean countOffline;

    // --- Kalici durum ---
    private File dataFile;
    private boolean configured;
    private String portalWorldName;
    private int px, py, pz;
    private boolean active;
    private long remainingMs;

    // --- Calisma zamani ---
    private long lastNano;
    private int saveCounter;
    private int effectTick;
    private BukkitTask mainTask;
    private BukkitTask effectTask;
    private final Map<UUID, Long> cooldowns = new HashMap<>();

    // ------------------------------------------------------------------ yasam dongusu

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();
        dataFile = new File(getDataFolder(), "data.yml");
        loadData();

        getServer().getPluginManager().registerEvents(this, this);
        var cmd = getCommand("farlands");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }

        lastNano = System.nanoTime();

        // Dunyalar tamamen yuklendikten sonra durumu uygula
        getServer().getScheduler().runTask(this, () -> {
            if (!configured) {
                getLogger().info("Portal konumu henuz ayarlanmadi: /farlands adminpanel <x> <y> <z>");
            } else {
                if (countOffline) {
                    long offline = System.currentTimeMillis() - dataSavedAt;
                    if (offline > 0) advance(offline);
                }
                setLights(active);
                if (active) startEffects();
            }
            lastNano = System.nanoTime();
            mainTask = getServer().getScheduler().runTaskTimer(this, this::tick, 20L, 20L);
        });
    }

    @Override
    public void onDisable() {
        if (mainTask != null) mainTask.cancel();
        stopEffects();
        if (configured) {
            long delta = (System.nanoTime() - lastNano) / 1_000_000L;
            if (delta > 0 && mainTask != null) {
                remainingMs = Math.max(0, remainingMs - delta); // kapanis aninda gecis yapma
            }
            saveData();
        }
    }

    private void loadSettings() {
        reloadConfig();
        double hours = Math.max(1.0 / 60.0, getConfig().getDouble("interval-hours", 6));
        double minutes = Math.max(1, getConfig().getDouble("duration-minutes", 15));
        intervalMs = (long) (hours * 3_600_000L);
        durationMs = (long) (minutes * 60_000L);
        countOffline = getConfig().getBoolean("count-offline-time", false);
    }

    // ------------------------------------------------------------------ kalicilik

    private long dataSavedAt = System.currentTimeMillis();

    private void loadData() {
        if (!dataFile.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(dataFile);
        configured = y.getBoolean("configured", false);
        portalWorldName = y.getString("portal.world", "world");
        px = y.getInt("portal.x");
        py = y.getInt("portal.y");
        pz = y.getInt("portal.z");
        active = y.getBoolean("active", false);
        remainingMs = y.getLong("remaining-ms", intervalMs);
        dataSavedAt = y.getLong("saved-at", System.currentTimeMillis());
    }

    private void saveData() {
        YamlConfiguration y = new YamlConfiguration();
        y.set("configured", configured);
        y.set("portal.world", portalWorldName);
        y.set("portal.x", px);
        y.set("portal.y", py);
        y.set("portal.z", pz);
        y.set("active", active);
        y.set("remaining-ms", remainingMs);
        y.set("saved-at", System.currentTimeMillis());
        try {
            getDataFolder().mkdirs();
            y.save(dataFile);
        } catch (IOException e) {
            getLogger().severe("data.yml kaydedilemedi: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ zamanlayici

    private void tick() {
        long now = System.nanoTime();
        long delta = (now - lastNano) / 1_000_000L;
        lastNano = now;
        if (!configured || delta <= 0) return;

        advance(delta);

        if (++saveCounter >= 30) {
            saveCounter = 0;
            saveData();
        }
    }

    /** Zamani ileri sarar; gerekirse acma/kapama gecislerini yapar. */
    private void advance(long ms) {
        while (ms > 0) {
            if (remainingMs > ms) {
                remainingMs -= ms;
                return;
            }
            ms -= remainingMs;
            if (active) {
                closePortal();
                remainingMs = intervalMs;
            } else {
                remainingMs = openPortal() ? durationMs : intervalMs;
            }
        }
    }

    private boolean openPortal() {
        if (!configured || active) return false; // ayni anda tek portal
        World main = getPortalWorld();
        World far = getFarlandsWorld();
        if (main == null || far == null) {
            getLogger().severe("Portal acilamadi: dunya bulunamadi (ana: " + portalWorldName
                    + ", farlands: " + getConfig().getString("farlands-world.name") + ")");
            return false;
        }
        active = true;
        setLights(true);
        startEffects();
        announceOpen();
        saveData();
        return true;
    }

    private void closePortal() {
        if (!active) return;
        active = false;
        stopEffects();
        setLights(false);
        saveData();
        if (getConfig().getBoolean("announce-close", false)) {
            Bukkit.broadcast(Component.text("Farlands Portalı kapandı.", NamedTextColor.GRAY));
        }
    }

    // ------------------------------------------------------------------ duyuru

    private void announceOpen() {
        Component msg = Component.empty()
                .append(Component.text("Farlands Portalı Açıldı!", PURPLE, TextDecoration.BOLD))
                .append(Component.newline())
                .append(Component.text("X: " + px + " | Y: " + py + " | Z: " + pz, WHITE));
        Bukkit.broadcast(msg);
        for (Player p : Bukkit.getOnlinePlayers()) {
            p.playSound(p.getLocation(), Sound.BLOCK_END_PORTAL_SPAWN, SoundCategory.MASTER, 1f, 1f);
        }
    }

    // ------------------------------------------------------------------ efektler + isinlanma

    private void startEffects() {
        if (effectTask != null) return;
        effectTick = 0;
        effectTask = getServer().getScheduler().runTaskTimer(this, this::effectsTick, 0L, 5L);
    }

    private void stopEffects() {
        if (effectTask != null) {
            effectTask.cancel();
            effectTask = null;
        }
    }

    private void effectsTick() {
        if (!active) return;
        effectTick++;
        boolean particleTurn = (effectTick & 1) == 0; // 10 tickte bir

        World main = getPortalWorld();
        World far = getFarlandsWorld();
        handleWorld(main, far, particleTurn);
        if (far != null && far != main) handleWorld(far, main, particleTurn);
    }

    private void handleWorld(World w, World dest, boolean particleTurn) {
        if (w == null) return;
        List<Player> players = w.getPlayers();
        if (players.isEmpty()) return;

        boolean someoneNear = false;
        double cx = px + 0.5, cz = pz + 0.5;

        for (Player p : players) {
            Location l = p.getLocation();
            double dx = Math.abs(l.getX() - cx);
            double dz = Math.abs(l.getZ() - cz);
            if (dx < 48 && dz < 48) someoneNear = true;

            double dy = l.getY() - py;
            if (dx <= 1.7 && dz <= 0.9 && dy >= 0.9 && dy <= 4.6) {
                tryTeleport(p, dest);
            }
        }

        if (particleTurn && someoneNear) spawnParticles(w);
    }

    private void spawnParticles(World w) {
        double cx = px + 0.5, cz = pz + 0.5;
        // Acikligin icinde yukselen beyaz parcaciklar
        w.spawnParticle(Particle.END_ROD, cx, py + 2.5, cz, 5, 0.9, 1.6, 0.15, 0.01);
        // Portal cercevesi boyunca donen halka
        double base = effectTick * 0.2;
        for (int i = 0; i < 6; i++) {
            double a = base + i * (Math.PI / 3);
            w.spawnParticle(Particle.END_ROD,
                    cx + Math.cos(a) * 1.7, py + 3.0 + Math.sin(a) * 2.3, cz,
                    1, 0, 0, 0, 0);
        }
    }

    private void tryTeleport(Player p, World destWorld) {
        long now = System.nanoTime();
        Long until = cooldowns.get(p.getUniqueId());
        if (until != null && until > now) return;
        cooldowns.put(p.getUniqueId(), now + COOLDOWN_NANOS);

        if (!p.hasPermission("farlands.use")) {
            p.sendMessage(Component.text("Portalı kullanma yetkin yok.", NamedTextColor.RED));
            return;
        }
        if (destWorld == null) {
            p.sendMessage(Component.text("Hedef dünya bulunamadı, bir yöneticiye haber ver.", NamedTextColor.RED));
            return;
        }

        Location target = new Location(destWorld, px + 0.5, py + 1.0, pz + 2.5, 0f, 0f);
        p.leaveVehicle();
        p.teleportAsync(target).thenAccept(ok -> {
            if (Boolean.TRUE.equals(ok)) {
                p.playSound(p.getLocation(), Sound.ENTITY_ENDERMAN_TELEPORT, SoundCategory.MASTER, 1f, 0.8f);
            }
        });
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        cooldowns.remove(e.getPlayer().getUniqueId());
    }

    // ------------------------------------------------------------------ dunya / yapi

    private World getPortalWorld() {
        return portalWorldName == null ? null : Bukkit.getWorld(portalWorldName);
    }

    private World getFarlandsWorld() {
        String name = getConfig().getString("farlands-world.name", "farlands");
        World w = Bukkit.getWorld(name);
        if (w == null && getConfig().getBoolean("farlands-world.create-if-missing", true)) {
            getLogger().info("Farlands dünyası oluşturuluyor: " + name);
            w = new WorldCreator(name).createWorld();
        }
        return w;
    }

    private World[] portalWorlds() {
        return new World[]{getPortalWorld(), getFarlandsWorld()};
    }

    /** Aktifken portal acikliginin ortasina beyaz isik (LIGHT blogu) koyar, degilse kaldirir. */
    private void setLights(boolean on) {
        if (!configured) return;
        for (World w : portalWorlds()) {
            if (w == null) continue;
            for (int dy = 1; dy <= 4; dy++) {
                Block b = w.getBlockAt(px, py + dy, pz);
                if (on) {
                    if (b.getType().isAir()) b.setType(Material.LIGHT, false);
                } else if (b.getType() == Material.LIGHT) {
                    b.setType(Material.AIR, false);
                }
            }
        }
    }

    /**
     * Yapi: x-2..x+2 | y..y+5 | z (cerceve, X ekseninde genis),
     * onunde z-1..z+3 arasi zemin ve temizlenmis alan.
     */
    private void buildStructure(World w) {
        for (int x = -2; x <= 2; x++) {
            for (int z = -1; z <= 3; z++) {
                for (int y = 0; y <= 5; y++) {
                    w.getBlockAt(px + x, py + y, pz + z).setType(Material.AIR, false);
                }
                w.getBlockAt(px + x, py, pz + z).setType(Material.POLISHED_BLACKSTONE_BRICKS, false);
            }
        }
        for (int x = -2; x <= 2; x++) {
            w.getBlockAt(px + x, py, pz).setType(Material.OBSIDIAN, false);
            w.getBlockAt(px + x, py + 5, pz).setType(Material.OBSIDIAN, false);
        }
        for (int y = 1; y <= 4; y++) {
            w.getBlockAt(px - 2, py + y, pz).setType(Material.OBSIDIAN, false);
            w.getBlockAt(px + 2, py + y, pz).setType(Material.OBSIDIAN, false);
        }
    }

    private void clearStructure(World w) {
        for (int x = -2; x <= 2; x++)
            for (int z = -1; z <= 3; z++)
                for (int y = 0; y <= 5; y++)
                    w.getBlockAt(px + x, py + y, pz + z).setType(Material.AIR, false);
    }

    // ------------------------------------------------------------------ komut

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("farlands.admin")) {
            sender.sendMessage(Component.text("Bu komutu kullanma yetkin yok.", NamedTextColor.RED));
            return true;
        }
        if (args.length == 0 || !args[0].equalsIgnoreCase("adminpanel")) {
            usage(sender);
            return true;
        }

        if (args.length == 2) {
            switch (args[1].toLowerCase(Locale.ROOT)) {
                case "status" -> sendStatus(sender);
                case "open" -> {
                    if (!requireConfigured(sender)) return true;
                    if (active) {
                        err(sender, "Portal zaten açık.");
                    } else if (openPortal()) {
                        remainingMs = durationMs;
                        saveData();
                        ok(sender, "Portal açıldı.");
                    } else {
                        err(sender, "Portal açılamadı, konsolu kontrol et.");
                    }
                }
                case "close" -> {
                    if (!requireConfigured(sender)) return true;
                    if (!active) {
                        err(sender, "Portal zaten kapalı.");
                    } else {
                        closePortal();
                        remainingMs = intervalMs;
                        saveData();
                        ok(sender, "Portal kapatıldı. Bir sonraki açılış için tam süre beklenecek.");
                    }
                }
                default -> usage(sender);
            }
            return true;
        }

        if (args.length != 4) {
            usage(sender);
            return true;
        }

        Player self = sender instanceof Player pl ? pl : null;
        int x, y, z;
        try {
            x = parseCoord(args[1], self == null ? Double.NaN : self.getLocation().getX());
            y = parseCoord(args[2], self == null ? Double.NaN : self.getLocation().getY());
            z = parseCoord(args[3], self == null ? Double.NaN : self.getLocation().getZ());
        } catch (IllegalArgumentException ex) {
            err(sender, "Geçersiz koordinat. Kullanım: /farlands adminpanel <x> <y> <z>");
            return true;
        }

        World far = getFarlandsWorld();
        if (far == null) {
            err(sender, "Farlands dünyası bulunamadı ve oluşturulamadı (config.yml → farlands-world).");
            return true;
        }

        World target;
        if (self != null && !self.getWorld().equals(far)) {
            target = self.getWorld();
        } else {
            target = Bukkit.getWorld(getConfig().getString("main-world", "world"));
        }
        if (target == null) {
            err(sender, "Ana dünya bulunamadı (config.yml → main-world).");
            return true;
        }
        for (World w : new World[]{target, far}) {
            if (y < w.getMinHeight() || y + 5 >= w.getMaxHeight()) {
                err(sender, "Y değeri " + w.getName() + " dünyasının yükseklik sınırları dışında.");
                return true;
            }
        }

        // Eski konumu temizle
        boolean wasConfigured = configured;
        if (wasConfigured) {
            setLights(false);
            for (World w : portalWorlds()) if (w != null) clearStructure(w);
        }

        portalWorldName = target.getName();
        px = x;
        py = y;
        pz = z;
        configured = true;
        if (!wasConfigured) {
            active = false;
            remainingMs = intervalMs;
        }

        buildStructure(target);
        buildStructure(far);
        if (active) setLights(true);
        saveData();

        ok(sender, (wasConfigured ? "Portal konumu güncellendi: " : "Portal oluşturuldu: ")
                + "X: " + x + " | Y: " + y + " | Z: " + z
                + " (" + target.getName() + " ↔ " + far.getName() + ")");
        return true;
    }

    private void sendStatus(CommandSender s) {
        if (!configured) {
            err(s, "Portal konumu henüz ayarlanmadı.");
            return;
        }
        long sec = remainingMs / 1000;
        String time = String.format("%02d:%02d:%02d", sec / 3600, (sec % 3600) / 60, sec % 60);
        s.sendMessage(Component.text("Konum: X: " + px + " | Y: " + py + " | Z: " + pz
                + " (" + portalWorldName + ")", NamedTextColor.GRAY));
        s.sendMessage(Component.text("Durum: " + (active ? "AÇIK" : "KAPALI")
                + " | " + (active ? "Kapanmasına" : "Açılmasına") + ": " + time, NamedTextColor.GRAY));
    }

    private boolean requireConfigured(CommandSender s) {
        if (!configured) {
            err(s, "Önce portal konumunu ayarla: /farlands adminpanel <x> <y> <z>");
            return false;
        }
        return true;
    }

    private int parseCoord(String s, double base) {
        if (s.startsWith("~")) {
            if (Double.isNaN(base)) throw new IllegalArgumentException("~ yalnızca oyuncular için");
            double off = s.length() > 1 ? Double.parseDouble(s.substring(1)) : 0;
            return (int) Math.floor(base + off);
        }
        double v = Double.parseDouble(s);
        if (Double.isNaN(v) || Double.isInfinite(v) || Math.abs(v) > 30_000_000) {
            throw new IllegalArgumentException("aralık dışı");
        }
        return (int) Math.floor(v);
    }

    private void usage(CommandSender s) {
        err(s, "Kullanım: /farlands adminpanel <x> <y> <z>  |  /farlands adminpanel <status|open|close>");
    }

    private void err(CommandSender s, String m) {
        s.sendMessage(Component.text(m, NamedTextColor.RED));
    }

    private void ok(CommandSender s, String m) {
        s.sendMessage(Component.text(m, NamedTextColor.GREEN));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (!sender.hasPermission("farlands.admin")) return out;
        if (args.length == 1) {
            out.add("adminpanel");
        } else if (args.length == 2 && args[0].equalsIgnoreCase("adminpanel")) {
            out.addAll(List.of("status", "open", "close"));
            if (sender instanceof Player) out.add("~");
        } else if (args.length <= 4 && sender instanceof Player) {
            out.add("~");
        }
        String last = args[args.length - 1].toLowerCase(Locale.ROOT);
        out.removeIf(s -> !s.startsWith(last));
        return out;
    }
}

# Portal her 'interval-hours' saatte bir acilir (kapandiktan sonra bu kadar beklenir)
interval-hours: 6
# Portal acildiktan sonra kac dakika aktif kalir
duration-minutes: 15

# false: sunucu kapaliyken gecen sure sayilmaz, kalan sure kaldigi yerden devam eder.
# true : sunucu kapaliyken gecen gercek sure de zamanlayiciya islenir.
count-offline-time: false

# Ana dunya portalinin kurulacagi dunya (komutu oyuncu Farlands disinda bir
# dunyada kullaniyorsa o dunya kullanilir).
main-world: world

farlands-world:
  # Geri donus portalinin bulundugu dunya (portal ayni koordinatlara kurulur)
  name: farlands
  # Dunya yuklu degilse otomatik olusturulsun mu?
  create-if-missing: true

# Portali kapanista duyur (varsayilan kapali)
announce-close: false

name: FarlandsPortal
main: com.farlands.portal.FarlandsPortalPlugin
version: 1.0.0
api-version: '1.21'
description: Otomatik acilip kapanan Farlands portal sistemi
commands:
  farlands:
    description: Farlands yonetici komutu
    usage: /farlands adminpanel <x> <y> <z>
    permission: farlands.admin
    permission-message: "§cBu komutu kullanma yetkin yok."
permissions:
  farlands.admin:
    description: Portal konumunu ayarlama ve yonetme
    default: op
  farlands.use:
    description: Portali kullanarak isinlanma
    default: true

<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>com.farlands</groupId>
    <artifactId>FarlandsPortal</artifactId>
    <version>1.0.0</version>
    <packaging>jar</packaging>

    <properties>
        <maven.compiler.release>21</maven.compiler.release>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    </properties>

    <repositories>
        <repository>
            <id>papermc</id>
            <url>https://repo.papermc.io/repository/maven-public/</url>
        </repository>
    </repositories>

    <dependencies>
        <dependency>
            <groupId>io.papermc.paper</groupId>
            <artifactId>paper-api</artifactId>
            <version>1.21.11-R0.1-SNAPSHOT</version>
            <scope>provided</scope>
        </dependency>
    </dependencies>

    <build>
        <finalName>FarlandsPortal</finalName>
        <resources>
            <resource>
                <directory>src/main/resources</directory>
                <filtering>false</filtering>
            </resource>
        </resources>
    </build>
</project>
