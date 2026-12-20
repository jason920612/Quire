package dev.quire.seamless;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.zip.CRC32;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;

/**
 * Quire Shadow-Sync Phase B: Lock-free shared-memory ({@code /dev/shm}) live world & redstone
 * tick-delta replication transport for sub-50ms (&lt;1 tick) Primary -&gt; Shadow JVM hot cutover.
 *
 * <p>Memory layout (double-buffered, zero-syscall read/write via {@link MappedByteBuffer}):
 * <pre>
 *   [0..63]    Control header (64 bytes, 8-byte aligned VarHandle acquire/release fields):
 *              0:  int  magic (0x51534857 "QSHW")
 *              4:  int  version (1)
 *              8:  long publishedSeq     (monotonically incremented by Primary after slot write)
 *              16: long cutoverCommitSeq (non-zero when Primary commits Tick T -> Shadow takes Tick T+1)
 *              24: long shadowAckSeq     (written by Shadow after verifying & applying frame)
 *              32: long primaryEpochNanos
 *   [64..]     Slot 0 (SLOT_SIZE bytes)
 *   [64+S..]   Slot 1 (SLOT_SIZE bytes)
 * </pre>
 * Each slot header stores {@code (long seq, int payloadLen, int crc32)} followed by the compact
 * binary {@link TickDeltaFrame} payload.
 */
public final class QuireShadowSync {
    public static final int MAGIC = 0x51534857; // "QSHW"
    public static final int VERSION = 1;
    public static final int HEADER_BYTES = 64;
    public static final int SLOT_META_BYTES = 16; // seq(8) + len(4) + crc32(4)
    public static final int DEFAULT_SLOT_BYTES = 4 * 1024 * 1024; // 4 MiB per slot (8 MiB total in /dev/shm)

    public static final byte FRAME_DELTA = 0;
    public static final byte FRAME_CUTOVER_COMMIT = 1;

    private static final VarHandle LONG_BE = MethodHandles.byteBufferViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);

    private QuireShadowSync() {
    }

    public record BlockDelta(byte dimIndex, int x, int y, int z, int blockStateId) {
        public static BlockDelta from(final byte dimIndex, final BlockPos pos, final BlockState state) {
            return new BlockDelta(dimIndex, pos.getX(), pos.getY(), pos.getZ(), Block.BLOCK_STATE_REGISTRY.getId(state));
        }

        public BlockState resolveState() {
            return Block.BLOCK_STATE_REGISTRY.byId(this.blockStateId);
        }
    }

    public record BlockEventDelta(byte dimIndex, int x, int y, int z, int blockId, int paramA, int paramB) {
        public static BlockEventDelta from(final byte dimIndex, final BlockEventData data) {
            return new BlockEventDelta(
                dimIndex,
                data.pos().getX(),
                data.pos().getY(),
                data.pos().getZ(),
                BuiltInRegistries.BLOCK.getId(data.block()),
                data.paramA(),
                data.paramB()
            );
        }

        public BlockEventData toBlockEventData() {
            return new BlockEventData(
                new BlockPos(this.x, this.y, this.z),
                BuiltInRegistries.BLOCK.byId(this.blockId),
                this.paramA,
                this.paramB
            );
        }
    }

    public record ScheduledTickDelta(
        byte dimIndex,
        boolean fluid,
        int x,
        int y,
        int z,
        int registryId,
        long triggerTick,
        byte priorityValue,
        long subTickOrder
    ) {
        public static ScheduledTickDelta fromBlockTick(final byte dimIndex, final ScheduledTick<Block> tick) {
            return new ScheduledTickDelta(
                dimIndex,
                false,
                tick.pos().getX(),
                tick.pos().getY(),
                tick.pos().getZ(),
                BuiltInRegistries.BLOCK.getId(tick.type()),
                tick.triggerTick(),
                (byte) tick.priority().getValue(),
                tick.subTickOrder()
            );
        }

        public ScheduledTick<Block> toBlockScheduledTick() {
            return new ScheduledTick<>(
                BuiltInRegistries.BLOCK.byId(this.registryId),
                new BlockPos(this.x, this.y, this.z),
                this.triggerTick,
                TickPriority.byValue(this.priorityValue),
                this.subTickOrder
            );
        }

        public static ScheduledTickDelta fromFluidTick(final byte dimIndex, final ScheduledTick<Fluid> tick) {
            return new ScheduledTickDelta(
                dimIndex,
                true,
                tick.pos().getX(),
                tick.pos().getY(),
                tick.pos().getZ(),
                BuiltInRegistries.FLUID.getId(tick.type()),
                tick.triggerTick(),
                (byte) tick.priority().getValue(),
                tick.subTickOrder()
            );
        }

        public ScheduledTick<Fluid> toFluidScheduledTick() {
            return new ScheduledTick<>(
                BuiltInRegistries.FLUID.byId(this.registryId),
                new BlockPos(this.x, this.y, this.z),
                this.triggerTick,
                TickPriority.byValue(this.priorityValue),
                this.subTickOrder
            );
        }
    }

    public record BlockEntityDelta(byte dimIndex, int x, int y, int z, byte[] nbtBytes) {
    }

    public record PlayerStateDelta(byte dimIndex, UUID uuid, int entityId, byte gameModeId, byte[] nbtBytes) {
    }

    public record EntityKinematicDelta(
        byte dimIndex,
        UUID uuid,
        int entityId,
        double x,
        double y,
        double z,
        double vx,
        double vy,
        double vz,
        float yRot,
        float xRot,
        boolean onGround,
        double fallDistance
    ) {
    }

    public record TickDeltaFrame(
        byte frameType,
        long serverTick,
        long overworldGameTime,
        long writtenAtNanos,
        int nextEntityId,
        List<BlockDelta> blockDeltas,
        List<BlockEventDelta> blockEvents,
        List<ScheduledTickDelta> scheduledTicks,
        List<BlockEntityDelta> blockEntities,
        List<EntityKinematicDelta> entities,
        List<PlayerStateDelta> players
    ) {
        public TickDeltaFrame(
            final byte frameType,
            final long serverTick,
            final long overworldGameTime,
            final long writtenAtNanos,
            final int nextEntityId,
            final List<BlockDelta> blockDeltas,
            final List<BlockEventDelta> blockEvents,
            final List<ScheduledTickDelta> scheduledTicks,
            final List<BlockEntityDelta> blockEntities,
            final List<EntityKinematicDelta> entities
        ) {
            this(
                frameType,
                serverTick,
                overworldGameTime,
                writtenAtNanos,
                nextEntityId,
                blockDeltas,
                blockEvents,
                scheduledTicks,
                blockEntities,
                entities,
                List.of()
            );
        }
        public byte[] encode() throws IOException {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(4096);
            DataOutputStream out = new DataOutputStream(baos);
            out.writeByte(this.frameType);
            out.writeLong(this.serverTick);
            out.writeLong(this.overworldGameTime);
            out.writeLong(this.writtenAtNanos);
            out.writeInt(this.nextEntityId);

            out.writeInt(this.blockDeltas.size());
            for (BlockDelta b : this.blockDeltas) {
                out.writeByte(b.dimIndex);
                out.writeInt(b.x);
                out.writeInt(b.y);
                out.writeInt(b.z);
                out.writeInt(b.blockStateId);
            }

            out.writeInt(this.blockEvents.size());
            for (BlockEventDelta e : this.blockEvents) {
                out.writeByte(e.dimIndex);
                out.writeInt(e.x);
                out.writeInt(e.y);
                out.writeInt(e.z);
                out.writeInt(e.blockId);
                out.writeInt(e.paramA);
                out.writeInt(e.paramB);
            }

            out.writeInt(this.scheduledTicks.size());
            for (ScheduledTickDelta t : this.scheduledTicks) {
                out.writeByte(t.dimIndex);
                out.writeBoolean(t.fluid);
                out.writeInt(t.x);
                out.writeInt(t.y);
                out.writeInt(t.z);
                out.writeInt(t.registryId);
                out.writeLong(t.triggerTick);
                out.writeByte(t.priorityValue);
                out.writeLong(t.subTickOrder);
            }

            out.writeInt(this.blockEntities.size());
            for (BlockEntityDelta be : this.blockEntities) {
                out.writeByte(be.dimIndex);
                out.writeInt(be.x);
                out.writeInt(be.y);
                out.writeInt(be.z);
                out.writeInt(be.nbtBytes.length);
                out.write(be.nbtBytes);
            }

            out.writeInt(this.entities.size());
            for (EntityKinematicDelta ent : this.entities) {
                out.writeByte(ent.dimIndex);
                out.writeLong(ent.uuid.getMostSignificantBits());
                out.writeLong(ent.uuid.getLeastSignificantBits());
                out.writeInt(ent.entityId);
                out.writeDouble(ent.x);
                out.writeDouble(ent.y);
                out.writeDouble(ent.z);
                out.writeDouble(ent.vx);
                out.writeDouble(ent.vy);
                out.writeDouble(ent.vz);
                out.writeFloat(ent.yRot);
                out.writeFloat(ent.xRot);
                out.writeBoolean(ent.onGround);
                out.writeDouble(ent.fallDistance);
            }

            List<PlayerStateDelta> safePlayers = this.players != null ? this.players : List.of();
            out.writeInt(safePlayers.size());
            for (PlayerStateDelta ps : safePlayers) {
                out.writeByte(ps.dimIndex);
                out.writeLong(ps.uuid.getMostSignificantBits());
                out.writeLong(ps.uuid.getLeastSignificantBits());
                out.writeInt(ps.entityId);
                out.writeByte(ps.gameModeId);
                out.writeInt(ps.nbtBytes.length);
                out.write(ps.nbtBytes);
            }

            out.flush();
            return baos.toByteArray();
        }

        public static TickDeltaFrame decode(final byte[] bytes) throws IOException {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
            byte frameType = in.readByte();
            long serverTick = in.readLong();
            long overworldGameTime = in.readLong();
            long writtenAtNanos = in.readLong();
            int nextEntityId = in.readInt();

            int blockCount = in.readInt();
            List<BlockDelta> blocks = new ArrayList<>(blockCount);
            for (int i = 0; i < blockCount; i++) {
                blocks.add(new BlockDelta(in.readByte(), in.readInt(), in.readInt(), in.readInt(), in.readInt()));
            }

            int eventCount = in.readInt();
            List<BlockEventDelta> events = new ArrayList<>(eventCount);
            for (int i = 0; i < eventCount; i++) {
                events.add(new BlockEventDelta(
                    in.readByte(), in.readInt(), in.readInt(), in.readInt(), in.readInt(), in.readInt(), in.readInt()
                ));
            }

            int tickCount = in.readInt();
            List<ScheduledTickDelta> ticks = new ArrayList<>(tickCount);
            for (int i = 0; i < tickCount; i++) {
                ticks.add(new ScheduledTickDelta(
                    in.readByte(),
                    in.readBoolean(),
                    in.readInt(),
                    in.readInt(),
                    in.readInt(),
                    in.readInt(),
                    in.readLong(),
                    in.readByte(),
                    in.readLong()
                ));
            }

            int beCount = in.readInt();
            List<BlockEntityDelta> blockEntities = new ArrayList<>(beCount);
            for (int i = 0; i < beCount; i++) {
                byte dim = in.readByte();
                int x = in.readInt();
                int y = in.readInt();
                int z = in.readInt();
                int len = in.readInt();
                if (len < 0 || len > DEFAULT_SLOT_BYTES) {
                    throw new IOException("Invalid BlockEntity NBT length: " + len);
                }
                byte[] nbt = new byte[len];
                in.readFully(nbt);
                blockEntities.add(new BlockEntityDelta(dim, x, y, z, nbt));
            }

            int entCount = in.readInt();
            List<EntityKinematicDelta> entities = new ArrayList<>(entCount);
            for (int i = 0; i < entCount; i++) {
                byte dim = in.readByte();
                UUID uuid = new UUID(in.readLong(), in.readLong());
                entities.add(new EntityKinematicDelta(
                    dim,
                    uuid,
                    in.readInt(),
                    in.readDouble(),
                    in.readDouble(),
                    in.readDouble(),
                    in.readDouble(),
                    in.readDouble(),
                    in.readDouble(),
                    in.readFloat(),
                    in.readFloat(),
                    in.readBoolean(),
                    in.readDouble()
                ));
            }

            List<PlayerStateDelta> players = new ArrayList<>();
            if (in.available() >= 4) {
                int playerCount = in.readInt();
                for (int i = 0; i < playerCount; i++) {
                    byte dim = in.readByte();
                    UUID uuid = new UUID(in.readLong(), in.readLong());
                    int entityId = in.readInt();
                    byte gameModeId = in.readByte();
                    int len = in.readInt();
                    if (len < 0 || len > DEFAULT_SLOT_BYTES) {
                        throw new IOException("Invalid PlayerState NBT length: " + len);
                    }
                    byte[] nbt = new byte[len];
                    in.readFully(nbt);
                    players.add(new PlayerStateDelta(dim, uuid, entityId, gameModeId, nbt));
                }
            }

            return new TickDeltaFrame(
                frameType,
                serverTick,
                overworldGameTime,
                writtenAtNanos,
                nextEntityId,
                List.copyOf(blocks),
                List.copyOf(events),
                List.copyOf(ticks),
                List.copyOf(blockEntities),
                List.copyOf(entities),
                List.copyOf(players)
            );
        }
    }

    public record ReceivedFrame(long sequence, TickDeltaFrame frame) {
    }

    public static final class ShmRingChannel implements Closeable {
        private final FileChannel fileChannel;
        private final MappedByteBuffer map;
        private final int slotBytes;

        private ShmRingChannel(final FileChannel fileChannel, final MappedByteBuffer map, final int slotBytes) {
            this.fileChannel = fileChannel;
            this.map = map;
            this.slotBytes = slotBytes;
        }

        public static ShmRingChannel createPrimary(final Path shmPath, final int slotBytes) throws IOException {
            Path parent = shmPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            long totalSize = HEADER_BYTES + (2L * slotBytes);
            FileChannel fc = FileChannel.open(
                shmPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING
            );
            fc.truncate(totalSize);
            MappedByteBuffer map = fc.map(FileChannel.MapMode.READ_WRITE, 0L, totalSize);
            map.order(ByteOrder.BIG_ENDIAN);
            map.putInt(0, MAGIC);
            map.putInt(4, VERSION);
            LONG_BE.setRelease(map, 8, 0L);  // publishedSeq
            LONG_BE.setRelease(map, 16, 0L); // cutoverCommitSeq
            LONG_BE.setRelease(map, 24, 0L); // shadowAckSeq
            LONG_BE.setRelease(map, 32, System.nanoTime());
            return new ShmRingChannel(fc, map, slotBytes);
        }

        public static ShmRingChannel attachShadow(final Path shmPath, final int slotBytes) throws IOException {
            long totalSize = HEADER_BYTES + (2L * slotBytes);
            FileChannel fc = FileChannel.open(shmPath, StandardOpenOption.READ, StandardOpenOption.WRITE);
            MappedByteBuffer map = fc.map(FileChannel.MapMode.READ_WRITE, 0L, totalSize);
            map.order(ByteOrder.BIG_ENDIAN);
            int magic = map.getInt(0);
            int version = map.getInt(4);
            if (magic != MAGIC || version != VERSION) {
                fc.close();
                throw new IOException("Invalid QuireShadowSync SHM header: magic=0x" + Integer.toHexString(magic) + " version=" + version);
            }
            return new ShmRingChannel(fc, map, slotBytes);
        }

        public long publish(final TickDeltaFrame frame) throws IOException {
            byte[] payload = frame.encode();
            int maxPayload = this.slotBytes - SLOT_META_BYTES;
            if (payload.length > maxPayload) {
                throw new IOException("TickDeltaFrame payload (" + payload.length + "B) exceeds SHM slot (" + maxPayload + "B)");
            }
            long nextSeq = getPublishedSeq() + 1L;
            int slotOffset = slotOffset(nextSeq);
            int crc = crc32(payload);

            this.map.putLong(slotOffset, nextSeq);
            this.map.putInt(slotOffset + 8, payload.length);
            this.map.putInt(slotOffset + 12, crc);
            this.map.put(slotOffset + SLOT_META_BYTES, payload);

            if (frame.frameType() == FRAME_CUTOVER_COMMIT) {
                LONG_BE.setRelease(this.map, 16, nextSeq);
            }
            LONG_BE.setRelease(this.map, 8, nextSeq);
            return nextSeq;
        }

        public Optional<ReceivedFrame> pollNext(final long lastConsumedSeq) throws IOException {
            long pub = getPublishedSeq();
            if (pub <= lastConsumedSeq) {
                return Optional.empty();
            }
            // If lagging >1 frame behind in double-buffer, read the latest published sequence
            long targetSeq = (pub - lastConsumedSeq > 1L) ? pub : (lastConsumedSeq + 1L);
            int slotOffset = slotOffset(targetSeq);
            long slotSeqBefore = this.map.getLong(slotOffset);
            int payloadLen = this.map.getInt(slotOffset + 8);
            int expectedCrc = this.map.getInt(slotOffset + 12);
            if (slotSeqBefore != targetSeq || payloadLen <= 0 || payloadLen > this.slotBytes - SLOT_META_BYTES) {
                return Optional.empty();
            }
            byte[] payload = new byte[payloadLen];
            this.map.get(slotOffset + SLOT_META_BYTES, payload);
            long slotSeqAfter = this.map.getLong(slotOffset);
            if (slotSeqAfter != targetSeq) {
                return Optional.empty(); // Torn read; caller retries
            }
            if (crc32(payload) != expectedCrc) {
                throw new IOException("CRC32 mismatch on SHM frame seq=" + targetSeq);
            }
            return Optional.of(new ReceivedFrame(targetSeq, TickDeltaFrame.decode(payload)));
        }

        public long getPublishedSeq() {
            return (long) LONG_BE.getAcquire(this.map, 8);
        }

        public long getCutoverCommitSeq() {
            return (long) LONG_BE.getAcquire(this.map, 16);
        }

        public long getShadowAckSeq() {
            return (long) LONG_BE.getAcquire(this.map, 24);
        }

        public void acknowledgeShadow(final long seq) {
            LONG_BE.setRelease(this.map, 24, seq);
        }

        public void corruptPayloadByteForTest(final long seq) {
            int offset = slotOffset(seq) + SLOT_META_BYTES;
            this.map.put(offset, (byte) (this.map.get(offset) ^ 0xff));
        }

        private int slotOffset(final long seq) {
            int slotIndex = (int) (seq & 1L);
            return HEADER_BYTES + (slotIndex * this.slotBytes);
        }

        private static int crc32(final byte[] data) {
            CRC32 crc = new CRC32();
            crc.update(data);
            return (int) crc.getValue();
        }

        @Override
        public void close() throws IOException {
            this.fileChannel.close();
        }
    }
}
