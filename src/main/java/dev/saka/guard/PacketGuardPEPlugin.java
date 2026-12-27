package dev.saka.guard;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientEditBook;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerPosition;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerPositionAndRotation;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPluginMessage;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public final class PacketGuardPEPlugin extends JavaPlugin implements Listener {

    private final Map<UUID, NetTracker> trackers = new ConcurrentHashMap<>();
    private final MiniMessage mm = MiniMessage.miniMessage();
    private PacketListenerAbstract packetListener;

    private long windowMs;
    private int maxTotalPackets;
    private int maxWindowClicks;
    private int maxPayloadBytes;
    private int maxBookPages;
    private int maxBookPageLen;
    private int maxBookTitleLen;
    private boolean kickOnViolation;
    private String kickMessage;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        reloadSettings();
        Bukkit.getPluginManager().registerEvents(this, this);

        packetListener = new PacketListenerAbstract(PacketListenerPriority.LOWEST) {
            @Override
            public void onPacketReceive(PacketReceiveEvent event) {
                handleIncomingPacket(event);
            }
        };
        PacketEvents.getAPI().getEventManager().registerListener(packetListener);
    }

    @Override
    public void onDisable() {
        if (packetListener != null) {
            PacketEvents.getAPI().getEventManager().unregisterListener(packetListener);
        }
        trackers.clear();
    }

    private void reloadSettings() {
        reloadConfig();
        windowMs = getConfig().getLong("limits.window-ms", 1000L);
        maxTotalPackets = getConfig().getInt("limits.max-total-packets-per-window", 450);
        maxWindowClicks = getConfig().getInt("limits.max-window-clicks-per-window", 35);
        maxPayloadBytes = getConfig().getInt("limits.max-payload-bytes", 32768);
        maxBookPages = getConfig().getInt("limits.book.max-pages", 100);
        maxBookPageLen = getConfig().getInt("limits.book.max-page-length", 1024);
        maxBookTitleLen = getConfig().getInt("limits.book.max-title-length", 32);
        kickOnViolation = getConfig().getBoolean("limits.kick-on-violation", true);
        kickMessage = getConfig().getString("limits.kick-message", "<red>Invalid packet data");
    }

    private void handleIncomingPacket(PacketReceiveEvent event) {
        if (event.getUser() == null || event.getUser().getUUID() == null) {
            return;
        }
        UUID uuid = event.getUser().getUUID();
        NetTracker tracker = trackers.computeIfAbsent(uuid, k -> new NetTracker());

        if (tracker.incrementTotal(windowMs) > maxTotalPackets) {
            reject(event, uuid, "Packet flood (>" + maxTotalPackets + "/s)");
            return;
        }

        if (event.getPacketType() == PacketType.Play.Client.CLICK_WINDOW) {
            if (tracker.incrementClicks(windowMs) > maxWindowClicks) {
                reject(event, uuid, "Window click flood");
                return;
            }
            WrapperPlayClientClickWindow wrapper = new WrapperPlayClientClickWindow(event);
            if (wrapper.getSlot() < -999 || wrapper.getSlot() > 256) {
                reject(event, uuid, "Invalid window slot: " + wrapper.getSlot());
            }
        } else if (event.getPacketType() == PacketType.Play.Client.EDIT_BOOK) {
            WrapperPlayClientEditBook wrapper = new WrapperPlayClientEditBook(event);
            List<String> pages = wrapper.getPages();
            if (pages.size() > maxBookPages) {
                reject(event, uuid, "Book pages overflow: " + pages.size());
                return;
            }
            String title = wrapper.getTitle();
            if (title != null && title.length() > maxBookTitleLen) {
                reject(event, uuid, "Book title overflow: " + title.length());
                return;
            }
            for (String page : pages) {
                if (page != null && page.length() > maxBookPageLen) {
                    reject(event, uuid, "Book page length overflow: " + page.length());
                    return;
                }
            }
        } else if (event.getPacketType() == PacketType.Play.Client.PLAYER_POSITION) {
            WrapperPlayClientPlayerPosition wrapper = new WrapperPlayClientPlayerPosition(event);
            if (isInvalidCoord(wrapper.getPosition().getX(), wrapper.getPosition().getY(), wrapper.getPosition().getZ())) {
                reject(event, uuid, "Invalid position coordinates");
            }
        } else if (event.getPacketType() == PacketType.Play.Client.PLAYER_POSITION_AND_ROTATION) {
            WrapperPlayClientPlayerPositionAndRotation wrapper = new WrapperPlayClientPlayerPositionAndRotation(event);
            if (isInvalidCoord(wrapper.getPosition().getX(), wrapper.getPosition().getY(), wrapper.getPosition().getZ())) {
                reject(event, uuid, "Invalid position/rotation coordinates");
            }
        } else if (event.getPacketType() == PacketType.Play.Client.PLUGIN_MESSAGE) {
            WrapperPlayClientPluginMessage wrapper = new WrapperPlayClientPluginMessage(event);
            if (wrapper.getData() != null && wrapper.getData().length > maxPayloadBytes) {
                reject(event, uuid, "Oversized plugin message: " + wrapper.getData().length + " bytes");
            }
        }
    }

    private boolean isInvalidCoord(double x, double y, double z) {
        return !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || Math.abs(x) > 30_000_000 || Math.abs(z) > 30_000_000 || Math.abs(y) > 100_000;
    }

    private void reject(PacketReceiveEvent event, UUID uuid, String reason) {
        event.setCancelled(true);
        if (kickOnViolation) {
            Bukkit.getScheduler().runTask(this, () -> {
                Player player = Bukkit.getPlayer(uuid);
                if (player != null && player.isOnline() && !player.hasPermission("packetguard.bypass")) {
                    getLogger().warning("[PacketGuardPE] Kicked " + player.getName() + ": " + reason);
                    player.kick(mm.deserialize(kickMessage));
                }
            });
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        trackers.remove(event.getPlayer().getUniqueId());
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (args.length > 0 && args[0].equalsIgnoreCase("reload")) {
            reloadSettings();
            sender.sendMessage(mm.deserialize("<green>[PacketGuardPE] Конфигурация перезагружена."));
            return true;
        }
        sender.sendMessage(mm.deserialize("<yellow>Использование: /packetguard reload"));
        return true;
    }

    private static final class NetTracker {
        private long windowStart = System.currentTimeMillis();
        private final AtomicInteger total = new AtomicInteger();
        private final AtomicInteger clicks = new AtomicInteger();

        synchronized int incrementTotal(long windowMs) {
            resetIfNeeded(windowMs);
            return total.incrementAndGet();
        }

        synchronized int incrementClicks(long windowMs) {
            resetIfNeeded(windowMs);
            return clicks.incrementAndGet();
        }

        private void resetIfNeeded(long windowMs) {
            long now = System.currentTimeMillis();
            if (now - windowStart >= windowMs) {
                windowStart = now;
                total.set(0);
                clicks.set(0);
            }
        }
    }
}
