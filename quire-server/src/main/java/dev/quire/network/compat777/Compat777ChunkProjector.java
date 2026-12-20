package dev.quire.network.compat777;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundBlockEventPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundChunksBiomesPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLevelEventPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.util.Mth;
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
    private static final int BIOME_SECTION_ENTRIES_779 = 4096; // 26.4/26.4.1: 16x16x16 per-block biomes (bitsPerAxis=4)
    private static final int BIOME_SECTION_ENTRIES_777 = 64;   // 26.3:       4x4x4 quart biomes (bitsPerAxis=2)
    private static final int MAX_INDIRECT_BLOCK_BITS = 8;
    private static final int MAX_INDIRECT_BIOME_BITS_779 = 8;
    private static final int MAX_INDIRECT_BIOME_BITS_777 = 3;
    private static final int DEFAULT_BIOME_REGISTRY_SIZE = 68;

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
        encodeLevelChunkWithLight777(out, packet, DEFAULT_BIOME_REGISTRY_SIZE);
    }

    public static void encodeLevelChunkWithLight777(
        final RegistryFriendlyByteBuf out,
        final ClientboundLevelChunkWithLightPacket packet,
        final int biomeRegistrySize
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

            // 2. Rewrite section buffer byte[] (blockstates 779->777 AND biomes 16x16x16 -> 4x4x4!)
            int rawSectionBytesLen = in.readVarInt();
            ByteBuf sectionSlice = in.readSlice(rawSectionBytesLen);
            byte[] projectedSections = projectChunkSections(sectionSlice, biomeRegistrySize);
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

    public static void encodeChunksBiomes777(
        final ByteBuf rawOut,
        final ClientboundChunksBiomesPacket packet,
        final int biomeRegistrySize
    ) {
        FriendlyByteBuf out = new FriendlyByteBuf(rawOut);
        var list = packet.chunkBiomeData();
        out.writeVarInt(list.size());
        for (ClientboundChunksBiomesPacket.ChunkBiomeData cbd : list) {
            out.writeChunkPos(cbd.pos());
            ByteBuf inRaw = Unpooled.wrappedBuffer(cbd.buffer());
            ByteBuf outSectionRaw = Unpooled.buffer(cbd.buffer().length);
            try {
                FriendlyByteBuf in = new FriendlyByteBuf(inRaw);
                FriendlyByteBuf secOut = new FriendlyByteBuf(outSectionRaw);
                while (in.isReadable()) {
                    projectBiomeContainer16To4(in, secOut, biomeRegistrySize);
                }
                int len = outSectionRaw.readableBytes();
                out.writeVarInt(len);
                out.writeBytes(outSectionRaw, len);
            } finally {
                inRaw.release();
                outSectionRaw.release();
            }
        }
    }

    /**
     * Rewrites a raw serialized array of {@code LevelChunkSection}s from 26.4.1 (779) block state IDs
     * and 16x16x16 biome containers into 26.3 (777) block state IDs and 4x4x4 quart biome containers.
     */
    public static byte[] projectChunkSections(final ByteBuf sectionBuf) {
        return projectChunkSections(sectionBuf, DEFAULT_BIOME_REGISTRY_SIZE);
    }

    public static byte[] projectChunkSections(final ByteBuf sectionBuf, final int biomeRegistrySize) {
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

                // Biomes PalettedContainer: 26.4.1 uses 16x16x16 (4096 entries) -> downsample to 26.3 4x4x4 (64 entries)!
                projectBiomeContainer16To4(in, out, biomeRegistrySize);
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

    /**
     * Projects a 26.4.1 (779) 16x16x16 (4096-entry, indirect bits 1..8) biome {@code PalettedContainer}
     * into a 26.3 (777) 4x4x4 (64-entry, indirect bits 1..3) quart biome {@code PalettedContainer}.
     */
    private static void projectBiomeContainer16To4(
        final FriendlyByteBuf in,
        final FriendlyByteBuf out,
        final int biomeRegistrySize
    ) {
        int bits779 = in.readUnsignedByte();

        // Fast path (~80% of sections): SingleValuePalette — identical in both 26.3 & 26.4.1!
        if (bits779 == 0) {
            out.writeByte(0);
            out.writeVarInt(in.readVarInt());
            return;
        }

        int[] palette779 = null;
        if (bits779 <= MAX_INDIRECT_BIOME_BITS_779) {
            int paletteSize = in.readVarInt();
            palette779 = new int[paletteSize];
            for (int i = 0; i < paletteSize; i++) {
                palette779[i] = in.readVarInt();
            }
        }

        int valuesPerLong779 = 64 / bits779;
        int longCount779 = (BIOME_SECTION_ENTRIES_779 + valuesPerLong779 - 1) / valuesPerLong779;
        long[] raw779 = new long[longCount779];
        for (int i = 0; i < longCount779; i++) {
            raw779[i] = in.readLong();
        }

        // Downsample 16x16x16 -> 4x4x4 by sampling the center of each 4x4x4 quart (qx*4+2, qy*4+2, qz*4+2)
        long mask779 = (1L << bits779) - 1L;
        int[] quartBiomes = new int[BIOME_SECTION_ENTRIES_777];
        int[] distinct = new int[BIOME_SECTION_ENTRIES_777];
        int distinctCount = 0;

        for (int qy = 0; qy < 4; qy++) {
            int by = (qy << 2) + 2;
            for (int qz = 0; qz < 4; qz++) {
                int bz = (qz << 2) + 2;
                for (int qx = 0; qx < 4; qx++) {
                    int bx = (qx << 2) + 2;
                    int idx779 = ((by << 4) | bz) << 4 | bx;
                    int cellIdx = idx779 / valuesPerLong779;
                    int bitOffset = (idx779 - cellIdx * valuesPerLong779) * bits779;
                    int rawVal = (int) ((raw779[cellIdx] >>> bitOffset) & mask779);
                    int biomeId = (palette779 != null && rawVal >= 0 && rawVal < palette779.length)
                        ? palette779[rawVal]
                        : rawVal;

                    int idx777 = ((qy << 2) | qz) << 2 | qx;
                    quartBiomes[idx777] = biomeId;

                    boolean found = false;
                    for (int d = 0; d < distinctCount; d++) {
                        if (distinct[d] == biomeId) {
                            found = true;
                            break;
                        }
                    }
                    if (!found) {
                        distinct[distinctCount++] = biomeId;
                    }
                }
            }
        }

        // Emit exact 26.3 4x4x4 PalettedContainer
        if (distinctCount <= 1) {
            out.writeByte(0);
            out.writeVarInt(distinctCount == 1 ? distinct[0] : 0);
            return;
        }

        if (distinctCount <= (1 << MAX_INDIRECT_BIOME_BITS_777)) {
            int bits777 = distinctCount <= 2 ? 1 : (distinctCount <= 4 ? 2 : 3);
            out.writeByte(bits777);
            out.writeVarInt(distinctCount);
            for (int d = 0; d < distinctCount; d++) {
                out.writeVarInt(distinct[d]);
            }
            writePackedLongs(out, quartBiomes, distinct, distinctCount, bits777);
        } else {
            int bits777 = Math.max(4, Mth.ceillog2(Math.max(biomeRegistrySize, 16)));
            out.writeByte(bits777);
            writePackedLongs(out, quartBiomes, null, 0, bits777);
        }
    }

    private static void writePackedLongs(
        final FriendlyByteBuf out,
        final int[] values,
        final int[] palette,
        final int paletteSize,
        final int bits
    ) {
        int valuesPerLong = 64 / bits;
        int longCount = (values.length + valuesPerLong - 1) / valuesPerLong;
        long mask = (1L << bits) - 1L;
        int idx = 0;
        for (int l = 0; l < longCount; l++) {
            long word = 0L;
            for (int slot = 0; slot < valuesPerLong && idx < values.length; slot++, idx++) {
                int v = values[idx];
                int encoded = v;
                if (palette != null) {
                    encoded = 0;
                    for (int p = 0; p < paletteSize; p++) {
                        if (palette[p] == v) {
                            encoded = p;
                            break;
                        }
                    }
                }
                word |= ((long) encoded & mask) << (slot * bits);
            }
            out.writeLong(word);
        }
    }
}
