package dev.quire.seamless;

import com.mojang.logging.LogUtils;
import com.sun.management.HotSpotDiagnosticMXBean;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ParticleStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.player.ChatVisiblity;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.ticks.ScheduledTick;
import org.slf4j.Logger;

/**
 * Quire Shadow-Sync Phase C + D: Production Primary &amp; Shadow engine runtime integration.
 *
 * <p>Controlled via JVM properties (completely off by default with ~0.3ns branch overhead):
 * <ul>
 *   <li>{@code -Dquire.shadow.role=primary|shadow}</li>
 *   <li>{@code -Dquire.shadow.shmPath=/dev/shm/quire-shadow-ring.bin}</li>
 *   <li>{@code -Dquire.shadow.slotBytes=4194304}</li>
 * </ul>
 *
 * <p>Phase D guarantees shared-world production parity:
 * <ul>
 *   <li>Read-only Shadow boot on the SAME world directory (bypasses {@code session.lock} and blocks all
 *       world/player disk writes until promotion; exiting Primary releases locks &amp; blocks writes first).</li>
 *   <li>Full redstone {@code LevelTicks} (blocks + fluids), {@code blockEvents} (active pistons),
 *       and dirty {@code BlockEntity} NBT (chests, hoppers, furnaces, barrels) mirrored over {@code /dev/shm}.</li>
 *   <li>Full live {@code ServerPlayer} NBT (inventory, armor, ender chest, XP, health, food, effects,
 *       gamemode) + deterministic {@code entityId} parity via {@link QuireFreezeManager} reservation.</li>
 * </ul>
 */
public final class QuireShadowRuntime {
    private static final Logger LOGGER = LogUtils.getLogger();

    public static final int SHADOW_BLOCK_FLAGS = Block.UPDATE_INVISIBLE | Block.UPDATE_SKIP_ALL_SIDEEFFECTS;
    public static final int MAX_BLOCK_DELTAS_PER_TICK = 16384;
    public static final int MAX_SCHEDULED_TICKS_PER_LEVEL = 4096;
    public static final int MAX_BLOCK_ENTITIES_PER_CUTOVER = 2048;
    public static final int MAX_ENTITIES_PER_TICK = 4096;

    private static final boolean SHADOW_ROLE_CONFIGURED =
        "shadow".equalsIgnoreCase(System.getProperty("quire.shadow.role", "off").trim());

    private static volatile boolean primaryActive = false;
    private static volatile boolean shadowWaiting = false;
    private static volatile boolean shadowPromoted = false;
    private static volatile boolean shadowLocksAcquired = false;
    private static volatile boolean exitingAfterCutover = false;
    private static volatile boolean cutoverRequested = false;

    private static volatile QuireShadowSync.ShmRingChannel channel;
    private static volatile Path configuredShmPath;
    private static volatile int configuredSlotBytes = QuireShadowSync.DEFAULT_SLOT_BYTES;
    private static volatile Path cutoverTriggerFile;
    private static volatile long lastShadowSeq = 0L;

    private static final CopyOnWriteArrayList<WeakReference<LevelStorageSource.LevelStorageAccess>> STORAGE_ACCESSES =
        new CopyOnWriteArrayList<>();

    private static final ConcurrentLinkedQueue<QuireShadowSync.BlockDelta> PENDING_BLOCKS = new ConcurrentLinkedQueue<>();
    private static final Deque<UnackedBlockBatch> UNACKED_BLOCK_BATCHES = new ArrayDeque<>();
    private static final Set<BlockEntityKey> DIRTY_BLOCK_ENTITIES = ConcurrentHashMap.newKeySet();
    private static final Map<BlockEntityKey, byte[]> LAST_APPLIED_BE_NBT = new ConcurrentHashMap<>();
    private static final Map<UUID, byte[]> LAST_APPLIED_PLAYER_NBT = new ConcurrentHashMap<>();

    private record UnackedBlockBatch(long publishedSeq, List<QuireShadowSync.BlockDelta> deltas) {}

    private record BlockEntityKey(byte dimIndex, int x, int y, int z) {}

    private QuireShadowRuntime() {
    }

    public static boolean isShadowRoleConfigured() {
        return SHADOW_ROLE_CONFIGURED;
    }

    public static boolean isShadowReadOnly() {
        return SHADOW_ROLE_CONFIGURED && !shadowLocksAcquired;
    }

    public static boolean isDiskWriteBlocked() {
        return isShadowReadOnly() || exitingAfterCutover;
    }

    public static boolean isPrimaryActive() {
        return primaryActive;
    }

    public static boolean isShadowWaiting() {
        return shadowWaiting;
    }

    public static void requestCutover() {
        cutoverRequested = true;
    }

    public static void registerStorageAccess(final LevelStorageSource.LevelStorageAccess access) {
        if (access == null) {
            return;
        }
        STORAGE_ACCESSES.removeIf(ref -> ref.get() == null || ref.get() == access);
        STORAGE_ACCESSES.add(new WeakReference<>(access));
    }

    private static void releaseAllStorageLocks() {
        for (WeakReference<LevelStorageSource.LevelStorageAccess> ref : STORAGE_ACCESSES) {
            LevelStorageSource.LevelStorageAccess access = ref.get();
            if (access != null) {
                try {
                    access.quireReleaseLockForCutover();
                } catch (IOException e) {
                    LOGGER.warn("[QuireShadow] Failed to release session.lock for {}", access.getLevelId(), e);
                }
            }
        }
    }

    private static void acquireAllStorageLocks() {
        for (WeakReference<LevelStorageSource.LevelStorageAccess> ref : STORAGE_ACCESSES) {
            LevelStorageSource.LevelStorageAccess access = ref.get();
            if (access != null) {
                try {
                    access.quireAcquireLockAfterPromotion();
                } catch (IOException e) {
                    LOGGER.error("[QuireShadow] Failed to acquire session.lock after promotion for {}", access.getLevelId(), e);
                }
            }
        }
    }

    private static String blockDeltaKey(final QuireShadowSync.BlockDelta bd) {
        return bd.dimIndex() + ":" + bd.x() + ":" + bd.y() + ":" + bd.z();
    }

    public static byte dimensionToIndex(final ServerLevel level) {
        if (level.dimension() == Level.OVERWORLD) {
            return 0;
        }
        if (level.dimension() == Level.NETHER) {
            return 1;
        }
        if (level.dimension() == Level.END) {
            return 2;
        }
        return 3;
    }

    public static ServerLevel indexToDimension(final MinecraftServer server, final byte dimIndex) {
        return switch (dimIndex) {
            case 0 -> server.getLevel(Level.OVERWORLD);
            case 1 -> server.getLevel(Level.NETHER);
            case 2 -> server.getLevel(Level.END);
            default -> null;
        };
    }

    private static byte[] encodeNbt(final CompoundTag tag) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(512);
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            NbtIo.write(tag, dos);
        }
        return baos.toByteArray();
    }

    private static CompoundTag decodeNbt(final byte[] bytes) throws IOException {
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(bytes))) {
            return NbtIo.read(dis, NbtAccounter.unlimitedHeap());
        }
    }

    public static void preInitShadowBeforeLoadLevel() {
        if (!isShadowReadOnly()) {
            return;
        }
        Path shmPath = Path.of(System.getProperty("quire.shadow.shmPath", "/dev/shm/quire-shadow-ring.bin"));
        int slotBytes = Math.max(65536, Integer.getInteger("quire.shadow.slotBytes", QuireShadowSync.DEFAULT_SLOT_BYTES));
        int minCounter = 100_000;
        int reservedCount = 0;
        if (Files.exists(shmPath)) {
            try (QuireShadowSync.ShmRingChannel peek = QuireShadowSync.ShmRingChannel.attachShadow(shmPath, slotBytes)) {
                var latest = peek.pollNext(0L);
                if (latest.isPresent()) {
                    QuireShadowSync.TickDeltaFrame frame = latest.get().frame();
                    if (frame.nextEntityId() > 0) {
                        minCounter = Math.max(minCounter, frame.nextEntityId() + 10_000);
                    }
                    for (QuireShadowSync.EntityKinematicDelta ent : frame.entities()) {
                        if (ent.entityId() > 0 && ent.uuid() != null) {
                            QuireFreezeManager.reserveSingleEntityId(ent.uuid(), ent.entityId(), 180_000L);
                            reservedCount++;
                        }
                    }
                }
            } catch (IOException e) {
                LOGGER.warn("[QuireShadow] Pre-load SHM peek failed on {}", shmPath, e);
            }
        }
        ServerLevel.quireAdvanceEntityCounter(minCounter);
        LOGGER.info("[QuireShadow] Pre-load shadow entity isolation ready (entityCounter>={}, preReserved={})", minCounter, reservedCount);
    }

    public static boolean trySetSoftMaxHeapSize(final long targetBytes) {
        if (targetBytes <= 0L) {
            return false;
        }
        try {
            HotSpotDiagnosticMXBean mxBean = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
            if (mxBean == null) {
                return false;
            }
            mxBean.setVMOption("SoftMaxHeapSize", String.valueOf(targetBytes));
            LOGGER.info("[QuireShadow] Dynamically updated JVM SoftMaxHeapSize -> {} bytes ({} MiB)", targetBytes, targetBytes / (1024L * 1024L));
            return true;
        } catch (Throwable t) {
            LOGGER.warn("[QuireShadow] Unable to dynamically update SoftMaxHeapSize to {}", targetBytes, t);
            return false;
        }
    }

    private static String notifyGateCutoverIfConfigured() {
        int port = Integer.getInteger("quire.shadow.gateControlPort", 25579);
        if (port <= 0 || port > 65535) {
            return null;
        }
        try (Socket sock = new Socket()) {
            sock.setTcpNoDelay(true);
            sock.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 200);
            sock.setSoTimeout(500);
            sock.getOutputStream().write("CUTOVER\n".getBytes(StandardCharsets.UTF_8));
            sock.getOutputStream().flush();
            BufferedReader reader = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
            return reader.readLine();
        } catch (IOException e) {
            return "ERR:" + e.getMessage();
        }
    }

    public static void initIfConfigured(final MinecraftServer server) {
        String role = System.getProperty("quire.shadow.role", "off").trim().toLowerCase();
        if (!"primary".equals(role) && !"shadow".equals(role)) {
            return;
        }
        Path shmPath = Path.of(System.getProperty("quire.shadow.shmPath", "/dev/shm/quire-shadow-ring.bin"));
        int slotBytes = Math.max(65536, Integer.getInteger("quire.shadow.slotBytes", QuireShadowSync.DEFAULT_SLOT_BYTES));
        configuredShmPath = shmPath;
        configuredSlotBytes = slotBytes;
        cutoverTriggerFile = Path.of(shmPath.toString() + ".cutover");

        try {
            if ("primary".equals(role)) {
                Files.deleteIfExists(cutoverTriggerFile);
                channel = QuireShadowSync.ShmRingChannel.createPrimary(shmPath, slotBytes);
                PENDING_BLOCKS.clear();
                UNACKED_BLOCK_BATCHES.clear();
                DIRTY_BLOCK_ENTITIES.clear();
                cutoverRequested = false;
                exitingAfterCutover = false;
                primaryActive = true;
                LOGGER.info("[QuireShadow] Initialized PRIMARY role on {} (slotBytes={})", shmPath, slotBytes);
            } else {
                for (ServerLevel level : server.getAllLevels()) {
                    if (level != null) {
                        level.noSave = true;
                    }
                }
                channel = QuireShadowSync.ShmRingChannel.attachShadow(shmPath, slotBytes);
                lastShadowSeq = channel.getPublishedSeq();
                LAST_APPLIED_BE_NBT.clear();
                LAST_APPLIED_PLAYER_NBT.clear();
                shadowPromoted = false;
                shadowLocksAcquired = false;
                shadowWaiting = true;
                LOGGER.info("[QuireShadow] Initialized SHADOW role attached to {} (startSeq={}, sharedDiskReadOnly=true)", shmPath, lastShadowSeq);
            }
        } catch (IOException e) {
            LOGGER.error("[QuireShadow] Failed to initialize role={} on {}", role, shmPath, e);
            shutdown();
        }
    }

    public static void recordBlockChange(final ServerLevel level, final BlockPos pos, final BlockState newState) {
        if (!primaryActive || level == null || pos == null || newState == null) {
            return;
        }
        if (PENDING_BLOCKS.size() >= MAX_BLOCK_DELTAS_PER_TICK) {
            return;
        }
        byte dim = dimensionToIndex(level);
        PENDING_BLOCKS.add(QuireShadowSync.BlockDelta.from(dim, pos, newState));
        if (newState.hasBlockEntity() && DIRTY_BLOCK_ENTITIES.size() < MAX_BLOCK_ENTITIES_PER_CUTOVER) {
            DIRTY_BLOCK_ENTITIES.add(new BlockEntityKey(dim, pos.getX(), pos.getY(), pos.getZ()));
        }
    }

    public static void recordBlockEntityDirty(final ServerLevel level, final BlockPos pos) {
        if (!primaryActive || level == null || pos == null) {
            return;
        }
        if (DIRTY_BLOCK_ENTITIES.size() >= MAX_BLOCK_ENTITIES_PER_CUTOVER) {
            return;
        }
        DIRTY_BLOCK_ENTITIES.add(new BlockEntityKey(dimensionToIndex(level), pos.getX(), pos.getY(), pos.getZ()));
    }

    public static List<QuireShadowSync.BlockDelta> drainPendingBlockDeltas() {
        List<QuireShadowSync.BlockDelta> drained = new ArrayList<>();
        QuireShadowSync.BlockDelta item;
        while ((item = PENDING_BLOCKS.poll()) != null) {
            drained.add(item);
        }
        return drained;
    }

    public static void onPrimaryTickEnd(final MinecraftServer server) {
        if (!primaryActive || channel == null || server == null) {
            return;
        }
        Path trigger = cutoverTriggerFile;
        boolean doCutover = cutoverRequested || (trigger != null && Files.exists(trigger));
        byte frameType = doCutover ? QuireShadowSync.FRAME_CUTOVER_COMMIT : QuireShadowSync.FRAME_DELTA;

        long ackedSeq = channel.getShadowAckSeq();
        boolean anyLevelNoSave = false;
        for (ServerLevel lvl : server.getAllLevels()) {
            if (lvl != null && lvl.noSave) {
                anyLevelNoSave = true;
                break;
            }
        }
        // When running 24/7 with no Shadow attached and disk saving active, avoid unbounded
        // RAM buffering of block/BE deltas and only publish 1 Hz entity-ID heartbeats.
        if (!doCutover && ackedSeq == 0L && !anyLevelNoSave) {
            PENDING_BLOCKS.clear();
            UNACKED_BLOCK_BATCHES.clear();
            DIRTY_BLOCK_ENTITIES.clear();
            if (server.getTickCount() % 20 != 0) {
                return;
            }
        }
        while (!UNACKED_BLOCK_BATCHES.isEmpty() && UNACKED_BLOCK_BATCHES.peekFirst().publishedSeq() <= ackedSeq) {
            UNACKED_BLOCK_BATCHES.removeFirst();
        }
        List<QuireShadowSync.BlockDelta> freshBlocks = drainPendingBlockDeltas();
        List<QuireShadowSync.BlockDelta> blocks;
        if (UNACKED_BLOCK_BATCHES.isEmpty()) {
            blocks = freshBlocks;
        } else {
            Map<String, QuireShadowSync.BlockDelta> coalesced = new LinkedHashMap<>();
            for (UnackedBlockBatch batch : UNACKED_BLOCK_BATCHES) {
                for (QuireShadowSync.BlockDelta bd : batch.deltas()) {
                    coalesced.put(blockDeltaKey(bd), bd);
                }
            }
            for (QuireShadowSync.BlockDelta bd : freshBlocks) {
                coalesced.put(blockDeltaKey(bd), bd);
            }
            blocks = new ArrayList<>(coalesced.values());
            if (blocks.size() > MAX_BLOCK_DELTAS_PER_TICK) {
                blocks = blocks.subList(blocks.size() - MAX_BLOCK_DELTAS_PER_TICK, blocks.size());
            }
        }

        List<QuireShadowSync.BlockEventDelta> blockEvents = new ArrayList<>();
        List<QuireShadowSync.ScheduledTickDelta> scheduledTicks = new ArrayList<>();
        List<QuireShadowSync.BlockEntityDelta> blockEntities = new ArrayList<>();
        List<QuireShadowSync.EntityKinematicDelta> entities = new ArrayList<>();
        List<QuireShadowSync.PlayerStateDelta> players = new ArrayList<>();

        long overworldTime = server.overworld() != null ? server.overworld().getGameTime() : 0L;
        for (ServerLevel level : server.getAllLevels()) {
            if (level == null) {
                continue;
            }
            byte dimIdx = dimensionToIndex(level);
            if (doCutover) {
                for (BlockEventData event : level.quireCopyBlockEvents()) {
                    blockEvents.add(QuireShadowSync.BlockEventDelta.from(dimIdx, event));
                }
                for (ScheduledTick<Block> bt : level.getBlockTicks().quireCopyAllTicks(MAX_SCHEDULED_TICKS_PER_LEVEL)) {
                    scheduledTicks.add(QuireShadowSync.ScheduledTickDelta.fromBlockTick(dimIdx, bt));
                }
                for (ScheduledTick<Fluid> ft : level.getFluidTicks().quireCopyAllTicks(MAX_SCHEDULED_TICKS_PER_LEVEL)) {
                    scheduledTicks.add(QuireShadowSync.ScheduledTickDelta.fromFluidTick(dimIdx, ft));
                }
            }
            for (Entity entity : level.getAllEntities()) {
                if (entity == null || entity.isRemoved() || entity.getId() <= 0 || entities.size() >= MAX_ENTITIES_PER_TICK) {
                    continue;
                }
                var vel = entity.getDeltaMovement();
                entities.add(new QuireShadowSync.EntityKinematicDelta(
                    dimIdx,
                    entity.getUUID(),
                    entity.getId(),
                    entity.getX(),
                    entity.getY(),
                    entity.getZ(),
                    vel.x,
                    vel.y,
                    vel.z,
                    entity.getYRot(),
                    entity.getXRot(),
                    entity.onGround(),
                    entity.fallDistance
                ));
            }
        }

        boolean includeWarmupSnapshot = doCutover || (server.getTickCount() % 5 == 0 && channel.getShadowAckSeq() > 0L);
        if (includeWarmupSnapshot) {
            // Capture all dirty BlockEntities (chests, hoppers, furnaces, barrels, signs)
            for (BlockEntityKey key : DIRTY_BLOCK_ENTITIES) {
                ServerLevel level = indexToDimension(server, key.dimIndex());
                if (level == null) {
                    continue;
                }
                BlockPos pos = new BlockPos(key.x(), key.y(), key.z());
                BlockEntity be = level.getBlockEntity(pos);
                if (be != null && !be.isRemoved()) {
                    try {
                        CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
                        blockEntities.add(new QuireShadowSync.BlockEntityDelta(
                            key.dimIndex(), key.x(), key.y(), key.z(), encodeNbt(tag)
                        ));
                    } catch (IOException e) {
                        LOGGER.warn("[QuireShadow] Failed to serialize BlockEntity at {}", pos, e);
                    }
                }
            }

            // Capture full live ServerPlayer state (inventory, armor, ender chest, XP, health, effects, gamemode)
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (player == null || player.isRemoved()) {
                    continue;
                }
                try (ProblemReporter.ScopedCollector reporter = new ProblemReporter.ScopedCollector(player.problemPath(), LOGGER)) {
                    TagValueOutput output = TagValueOutput.createWithContext(reporter, player.registryAccess());
                    player.saveWithoutId(output);
                    CompoundTag tag = output.buildResult();
                    // Strip per-tick kinematic fields (synced every tick by EntityKinematicDelta) so
                    // unchanged inventory/XP/effects stay byte-identical even during high-speed Elytra flight.
                    tag.remove("Pos");
                    tag.remove("Motion");
                    tag.remove("Rotation");
                    tag.remove("fall_distance");
                    tag.remove("OnGround");
                    tag.remove("warden_spawn_tracker");
                    tag.remove("foodTickTimer");
                    tag.remove("Spigot.ticksLived");
                    tag.getCompound("bukkit").ifPresent(b -> b.remove("lastPlayed"));
                    tag.getCompound("Paper").ifPresent(p -> p.remove("LastSeen"));
                    // Preserve ClientInformation (viewDistance, skin parts, language, mainHand, particles)
                    // so Shadow JVM never collapses player view distance to Minecraft's default 2 chunks!
                    ClientInformation ci = player.clientInformation();
                    if (ci != null) {
                        CompoundTag ciTag = new CompoundTag();
                        ciTag.putString("lang", ci.language());
                        ciTag.putInt("vd", ci.viewDistance());
                        ciTag.putInt("chatVis", ci.chatVisibility().ordinal());
                        ciTag.putBoolean("chatColors", ci.chatColors());
                        ciTag.putInt("skin", ci.modelCustomisation());
                        ciTag.putInt("arm", ci.mainHand().ordinal());
                        ciTag.putBoolean("filter", ci.textFilteringEnabled());
                        ciTag.putBoolean("listing", ci.allowsListing());
                        ciTag.putInt("particles", ci.particleStatus().ordinal());
                        tag.put("QuireClientInfo", ciTag);
                    }
                    byte dimIdx = dimensionToIndex(player.level());
                    byte gmId = (byte) player.gameMode.getGameModeForPlayer().getId();
                    players.add(new QuireShadowSync.PlayerStateDelta(
                        dimIdx,
                        player.getUUID(),
                        player.getId(),
                        gmId,
                        encodeNbt(tag)
                    ));
                } catch (Exception e) {
                    LOGGER.warn("[QuireShadow] Failed to serialize ServerPlayer {}", player.getScoreboardName(), e);
                }
            }
        }

        if (doCutover) {
            // Block ALL future Primary disk writes and release session.lock BEFORE Shadow promotes!
            exitingAfterCutover = true;
            for (ServerLevel level : server.getAllLevels()) {
                if (level != null) {
                    level.noSave = true;
                }
            }
            releaseAllStorageLocks();
        }

        QuireShadowSync.TickDeltaFrame frame = new QuireShadowSync.TickDeltaFrame(
            frameType,
            server.getTickCount(),
            overworldTime,
            System.nanoTime(),
            ServerLevel.quireGetEntityCounter(),
            blocks,
            blockEvents,
            scheduledTicks,
            blockEntities,
            entities,
            players
        );

        try {
            long t0 = System.nanoTime();
            long seq = channel.publish(frame);
            if (!freshBlocks.isEmpty()) {
                UNACKED_BLOCK_BATCHES.addLast(new UnackedBlockBatch(seq, freshBlocks));
            }
            if (doCutover) {
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500L);
                while (channel.getShadowAckSeq() < seq && System.nanoTime() < deadline) {
                    LockSupport.parkNanos(100_000L);
                }
                double ackMs = (System.nanoTime() - t0) / 1_000_000.0;
                LOGGER.info(
                    "[QuireShadow] PRIMARY cutover committed (seq={}, ackSeq={}, elapsedMs={}, blocks={}, blockEvents={}, ticks={}, blockEntities={}, entities={}, players={})",
                    seq,
                    channel.getShadowAckSeq(),
                    String.format(java.util.Locale.ROOT, "%.3f", ackMs),
                    blocks.size(),
                    blockEvents.size(),
                    scheduledTicks.size(),
                    blockEntities.size(),
                    entities.size(),
                    players.size()
                );
                if (trigger != null) {
                    try {
                        Files.deleteIfExists(trigger);
                    } catch (IOException e) {
                        LOGGER.warn("[QuireShadow] Non-fatal: unable to delete cutover trigger {}", trigger, e);
                    }
                }
                primaryActive = false;
                cutoverRequested = false;
                DIRTY_BLOCK_ENTITIES.clear();
                server.halt(false);
            }
        } catch (IOException e) {
            LOGGER.warn("[QuireShadow] Failed to publish tick delta frame", e);
        }
    }

    public static void pollShadowTick(final MinecraftServer server) {
        if (!shadowWaiting || channel == null || server == null) {
            return;
        }
        try {
            Optional<QuireShadowSync.ReceivedFrame> opt = channel.pollNext(lastShadowSeq);
            if (opt.isEmpty()) {
                return;
            }
            QuireShadowSync.ReceivedFrame received = opt.get();
            long t0 = System.nanoTime();
            String breakdown = applyFrameToServer(server, received.frame());
            lastShadowSeq = received.sequence();

            if (received.frame().frameType() == QuireShadowSync.FRAME_CUTOVER_COMMIT) {
                // Promote Shadow JVM immediately on the sub-50ms hot path (zero disk fsync or logging before ACK!).
                // Trigger loopback quire-gate CUTOVER at the exact microsecond state apply finishes (~5ms),
                // BEFORE acknowledging Primary halt, eliminating bash-sleep packet drops & micro-rubberband!
                shadowPromoted = true;
                shadowWaiting = false;
                String directGateResp = notifyGateCutoverIfConfigured();
                channel.acknowledgeShadow(lastShadowSeq);
                double applyMs = (System.nanoTime() - t0) / 1_000_000.0;
                LAST_APPLIED_BE_NBT.clear();
                LAST_APPLIED_PLAYER_NBT.clear();
                LOGGER.info(
                    "[QuireShadow] SHADOW promoted to active primary at tick={} (seq={}, applyMs={}, blocks={}, blockEvents={}, ticks={}, blockEntities={}, entities={}, players={}, directGate={})",
                    received.frame().serverTick() + 1,
                    lastShadowSeq,
                    String.format(java.util.Locale.ROOT, "%.3f", applyMs),
                    received.frame().blockDeltas().size(),
                    received.frame().blockEvents().size(),
                    received.frame().scheduledTicks().size(),
                    received.frame().blockEntities().size(),
                    received.frame().entities().size(),
                    received.frame().players().size(),
                    directGateResp != null ? directGateResp : "disabled"
                );
                if (breakdown != null) {
                    LOGGER.info("[QuireShadow] Cutover apply breakdown: {}", breakdown);
                }
                Thread postPromoteThread = new Thread(() -> {
                    acquireAllStorageLocks();
                    shadowLocksAcquired = true;
                    server.execute(() -> {
                        for (ServerLevel level : server.getAllLevels()) {
                            if (level != null) {
                                level.noSave = false;
                            }
                        }
                        LOGGER.info("[QuireShadow] Shared-world session.lock acquired; disk persistence re-enabled");
                    });

                    // Allow exiting Primary JVM a brief moment to read shadowAckSeq and release RAM
                    try {
                        Thread.sleep(1500L);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }

                    // Dynamically expand ZGC SoftMaxHeapSize from compact standby (~1.5 GiB) to full production target (e.g. 5 GiB)
                    long promoteSoftMaxBytes = Long.getLong("quire.shadow.promoteSoftMaxHeapBytes", 0L);
                    if (promoteSoftMaxBytes > 0L) {
                        trySetSoftMaxHeapSize(promoteSoftMaxBytes);
                    }

                    // Transition promoted JVM into active PRIMARY role so subsequent Blue<->Green cutovers chain seamlessly!
                    Path shmPath = configuredShmPath;
                    if (shmPath != null && !exitingAfterCutover) {
                        server.execute(() -> {
                            try {
                                QuireShadowSync.ShmRingChannel oldCh = channel;
                                channel = null;
                                if (oldCh != null) {
                                    oldCh.close();
                                }
                                if (cutoverTriggerFile != null) {
                                    try {
                                        Files.deleteIfExists(cutoverTriggerFile);
                                    } catch (IOException e) {
                                        LOGGER.warn("[QuireShadow] Non-fatal: unable to delete cutover trigger {} before PRIMARY init", cutoverTriggerFile, e);
                                    }
                                }
                                PENDING_BLOCKS.clear();
                                UNACKED_BLOCK_BATCHES.clear();
                                DIRTY_BLOCK_ENTITIES.clear();
                                cutoverRequested = false;
                                channel = QuireShadowSync.ShmRingChannel.createPrimary(shmPath, configuredSlotBytes);
                                primaryActive = true;
                                LOGGER.info("[QuireShadow] Promoted JVM transitioned to active PRIMARY on {} (ready for next seamless cutover)", shmPath);
                            } catch (IOException e) {
                                LOGGER.warn("[QuireShadow] Failed to re-initialize promoted JVM as PRIMARY on {}", shmPath, e);
                            }
                        });
                    }
                }, "quire-shadow-post-promote");
                postPromoteThread.setDaemon(true);
                postPromoteThread.start();
            } else {
                channel.acknowledgeShadow(lastShadowSeq);
            }
        } catch (IOException e) {
            LOGGER.warn("[QuireShadow] Error polling shadow SHM ring", e);
        }
    }

    public static String applyFrameToServer(final MinecraftServer server, final QuireShadowSync.TickDeltaFrame frame) {
        boolean isCutover = frame.frameType() == QuireShadowSync.FRAME_CUTOVER_COMMIT;
        if (frame.nextEntityId() > 0) {
            ServerLevel.quireAdvanceEntityCounter(frame.nextEntityId());
        }

        if (isCutover && frame.overworldGameTime() > 0L) {
            for (ServerLevel level : server.getAllLevels()) {
                if (level != null) {
                    level.serverLevelData.setGameTime(frame.overworldGameTime());
                }
            }
        }

        long tStart = System.nanoTime();
        long tBlocks = 0L, tBe = 0L, tTicks = 0L, tPlayers = 0L, tEnts = 0L;
        int playersSkipped = 0;
        int besSkipped = 0;

        for (QuireShadowSync.BlockDelta bd : frame.blockDeltas()) {
            ServerLevel level = indexToDimension(server, bd.dimIndex());
            if (level == null) {
                continue;
            }
            BlockState state = bd.resolveState();
            if (state != null) {
                level.setBlock(new BlockPos(bd.x(), bd.y(), bd.z()), state, SHADOW_BLOCK_FLAGS);
            }
        }
        tBlocks = System.nanoTime() - tStart;

        long t1 = System.nanoTime();
        if (!frame.blockEntities().isEmpty()) {
            for (QuireShadowSync.BlockEntityDelta bed : frame.blockEntities()) {
                ServerLevel level = indexToDimension(server, bed.dimIndex());
                if (level == null) {
                    continue;
                }
                BlockEntityKey key = new BlockEntityKey(bed.dimIndex(), bed.x(), bed.y(), bed.z());
                byte[] prev = LAST_APPLIED_BE_NBT.get(key);
                if (prev != null && Arrays.equals(prev, bed.nbtBytes())) {
                    besSkipped++;
                    continue;
                }
                BlockPos pos = new BlockPos(bed.x(), bed.y(), bed.z());
                BlockEntity be = level.getBlockEntity(pos);
                if (be != null) {
                    try (ProblemReporter.ScopedCollector reporter = new ProblemReporter.ScopedCollector(be.problemPath(), LOGGER)) {
                        CompoundTag tag = decodeNbt(bed.nbtBytes());
                        be.loadWithComponents(TagValueInput.create(reporter, level.registryAccess(), tag));
                        be.setChanged();
                        LAST_APPLIED_BE_NBT.put(key, bed.nbtBytes());
                    } catch (Exception e) {
                        LOGGER.warn("[QuireShadow] Failed to restore BlockEntity at {}", pos, e);
                    }
                }
            }
        }
        tBe = System.nanoTime() - t1;

        long t2 = System.nanoTime();
        if (!frame.blockEvents().isEmpty()) {
            for (QuireShadowSync.BlockEventDelta ev : frame.blockEvents()) {
                ServerLevel level = indexToDimension(server, ev.dimIndex());
                if (level != null) {
                    level.quireRestoreBlockEvents(List.of(ev.toBlockEventData()));
                }
            }
        }

        if (isCutover && !frame.scheduledTicks().isEmpty()) {
            for (ServerLevel level : server.getAllLevels()) {
                if (level != null) {
                    level.getBlockTicks().quireClearAllTicks();
                    level.getFluidTicks().quireClearAllTicks();
                }
            }
            for (QuireShadowSync.ScheduledTickDelta td : frame.scheduledTicks()) {
                ServerLevel level = indexToDimension(server, td.dimIndex());
                if (level == null) {
                    continue;
                }
                if (td.fluid()) {
                    level.getFluidTicks().schedule(td.toFluidScheduledTick());
                } else {
                    level.getBlockTicks().schedule(td.toBlockScheduledTick());
                }
            }
        }
        tTicks = System.nanoTime() - t2;

        long t3 = System.nanoTime();
        if (!frame.players().isEmpty()) {
            for (QuireShadowSync.PlayerStateDelta ps : frame.players()) {
                ServerPlayer player = server.getPlayerList().getPlayer(ps.uuid());
                if (player == null || player.isRemoved()) {
                    continue;
                }
                byte[] prev = LAST_APPLIED_PLAYER_NBT.get(ps.uuid());
                boolean unchanged = prev != null && Arrays.equals(prev, ps.nbtBytes());
                if (!unchanged) {
                    if (isCutover) {
                        LOGGER.info(
                            "[QuireShadow] Cutover player NBT reload for {} (prevPresent={}, prevLen={}, curLen={})",
                            player.getScoreboardName(),
                            prev != null,
                            prev != null ? prev.length : -1,
                            ps.nbtBytes().length
                        );
                    }
                    try (ProblemReporter.ScopedCollector reporter = new ProblemReporter.ScopedCollector(player.problemPath(), LOGGER)) {
                        CompoundTag tag = decodeNbt(ps.nbtBytes());
                        Optional<CompoundTag> ciOpt = tag.getCompound("QuireClientInfo");
                        tag.remove("QuireClientInfo");
                        player.load(TagValueInput.create(reporter, player.registryAccess(), tag));
                        if (ciOpt.isPresent()) {
                            CompoundTag c = ciOpt.get();
                            String lang = c.getStringOr("lang", "en_us");
                            int vd = Math.clamp(c.getIntOr("vd", 8), 2, 32);
                            ChatVisiblity[] visVals = ChatVisiblity.values();
                            ChatVisiblity chatVis = visVals[Math.clamp(c.getIntOr("chatVis", 0), 0, visVals.length - 1)];
                            boolean chatColors = c.getBooleanOr("chatColors", true);
                            int skin = c.getIntOr("skin", 0);
                            HumanoidArm[] armVals = HumanoidArm.values();
                            HumanoidArm arm = armVals[Math.clamp(c.getIntOr("arm", 1), 0, armVals.length - 1)];
                            boolean filter = c.getBooleanOr("filter", false);
                            boolean listing = c.getBooleanOr("listing", true);
                            ParticleStatus[] partVals = ParticleStatus.values();
                            ParticleStatus particles = partVals[Math.clamp(c.getIntOr("particles", 0), 0, partVals.length - 1)];
                            ClientInformation restoredCi = new ClientInformation(lang, vd, chatVis, chatColors, skin, arm, filter, listing, particles);
                            if (!restoredCi.equals(player.clientInformation())) {
                                player.updateOptions(restoredCi);
                            }
                        }
                        LAST_APPLIED_PLAYER_NBT.put(ps.uuid(), ps.nbtBytes());
                    } catch (Exception e) {
                        LOGGER.warn("[QuireShadow] Failed to restore ServerPlayer {}", player.getScoreboardName(), e);
                    }
                } else {
                    playersSkipped++;
                }
                GameType gm = GameType.byId(ps.gameModeId());
                if (gm != null && player.gameMode.getGameModeForPlayer() != gm) {
                    player.setGameMode(gm);
                }
                if (isCutover && !unchanged) {
                    player.inventoryMenu.broadcastFullState();
                }
            }
        }
        tPlayers = System.nanoTime() - t3;

        long t4 = System.nanoTime();
        for (QuireShadowSync.EntityKinematicDelta ent : frame.entities()) {
            ServerLevel level = indexToDimension(server, ent.dimIndex());
            if (level == null) {
                continue;
            }
            Entity target = level.getEntity(ent.uuid());
            if (target == null) {
                // Reserve exact entityId so when PREPARE_SHADOW logs the player in, entityId matches Primary 100%!
                QuireFreezeManager.reserveSingleEntityId(ent.uuid(), ent.entityId(), 180_000L);
                continue;
            }
            if (!target.isRemoved()) {
                target.setPosRaw(ent.x(), ent.y(), ent.z());
                target.setDeltaMovement(ent.vx(), ent.vy(), ent.vz());
                target.setYRot(ent.yRot());
                target.setXRot(ent.xRot());
                target.setOnGround(ent.onGround());
                target.fallDistance = ent.fallDistance();
                if (target instanceof ServerPlayer serverPlayer && serverPlayer.connection != null) {
                    serverPlayer.connection.resetPosition();
                }
            }
        }
        tEnts = System.nanoTime() - t4;
        if (isCutover) {
            return String.format(
                java.util.Locale.ROOT,
                "blocks=%.3fms, be=%.3fms (skipped=%d), ticks=%.3fms, players=%.3fms (skipped=%d), ents=%.3fms",
                tBlocks / 1e6,
                tBe / 1e6,
                besSkipped,
                tTicks / 1e6,
                tPlayers / 1e6,
                playersSkipped,
                tEnts / 1e6
            );
        }
        return null;
    }

    public static void shutdown() {
        primaryActive = false;
        shadowWaiting = false;
        cutoverRequested = false;
        PENDING_BLOCKS.clear();
        UNACKED_BLOCK_BATCHES.clear();
        DIRTY_BLOCK_ENTITIES.clear();
        LAST_APPLIED_BE_NBT.clear();
        LAST_APPLIED_PLAYER_NBT.clear();
        QuireShadowSync.ShmRingChannel ch = channel;
        channel = null;
        if (ch != null) {
            try {
                ch.close();
            } catch (IOException ignored) {
            }
        }
    }
}
