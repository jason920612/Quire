package dev.quire.network.compat777;

import io.netty.util.AttributeKey;
import it.unimi.dsi.fastutil.ints.Int2IntMap;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.game.ClientboundCommandsPacket;
import net.minecraft.world.item.ItemStack;

/**
 * Per-connection state for a Minecraft 26.3 (protocol 777) client.
 *
 * <p>Allocated ONLY for protocol 777 connections and attached as a Netty channel attribute
 * so native 26.4 (778) and 26.4.1 (779) connections incur zero memory overhead.
 */
public final class Compat777SessionState {
    public static final AttributeKey<Compat777SessionState> ATTR_KEY =
        AttributeKey.valueOf("quire:compat777_state");

    private volatile String clientLanguage = "en_us";
    private volatile int playerEntityId = -1;
    private volatile long lastObfuscatedSeed = 0L;
    private volatile boolean lastIsDebug = false;

    // Entity ID -> 26.4.1 (779) EntityType protocol ID for metadata / movement projection
    private final Int2IntMap entityTypes779 = new Int2IntOpenHashMap();

    // Currently open menu tracking (for JukeboxMenu -> generic_9x3 & property 0 suppression)
    private volatile int openContainerId = -1;
    private volatile int openOriginalMenuType779 = -1;
    private volatile int lastJukeboxPlaylistPos = -1;

    // Deferred commands packet if server emits ClientboundCommandsPacket during CONFIGURATION
    private volatile ClientboundCommandsPacket pendingConfigCommands;

    // Virtual Freezing mob effect state (777 has no minecraft:freezing mob_effect)
    private volatile int freezingDurationTicks = 0;
    private volatile int freezingAmplifier = 0;

    // Creative mode restoration ledger: token -> canonical 779 ItemStack copy
    private final Map<String, ItemStack> creativeLedger = Collections.synchronizedMap(new HashMap<>());

    public Compat777SessionState() {
        this.entityTypes779.defaultReturnValue(-1);
    }

    public static Compat777SessionState getOrCreate(final Connection connection) {
        if (connection == null || connection.channel == null) {
            return new Compat777SessionState();
        }
        Compat777SessionState existing = connection.channel.attr(ATTR_KEY).get();
        if (existing != null) {
            return existing;
        }
        Compat777SessionState created = new Compat777SessionState();
        Compat777SessionState raced = connection.channel.attr(ATTR_KEY).setIfAbsent(created);
        return raced != null ? raced : created;
    }

    public static Compat777SessionState get(final Connection connection) {
        if (connection == null || connection.channel == null) {
            return null;
        }
        return connection.channel.attr(ATTR_KEY).get();
    }

    public String clientLanguage() {
        return this.clientLanguage;
    }

    public void setClientLanguage(final String language) {
        if (language != null && !language.isBlank()) {
            this.clientLanguage = language;
        }
    }

    public int playerEntityId() {
        return this.playerEntityId;
    }

    public void setPlayerEntityId(final int entityId) {
        this.playerEntityId = entityId;
    }

    public long lastObfuscatedSeed() {
        return this.lastObfuscatedSeed;
    }

    public boolean lastIsDebug() {
        return this.lastIsDebug;
    }

    public void updateLevelSpawnContext(final long obfuscatedSeed, final boolean isDebug) {
        this.lastObfuscatedSeed = obfuscatedSeed;
        this.lastIsDebug = isDebug;
    }

    public synchronized void trackEntity(final int entityId, final int entityType779) {
        this.entityTypes779.put(entityId, entityType779);
    }

    public synchronized void untrackEntities(final int[] entityIds) {
        for (int id : entityIds) {
            this.entityTypes779.remove(id);
        }
    }

    public synchronized void untrackEntity(final int entityId) {
        this.entityTypes779.remove(entityId);
    }

    public synchronized void clearTrackedEntities() {
        this.entityTypes779.clear();
    }

    public synchronized int trackedEntityType779(final int entityId) {
        return this.entityTypes779.get(entityId);
    }

    public void onOpenScreen(final int containerId, final int originalMenuType779) {
        this.openContainerId = containerId;
        this.openOriginalMenuType779 = originalMenuType779;
        this.lastJukeboxPlaylistPos = -1;
    }

    public void onCloseScreen(final int containerId) {
        if (this.openContainerId == containerId || containerId == -1) {
            this.openContainerId = -1;
            this.openOriginalMenuType779 = -1;
            this.lastJukeboxPlaylistPos = -1;
        }
    }

    public boolean isJukeboxScreenOpen(final int containerId) {
        return this.openContainerId == containerId
            && this.openOriginalMenuType779 == Compat777Mappings.MENU_JUKEBOX_779;
    }

    public int lastJukeboxPlaylistPos() {
        return this.lastJukeboxPlaylistPos;
    }

    public void setLastJukeboxPlaylistPos(final int pos) {
        this.lastJukeboxPlaylistPos = pos;
    }

    public ClientboundCommandsPacket consumePendingConfigCommands() {
        ClientboundCommandsPacket pkt = this.pendingConfigCommands;
        this.pendingConfigCommands = null;
        return pkt;
    }

    public void setPendingConfigCommands(final ClientboundCommandsPacket pkt) {
        this.pendingConfigCommands = pkt;
    }

    public void setVirtualFreezing(final int durationTicks, final int amplifier) {
        this.freezingDurationTicks = Math.max(0, durationTicks);
        this.freezingAmplifier = Math.max(0, amplifier);
    }

    public void clearVirtualFreezing() {
        this.freezingDurationTicks = 0;
        this.freezingAmplifier = 0;
    }

    public int freezingDurationTicks() {
        return this.freezingDurationTicks;
    }

    public int freezingAmplifier() {
        return this.freezingAmplifier;
    }

    public void rememberCreativeProjection(final String token, final ItemStack canonicalCopy) {
        if (this.creativeLedger.size() > 512) {
            this.creativeLedger.clear();
        }
        this.creativeLedger.put(token, canonicalCopy.copy());
    }

    public ItemStack resolveCreativeProjection(final String token) {
        ItemStack found = this.creativeLedger.get(token);
        return found != null ? found.copy() : null;
    }
}
