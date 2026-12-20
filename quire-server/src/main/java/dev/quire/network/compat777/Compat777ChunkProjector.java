package dev.quire.network.compat777;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundBlockEventPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLevelEventPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LevelEvent;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Projects chunk sections, palettes, block updates, block events, and level events
 * from Minecraft 26.4.1 (779) to Minecraft 26.3 (777).
 *
 * <p>Fast-path characteristics:
 * <ul>
 *   <li>{@code SingleValuePalette} (bits=0): remaps 1 VarInt.</li>
 *   <li>{@code IndirectPalette} (bits 1..8): remaps only palette header entries and bulk-copies
 *       packed long array bytes untouched.</li>
 *   <li>{@code GlobalPalette} (bits &gt; 8, 16 bits in both 26.3 and 26.4.1): unpacks, remaps
 *       via O(1) {@code int[37840]} LUT, and repacks.</li>
 *   <li>Biome palettes: bulk-copied untouched because all 68 biomes (including {@code ice_caves})
 *       retain identical dynamic registry IDs in 26.3!</li>
 * </ul>
 */
public final class Compat777ChunkProjector {
    private static final int BLOCK_SECTION_ENTRIES = 4096;
    private static final int BIOME_SECTION_ENTRIES = 64;
    private static final int MAX_INDIRECT_BLOCK_BITS = 8;
    private static final int MAX_INDIRECT_BIOME_BITS = 3;

    private Compat777ChunkProjector() {
    }

    public static void encodeBlockUpdate777(final ByteBuf rawOut, final ClientboundBlockUpdatePacket packet) {
        FriendlyByteBuf out = new FriendlyByteBuf(rawOut);
        out.writeBlockPos(packet.getPos());
        int state779 = Block.getId(packet.getBlockState());
        out.writeVarInt(Compat777Mappings.mapBlockState(state779));
    }

    public static void encodeSectionBlocksUpdate777(final ByteBuf rawOut, final ClientboundSectionBlocksUpdatePacket packet) {
        // Re-encode via 779 wire into a tiny scratch buffer to avoid needing private field access on SectionPos/positions,
        // then remap each packed (stateId << 12 | localPos) entry in O(N).
        ByteBuf scratch = Unpooled.buffer(64);
        try {
            FriendlyByteBuf tmpOut = new FriendlyByteBuf(scratch);
            ClientboundSectionBlocksUpdatePacket.STREAM_CODEC.encode(tmpOut, packet);

            FriendlyByteBuf in = new FriendlyByteBuf(scratch);
            FriendlyByteBuf out = new FriendlyByteBuf(rawOut);
            long packedSectionPos = in.readLong();
            out.writeLong(packedSectionPos);
            int count = in.readVarInt();
            out.writeVarInt(count);
            for (int i = 0; i < count; i++) {
                long packed = in.readVarLong();
                int localPos = (int) (packed & 0xFFFL);
                int state779 = (int) (packed >>> 12);
                int state777 = Compat777Mappings.mapBlockState(state779);
                out.writeVarLong(((long) state777 << 12) | localPos);
            }
        } finally {
            scratch.release();
        }
    }

    public static void encodeBlockEvent777(final RegistryFriendlyByteBuf out, final ClientboundBlockEventPacket packet) {
        out.writeBlockPos(packet.getPos());
        out.writeByte(packet.getB0());
        out.writeByte(packet.getB1());
        int blockId779 = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getId(packet.getBlock());
        out.writeVarInt(Compat777Mappings.mapBlock(blockId779));
    }

    public static void encodeLevelEvent777(final ByteBuf rawOut, final ClientboundLevelEventPacket packet) {
        FriendlyByteBuf out = new FriendlyByteBuf(rawOut);
        int type779 = packet.getType();
        int type777 = Compat777Mappings.mapLevelEvent(type779);
        int data = packet.getData();
        if (type779 == LevelEvent.PARTICLES_DESTROY_BLOCK) {
            data = Compat777Mappings.mapBlockState(data);
        }
        out.writeInt(type777);
        out.writeBlockPos(packet.getPos());
        out.writeInt(data);
        out.writeBoolean(packet.isGlobalEvent());
    }

    public static void encodeLevelChunkWithLight777(
        final RegistryFriendlyByteBuf out,
        final ClientboundLevelChunkWithLightPacket packet
    ) {
        out.writeInt(packet.x());
        out.writeInt(packet.z());

        // Encode chunkData with native codec into a scratch buffer so we can rewrite ONLY the section byte[]
        // while keeping heightmaps and blockEntitiesData exact!
        ByteBuf scratch = Unpooled.buffer(8192);
        try {
            RegistryFriendlyByteBuf tmpOut = new RegistryFriendlyByteBuf(scratch, out);
            ClientboundLevelChunkPacketData.STREAM_CODEC.encode(tmpOut, packet.chunkData());

            FriendlyByteBuf in = new FriendlyByteBuf(scratch);
            // 1. Copy heightmaps map (VarInt count + [VarInt heightmapType + VarInt longCount + longs])
            int hmCount = in.readVarInt();
            out.writeVarInt(hmCount);
            for (int i = 0; i < hmCount; i++) {
                out.writeVarInt(in.readVarInt()); // Heightmap.Types id
                int longCount = in.readVarInt();
                out.writeVarInt(longCount);
                out.writeBytes(in, longCount * 8);
            }

            // 2. Rewrite section buffer byte[]
            int rawSectionBytesLen = in.readVarInt();
            ByteBuf sectionSlice = in.readSlice(rawSectionBytesLen);
            byte[] projectedSections = projectChunkSections(sectionSlice);
            out.writeVarInt(projectedSections.length);
            out.writeBytes(projectedSections);

            // 3. Copy remaining blockEntitiesData verbatim (BlockEntityType IDs are unchanged between 26.3 and 26.4.1!)
            out.writeBytes(in, in.readableBytes());
        } finally {
            scratch.release();
        }

        // 4. Encode lightData directly (unchanged between 26.3 and 26.4.1)
        ClientboundLightUpdatePacketData.STREAM_CODEC.encode(out, packet.lightData());
    }

    /**
     * Rewrites a raw serialized array of {@code LevelChunkSection}s from 26.4.1 (779) block state IDs
     * into 26.3 (777) block state IDs.
     */
    public static byte[] projectChunkSections(final ByteBuf sectionBuf) {
        FriendlyByteBuf in = new FriendlyByteBuf(sectionBuf);
        ByteBuf outRaw = Unpooled.buffer(sectionBuf.readableBytes() + 64);
        try {
            FriendlyByteBuf out = new FriendlyByteBuf(outRaw);
            while (in.isReadable()) {
                // Header: short nonEmptyBlockCount + short fluidCount
                out.writeShort(in.readShort());
                out.writeShort(in.readShort());

                // Block states PalettedContainer (4096 entries)
                projectBlockStateContainer(in, out);

                // Biomes PalettedContainer (64 entries — 1:1 IDs, bulk copy!)
                copyBiomeContainer(in, out);
            }
            byte[] result = new byte[outRaw.readableBytes()];
            outRaw.readBytes(result);
            return result;
        } finally {
            outRaw.release();
        }
    }

    private static void projectBlockStateContainer(final FriendlyByteBuf in, final FriendlyByteBuf out) {
        int bits = in.readUnsignedByte();
        out.writeByte(bits);

        if (bits == 0) {
            // SingleValuePalette: 1 VarInt state ID, 0 longs
            int state779 = in.readVarInt();
            out.writeVarInt(Compat777Mappings.mapBlockState(state779));
            return;
        }

        int valuesPerLong = 64 / bits;
        int longCount = (BLOCK_SECTION_ENTRIES + valuesPerLong - 1) / valuesPerLong;

        if (bits <= MAX_INDIRECT_BLOCK_BITS) {
            // Indirect palette (Linear / HashMap): remap palette entries, bulk-copy packed longs!
            int paletteSize = in.readVarInt();
            out.writeVarInt(paletteSize);
            for (int i = 0; i < paletteSize; i++) {
                int state779 = in.readVarInt();
                out.writeVarInt(Compat777Mappings.mapBlockState(state779));
            }
            out.writeBytes(in, longCount * 8);
        } else {
            // Global palette (direct state IDs packed into longs, 16 bits in both 26.3 & 26.4.1)
            long mask = (1L << bits) - 1L;
            int remaining = BLOCK_SECTION_ENTRIES;
            for (int l = 0; l < longCount; l++) {
                long raw = in.readLong();
                long rebuilt = 0L;
                int countInLong = Math.min(valuesPerLong, remaining);
                for (int slot = 0; slot < countInLong; slot++) {
                    int shift = slot * bits;
                    int state779 = (int) ((raw >>> shift) & mask);
                    int state777 = Compat777Mappings.mapBlockState(state779);
                    rebuilt |= ((long) state777 & mask) << shift;
                }
                remaining -= countInLong;
                out.writeLong(rebuilt);
            }
        }
    }

    private static void copyBiomeContainer(final FriendlyByteBuf in, final FriendlyByteBuf out) {
        int bits = in.readUnsignedByte();
        out.writeByte(bits);

        if (bits == 0) {
            out.writeVarInt(in.readVarInt());
            return;
        }

        if (bits <= MAX_INDIRECT_BIOME_BITS) {
            int paletteSize = in.readVarInt();
            out.writeVarInt(paletteSize);
            for (int i = 0; i < paletteSize; i++) {
                out.writeVarInt(in.readVarInt());
            }
        }

        int valuesPerLong = 64 / bits;
        int longCount = (BIOME_SECTION_ENTRIES + valuesPerLong - 1) / valuesPerLong;
        out.writeBytes(in, longCount * 8);
    }
}
