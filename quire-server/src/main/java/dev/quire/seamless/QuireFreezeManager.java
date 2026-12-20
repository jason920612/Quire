package dev.quire.seamless;

import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;

/**
 * Deterministic tick-boundary state preservation for Quire Seamless Restart (Milestone 2).
 *
 * <p>Solves the core vanilla causes of redstone contraption breakage across restarts:
 * <ol>
 *   <li>Captures {@link ServerLevel} pending {@code blockEvents} (pistons, note blocks, bells)
 *       at the exact tick boundary BEFORE plugins disable or players disconnect — vanilla drops
 *       this in-memory queue on shutdown.</li>
 *   <li>Records the exact set of active ticking chunks per dimension and synchronously pre-loads
 *       all of them to {@code ENTITY_TICKING} status BEFORE tick {@code T+1} executes, preventing
 *       cross-chunk flying machines and redstone clocks from splitting during lazy reload.</li>
 *   <li>Preserves {@code ENTITY_COUNTER} and loaded {@code UUID -> entityId} mappings so entities
 *       and reconnecting players retain deterministic IDs for seamless handoff.</li>
 * </ol>
 *
 * <p>Enabled by default; set {@code -Dquire.seamless.preserveRedstone=false} to disable.
 */
public final class QuireFreezeManager {
    private static final Logger LOGGER = LogUtils.getLogger();

    public static final int SCHEMA_VERSION = 1;
    public static final String SNAPSHOT_FILE_NAME = "quire-freeze.nbt";

    public static final boolean ENABLED = !"false".equalsIgnoreCase(
        System.getProperty("quire.seamless.preserveRedstone", "true")
    );
    public static final long RESTORE_MAX_AGE_MS = Math.max(
        5_000L,
        Long.getLong("quire.seamless.restoreMaxAgeSeconds", 120L) * 1000L
    );
    public static final int MAX_PRELOAD_CHUNKS_PER_LEVEL = Math.max(
        64,
        Integer.getInteger("quire.seamless.maxPreloadChunksPerLevel", 1024)
    );
    public static final int MAX_RESERVED_ENTITIES = Math.max(
        256,
        Integer.getInteger("quire.seamless.maxReservedEntities", 16384)
    );

    private static final ConcurrentHashMap<UUID, Integer> RESERVED_ENTITY_IDS = new ConcurrentHashMap<>();
    private static volatile long reservedEntityIdsExpireAtMs = 0L;

    private QuireFreezeManager() {
    }

    public record SavedBlockEvent(int x, int y, int z, String blockId, int paramA, int paramB) {
        public CompoundTag toNbt() {
            CompoundTag tag = new CompoundTag();
            tag.putInt("x", this.x);
            tag.putInt("y", this.y);
            tag.putInt("z", this.z);
            tag.putString("block", this.blockId);
            tag.putInt("paramA", this.paramA);
            tag.putInt("paramB", this.paramB);
            return tag;
        }

        public static Optional<SavedBlockEvent> fromNbt(final CompoundTag tag) {
            String blockId = tag.getStringOr("block", "");
            if (blockId.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(new SavedBlockEvent(
                tag.getIntOr("x", 0),
                tag.getIntOr("y", 0),
                tag.getIntOr("z", 0),
                blockId,
                tag.getIntOr("paramA", 0),
                tag.getIntOr("paramB", 0)
            ));
        }
    }

    public record SavedEntityId(UUID uuid, int entityId) {
        public CompoundTag toNbt() {
            CompoundTag tag = new CompoundTag();
            tag.putLong("uuidMost", this.uuid.getMostSignificantBits());
            tag.putLong("uuidLeast", this.uuid.getLeastSignificantBits());
            tag.putInt("id", this.entityId);
            return tag;
        }

        public static Optional<SavedEntityId> fromNbt(final CompoundTag tag) {
            int id = tag.getIntOr("id", 0);
            if (id <= 0) {
                return Optional.empty();
            }
            long most = tag.getLongOr("uuidMost", 0L);
            long least = tag.getLongOr("uuidLeast", 0L);
            if (most == 0L && least == 0L) {
                return Optional.empty();
            }
            return Optional.of(new SavedEntityId(new UUID(most, least), id));
        }
    }

    public record LevelSnapshot(
        String dimension,
        long gameTime,
        List<SavedBlockEvent> blockEvents,
        long[] tickingChunks,
        List<SavedEntityId> entityIds
    ) {
        public CompoundTag toNbt() {
            CompoundTag tag = new CompoundTag();
            tag.putString("dimension", this.dimension);
            tag.putLong("gameTime", this.gameTime);

            ListTag eventsList = new ListTag();
            for (SavedBlockEvent event : this.blockEvents) {
                eventsList.add(event.toNbt());
            }
            tag.put("blockEvents", eventsList);
            tag.putLongArray("tickingChunks", this.tickingChunks);

            ListTag entityList = new ListTag();
            for (SavedEntityId saved : this.entityIds) {
                entityList.add(saved.toNbt());
            }
            tag.put("entityIds", entityList);
            return tag;
        }

        public static Optional<LevelSnapshot> fromNbt(final CompoundTag tag) {
            String dimension = tag.getStringOr("dimension", "");
            if (dimension.isEmpty()) {
                return Optional.empty();
            }
            long gameTime = tag.getLongOr("gameTime", -1L);
            List<SavedBlockEvent> events = new ArrayList<>();
            ListTag eventsTag = tag.getListOrEmpty("blockEvents");
            for (int i = 0; i < eventsTag.size(); i++) {
                Tag entry = eventsTag.get(i);
                if (entry instanceof CompoundTag ct) {
                    SavedBlockEvent.fromNbt(ct).ifPresent(events::add);
                }
            }
            long[] chunks = tag.getLongArray("tickingChunks").orElse(new long[0]);
            List<SavedEntityId> entityIds = new ArrayList<>();
            ListTag entitiesTag = tag.getListOrEmpty("entityIds");
            for (int i = 0; i < entitiesTag.size(); i++) {
                Tag entry = entitiesTag.get(i);
                if (entry instanceof CompoundTag ct) {
                    SavedEntityId.fromNbt(ct).ifPresent(entityIds::add);
                }
            }
            return Optional.of(new LevelSnapshot(dimension, gameTime, List.copyOf(events), chunks, List.copyOf(entityIds)));
        }
    }

    public record FreezeSnapshot(
        int schemaVersion,
        long savedAtEpochMs,
        int nextEntityId,
        List<LevelSnapshot> levels
    ) {
        public CompoundTag toNbt() {
            CompoundTag root = new CompoundTag();
            root.putInt("schemaVersion", this.schemaVersion);
            root.putLong("savedAtEpochMs", this.savedAtEpochMs);
            root.putInt("nextEntityId", this.nextEntityId);
            ListTag levelList = new ListTag();
            for (LevelSnapshot level : this.levels) {
                levelList.add(level.toNbt());
            }
            root.put("levels", levelList);
            return root;
        }

        public static Optional<FreezeSnapshot> fromNbt(final CompoundTag root) {
            int version = root.getIntOr("schemaVersion", 0);
            if (version != SCHEMA_VERSION) {
                return Optional.empty();
            }
            long savedAt = root.getLongOr("savedAtEpochMs", 0L);
            int nextEntityId = root.getIntOr("nextEntityId", 0);
            List<LevelSnapshot> levels = new ArrayList<>();
            ListTag levelList = root.getListOrEmpty("levels");
            for (int i = 0; i < levelList.size(); i++) {
                Tag entry = levelList.get(i);
                if (entry instanceof CompoundTag ct) {
                    LevelSnapshot.fromNbt(ct).ifPresent(levels::add);
                }
            }
            return Optional.of(new FreezeSnapshot(version, savedAt, nextEntityId, List.copyOf(levels)));
        }
    }

    public static void writeSnapshotAtomic(final Path targetFile, final FreezeSnapshot snapshot) throws IOException {
        Path parent = targetFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmpFile = targetFile.resolveSibling(targetFile.getFileName() + ".tmp");
        NbtIo.writeCompressed(snapshot.toNbt(), tmpFile);
        try {
            Files.move(tmpFile, targetFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException atomicUnsupported) {
            Files.move(tmpFile, targetFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static Optional<FreezeSnapshot> readSnapshot(final Path targetFile) throws IOException {
        if (!Files.isRegularFile(targetFile)) {
            return Optional.empty();
        }
        CompoundTag root = NbtIo.readCompressed(targetFile, NbtAccounter.unlimitedHeap());
        return FreezeSnapshot.fromNbt(root);
    }

    public static void registerReservedEntityIds(final Map<UUID, Integer> mapping, final long ttlMs) {
        RESERVED_ENTITY_IDS.clear();
        RESERVED_ENTITY_IDS.putAll(mapping);
        reservedEntityIdsExpireAtMs = System.currentTimeMillis() + Math.max(0L, ttlMs);
    }

    public static void clearReservedEntityIds() {
        RESERVED_ENTITY_IDS.clear();
        reservedEntityIdsExpireAtMs = 0L;
    }

    public static void reserveSingleEntityId(final UUID uuid, final int entityId, final long ttlMs) {
        if (uuid == null || entityId <= 0) {
            return;
        }
        if (RESERVED_ENTITY_IDS.size() >= MAX_RESERVED_ENTITIES && !RESERVED_ENTITY_IDS.containsKey(uuid)) {
            return;
        }
        RESERVED_ENTITY_IDS.put(uuid, entityId);
        long candidateExpiry = System.currentTimeMillis() + Math.max(1_000L, ttlMs);
        if (candidateExpiry > reservedEntityIdsExpireAtMs) {
            reservedEntityIdsExpireAtMs = candidateExpiry;
        }
    }

    public static int consumeReservedEntityId(final UUID uuid) {
        if (uuid == null || RESERVED_ENTITY_IDS.isEmpty()) {
            return -1;
        }
        if (System.currentTimeMillis() > reservedEntityIdsExpireAtMs) {
            RESERVED_ENTITY_IDS.clear();
            return -1;
        }
        Integer reserved = RESERVED_ENTITY_IDS.remove(uuid);
        return reserved != null ? reserved : -1;
    }

    public static void captureBeforeShutdown(final MinecraftServer server) {
        if (!ENABLED || server == null) {
            return;
        }
        try {
            Path snapshotPath = server.getWorldPath(LevelResource.ROOT).resolve(SNAPSHOT_FILE_NAME);
            List<LevelSnapshot> levelSnapshots = new ArrayList<>();
            int totalBlockEvents = 0;
            int totalTickingChunks = 0;
            int totalEntities = 0;

            for (ServerLevel level : server.getAllLevels()) {
                if (level == null) {
                    continue;
                }
                String dimId = level.dimension().identifier().toString();
                long gameTime = level.getGameTime();

                List<BlockEventData> rawEvents = level.quireCopyBlockEvents();
                List<SavedBlockEvent> savedEvents = new ArrayList<>(rawEvents.size());
                for (BlockEventData event : rawEvents) {
                    Identifier blockKey = BuiltInRegistries.BLOCK.getKey(event.block());
                    savedEvents.add(new SavedBlockEvent(
                        event.pos().getX(),
                        event.pos().getY(),
                        event.pos().getZ(),
                        blockKey.toString(),
                        event.paramA(),
                        event.paramB()
                    ));
                }

                LongLinkedOpenHashSet chunkKeys = new LongLinkedOpenHashSet();
                var entityTicking = level.moonrise$getEntityTickingChunks();
                if (entityTicking != null) {
                    Object[] raw = entityTicking.getRawDataUnchecked();
                    for (int i = 0, len = entityTicking.size(); i < len && chunkKeys.size() < MAX_PRELOAD_CHUNKS_PER_LEVEL; i++) {
                        LevelChunk chunk = (LevelChunk) raw[i];
                        if (chunk != null) {
                            chunkKeys.add(chunk.getPos().longKey());
                        }
                    }
                }
                var ticking = level.moonrise$getTickingChunks();
                if (ticking != null) {
                    Object[] raw = ticking.getRawDataUnchecked();
                    for (int i = 0, len = ticking.size(); i < len && chunkKeys.size() < MAX_PRELOAD_CHUNKS_PER_LEVEL; i++) {
                        LevelChunk chunk = (LevelChunk) raw[i];
                        if (chunk != null) {
                            chunkKeys.add(chunk.getPos().longKey());
                        }
                    }
                }

                List<SavedEntityId> savedEntities = new ArrayList<>();
                Map<UUID, Integer> seen = new HashMap<>();
                for (ServerPlayer player : level.players()) {
                    if (player != null && !player.isRemoved() && player.getId() > 0 && seen.size() < MAX_RESERVED_ENTITIES) {
                        seen.put(player.getUUID(), player.getId());
                    }
                }
                for (Entity entity : level.getAllEntities()) {
                    if (entity != null && !entity.isRemoved() && entity.getId() > 0 && seen.size() < MAX_RESERVED_ENTITIES) {
                        seen.putIfAbsent(entity.getUUID(), entity.getId());
                    }
                }
                for (Map.Entry<UUID, Integer> entry : seen.entrySet()) {
                    savedEntities.add(new SavedEntityId(entry.getKey(), entry.getValue()));
                }

                totalBlockEvents += savedEvents.size();
                totalTickingChunks += chunkKeys.size();
                totalEntities += savedEntities.size();
                levelSnapshots.add(new LevelSnapshot(
                    dimId,
                    gameTime,
                    List.copyOf(savedEvents),
                    chunkKeys.toLongArray(),
                    List.copyOf(savedEntities)
                ));
            }

            FreezeSnapshot snapshot = new FreezeSnapshot(
                SCHEMA_VERSION,
                System.currentTimeMillis(),
                ServerLevel.quireGetEntityCounter(),
                List.copyOf(levelSnapshots)
            );
            writeSnapshotAtomic(snapshotPath, snapshot);
            LOGGER.info(
                "[QuireSeamless] Captured tick-boundary freeze snapshot (levels={}, blockEvents={}, tickingChunks={}, entityIds={}, nextEntityId={})",
                levelSnapshots.size(),
                totalBlockEvents,
                totalTickingChunks,
                totalEntities,
                snapshot.nextEntityId()
            );
        } catch (Throwable t) {
            LOGGER.warn("[QuireSeamless] Failed to capture tick-boundary freeze snapshot", t);
        }
    }

    public static void restoreBeforeFirstTick(final MinecraftServer server) {
        if (!ENABLED || server == null) {
            return;
        }
        Path snapshotPath = server.getWorldPath(LevelResource.ROOT).resolve(SNAPSHOT_FILE_NAME);
        if (!Files.isRegularFile(snapshotPath)) {
            return;
        }

        Optional<FreezeSnapshot> loaded;
        try {
            loaded = readSnapshot(snapshotPath);
        } catch (Throwable t) {
            LOGGER.warn("[QuireSeamless] Failed to read freeze snapshot; deleting corrupt file", t);
            deleteQuietly(snapshotPath);
            return;
        }
        // Always consume snapshot immediately so a later crash never replays stale state
        deleteQuietly(snapshotPath);

        if (loaded.isEmpty()) {
            LOGGER.warn("[QuireSeamless] Ignored freeze snapshot with unsupported schema");
            return;
        }

        FreezeSnapshot snapshot = loaded.get();
        long ageMs = System.currentTimeMillis() - snapshot.savedAtEpochMs();
        boolean withinTtl = ageMs >= 0L && ageMs <= RESTORE_MAX_AGE_MS;

        if (snapshot.nextEntityId() > 0) {
            ServerLevel.quireAdvanceEntityCounter(snapshot.nextEntityId());
        }

        Map<String, ServerLevel> levelsByDim = new HashMap<>();
        for (ServerLevel level : server.getAllLevels()) {
            if (level != null) {
                levelsByDim.put(level.dimension().identifier().toString(), level);
            }
        }

        int reservedCount = 0;
        if (withinTtl) {
            Map<UUID, Integer> reserved = new HashMap<>();
            for (LevelSnapshot ls : snapshot.levels()) {
                ServerLevel level = levelsByDim.get(ls.dimension());
                if (level == null || level.getGameTime() != ls.gameTime()) {
                    continue;
                }
                for (SavedEntityId saved : ls.entityIds()) {
                    if (reserved.size() >= MAX_RESERVED_ENTITIES) {
                        break;
                    }
                    reserved.put(saved.uuid(), saved.entityId());
                }
            }
            if (!reserved.isEmpty()) {
                registerReservedEntityIds(reserved, RESTORE_MAX_AGE_MS);
                reservedCount = reserved.size();
            }
        }

        int restoredBlockEvents = 0;
        int preloadedChunks = 0;
        int matchedLevels = 0;

        for (LevelSnapshot ls : snapshot.levels()) {
            ServerLevel level = levelsByDim.get(ls.dimension());
            if (level == null) {
                continue;
            }
            if (level.getGameTime() != ls.gameTime()) {
                LOGGER.warn(
                    "[QuireSeamless] Skipping level {} due to gameTime mismatch (world={}, snapshot={})",
                    ls.dimension(),
                    level.getGameTime(),
                    ls.gameTime()
                );
                continue;
            }
            matchedLevels++;

            if (withinTtl && ls.tickingChunks().length > 0) {
                int count = Math.min(ls.tickingChunks().length, MAX_PRELOAD_CHUNKS_PER_LEVEL);
                List<CompletableFuture<?>> futures = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    ChunkPos pos = ChunkPos.unpack(ls.tickingChunks()[i]);
                    futures.add(level.getChunkSource().addTicketAndLoadWithRadius(TicketType.ENDER_PEARL, pos, 2));
                }
                CompletableFuture<Void> allLoaded = CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));
                server.managedBlock(allLoaded::isDone);
                preloadedChunks += count;
            }

            if (!ls.blockEvents().isEmpty()) {
                List<BlockEventData> events = new ArrayList<>(ls.blockEvents().size());
                for (SavedBlockEvent saved : ls.blockEvents()) {
                    Identifier blockId = Identifier.tryParse(saved.blockId());
                    if (blockId == null) {
                        continue;
                    }
                    Optional<Block> block = BuiltInRegistries.BLOCK.getOptional(blockId);
                    if (block.isPresent()) {
                        events.add(new BlockEventData(
                            new BlockPos(saved.x(), saved.y(), saved.z()),
                            block.get(),
                            saved.paramA(),
                            saved.paramB()
                        ));
                    }
                }
                if (!events.isEmpty()) {
                    level.quireRestoreBlockEvents(events);
                    restoredBlockEvents += events.size();
                }
            }
        }

        LOGGER.info(
            "[QuireSeamless] Restored tick-boundary snapshot (ageMs={}, withinTtl={}, levels={}, blockEvents={}, preloadedChunks={}, reservedEntityIds={}, nextEntityId={})",
            ageMs,
            withinTtl,
            matchedLevels,
            restoredBlockEvents,
            preloadedChunks,
            reservedCount,
            ServerLevel.quireGetEntityCounter()
        );
    }

    private static void deleteQuietly(final Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
        }
    }
}
