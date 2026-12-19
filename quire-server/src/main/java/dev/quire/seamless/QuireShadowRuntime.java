package dev.quire.seamless;

import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.slf4j.Logger;

/**
 * Quire Shadow-Sync Phase C: Live Primary &amp; Shadow engine runtime integration.
 *
 * <p>Controlled via JVM properties (completely off by default with ~0.3ns branch overhead):
 * <ul>
 *   <li>{@code -Dquire.shadow.role=primary|shadow}</li>
 *   <li>{@code -Dquire.shadow.shmPath=/dev/shm/quire-shadow-ring.bin}</li>
 *   <li>{@code -Dquire.shadow.slotBytes=4194304}</li>
 * </ul>
 */
public final class QuireShadowRuntime {
    private static final Logger LOGGER = LogUtils.getLogger();

    public static final int SHADOW_BLOCK_FLAGS = Block.UPDATE_INVISIBLE | Block.UPDATE_SKIP_ALL_SIDEEFFECTS;
    public static final int MAX_BLOCK_DELTAS_PER_TICK = 16384;
    public static final int MAX_ENTITIES_PER_TICK = 4096;

    private static volatile boolean primaryActive = false;
    private static volatile boolean shadowWaiting = false;
    private static volatile boolean cutoverRequested = false;

    private static volatile QuireShadowSync.ShmRingChannel channel;
    private static volatile Path cutoverTriggerFile;
    private static volatile long lastShadowSeq = 0L;

    private static final ConcurrentLinkedQueue<QuireShadowSync.BlockDelta> PENDING_BLOCKS = new ConcurrentLinkedQueue<>();
    private static final Deque<UnackedBlockBatch> UNACKED_BLOCK_BATCHES = new ArrayDeque<>();

    private record UnackedBlockBatch(long publishedSeq, List<QuireShadowSync.BlockDelta> deltas) {}

    private static String blockDeltaKey(final QuireShadowSync.BlockDelta bd) {
        return bd.dimIndex() + ":" + bd.x() + ":" + bd.y() + ":" + bd.z();
    }

    private QuireShadowRuntime() {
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

    public static void initIfConfigured(final MinecraftServer server) {
        String role = System.getProperty("quire.shadow.role", "off").trim().toLowerCase();
        if (!"primary".equals(role) && !"shadow".equals(role)) {
            return;
        }
        Path shmPath = Path.of(System.getProperty("quire.shadow.shmPath", "/dev/shm/quire-shadow-ring.bin"));
        int slotBytes = Math.max(65536, Integer.getInteger("quire.shadow.slotBytes", QuireShadowSync.DEFAULT_SLOT_BYTES));
        cutoverTriggerFile = Path.of(shmPath.toString() + ".cutover");

        try {
            if ("primary".equals(role)) {
                Files.deleteIfExists(cutoverTriggerFile);
                channel = QuireShadowSync.ShmRingChannel.createPrimary(shmPath, slotBytes);
                PENDING_BLOCKS.clear();
                UNACKED_BLOCK_BATCHES.clear();
                cutoverRequested = false;
                primaryActive = true;
                LOGGER.info("[QuireShadow] Initialized PRIMARY role on {} (slotBytes={})", shmPath, slotBytes);
            } else {
                channel = QuireShadowSync.ShmRingChannel.attachShadow(shmPath, slotBytes);
                lastShadowSeq = channel.getPublishedSeq();
                shadowWaiting = true;
                LOGGER.info("[QuireShadow] Initialized SHADOW role attached to {} (startSeq={})", shmPath, lastShadowSeq);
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
        PENDING_BLOCKS.add(QuireShadowSync.BlockDelta.from(dimensionToIndex(level), pos, newState));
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
        List<QuireShadowSync.EntityKinematicDelta> entities = new ArrayList<>();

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

        QuireShadowSync.TickDeltaFrame frame = new QuireShadowSync.TickDeltaFrame(
            frameType,
            server.getTickCount(),
            overworldTime,
            System.nanoTime(),
            ServerLevel.quireGetEntityCounter(),
            blocks,
            blockEvents,
            List.of(),
            List.of(),
            entities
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
                    Thread.onSpinWait();
                }
                double ackMs = (System.nanoTime() - t0) / 1_000_000.0;
                LOGGER.info(
                    "[QuireShadow] PRIMARY cutover committed (seq={}, ackSeq={}, elapsedMs={}, blocks={}, blockEvents={}, entities={})",
                    seq,
                    channel.getShadowAckSeq(),
                    String.format(java.util.Locale.ROOT, "%.3f", ackMs),
                    blocks.size(),
                    blockEvents.size(),
                    entities.size()
                );
                // Prevent old primary from overwriting chunks that Shadow JVM is now ticking!
                for (ServerLevel level : server.getAllLevels()) {
                    if (level != null) {
                        level.noSave = true;
                    }
                }
                if (trigger != null) {
                    Files.deleteIfExists(trigger);
                }
                primaryActive = false;
                cutoverRequested = false;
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
            applyFrameToServer(server, received.frame());
            lastShadowSeq = received.sequence();
            channel.acknowledgeShadow(lastShadowSeq);

            if (received.frame().frameType() == QuireShadowSync.FRAME_CUTOVER_COMMIT) {
                double applyMs = (System.nanoTime() - t0) / 1_000_000.0;
                shadowWaiting = false;
                LOGGER.info(
                    "[QuireShadow] SHADOW promoted to active primary at tick={} (seq={}, applyMs={}, blocks={}, blockEvents={}, entities={})",
                    received.frame().serverTick() + 1,
                    lastShadowSeq,
                    String.format(java.util.Locale.ROOT, "%.3f", applyMs),
                    received.frame().blockDeltas().size(),
                    received.frame().blockEvents().size(),
                    received.frame().entities().size()
                );
            }
        } catch (IOException e) {
            LOGGER.warn("[QuireShadow] Error polling shadow SHM ring", e);
        }
    }

    public static void applyFrameToServer(final MinecraftServer server, final QuireShadowSync.TickDeltaFrame frame) {
        if (frame.nextEntityId() > 0) {
            ServerLevel.quireAdvanceEntityCounter(frame.nextEntityId());
        }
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
        if (!frame.blockEvents().isEmpty()) {
            for (QuireShadowSync.BlockEventDelta ev : frame.blockEvents()) {
                ServerLevel level = indexToDimension(server, ev.dimIndex());
                if (level != null) {
                    level.quireRestoreBlockEvents(List.of(ev.toBlockEventData()));
                }
            }
        }
        for (QuireShadowSync.EntityKinematicDelta ent : frame.entities()) {
            ServerLevel level = indexToDimension(server, ent.dimIndex());
            if (level == null) {
                continue;
            }
            Entity target = level.getEntity(ent.entityId());
            if (target == null) {
                target = level.getEntity(ent.uuid());
            }
            if (target != null && !target.isRemoved()) {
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
    }

    public static void shutdown() {
        primaryActive = false;
        shadowWaiting = false;
        cutoverRequested = false;
        PENDING_BLOCKS.clear();
        UNACKED_BLOCK_BATCHES.clear();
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
