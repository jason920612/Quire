package dev.quire.network.compat777;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.DecoderException;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.protocol.common.ClientboundTransferPacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.CommonPlayerSpawnInfo;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.dimension.DimensionType;

/**
 * Wire-format encoders/decoders for 26.3 (777) core Login, Respawn, Transfer, and PlayerAction packets.
 *
 * <p>Handles three critical hidden differences verified against Mojang's official 26.3 JAR:
 * <ol>
 *   <li>{@link CommonPlayerSpawnInfo} in 26.3 includes {@code long obfuscatedSeed} (after {@code dimension})
 *       and {@code boolean isDebug} (before {@code isFlat}) — 9 extra bytes required in both
 *       {@link ClientboundLoginPacket} and {@link ClientboundRespawnPacket}.</li>
 *   <li>{@link ClientboundTransferPacket} in 26.3 omits {@code Map<String, String> properties}.</li>
 *   <li>{@link ServerboundPlayerActionPacket} in 26.3 lacks {@code CANCEL_USE_ITEM} (ordinal 7),
 *       so 26.3 ordinal 7 ({@code SWAP_ITEM_WITH_OFFHAND}) must map to 779 ordinal 8 and
 *       ordinal 8 ({@code STAB}) to 779 ordinal 9.</li>
 * </ol>
 */
public final class Compat777PlayLoginCodec {
    private Compat777PlayLoginCodec() {
    }

    public static void encodeCommonPlayerSpawnInfo777(
        final RegistryFriendlyByteBuf out,
        final CommonPlayerSpawnInfo info,
        final long obfuscatedSeed,
        final boolean isDebug
    ) {
        DimensionType.STREAM_CODEC.encode(out, info.dimensionType());
        ResourceKey.streamCodec(Registries.DIMENSION).encode(out, info.dimension());
        out.writeLong(obfuscatedSeed);
        GameType.STREAM_CODEC.encode(out, info.gameType());
        GameType.OPTIONAL_STREAM_CODEC.encode(out, info.previousGameType());
        out.writeBoolean(isDebug);
        out.writeBoolean(info.isFlat());
        GlobalPos.STREAM_CODEC.apply(ByteBufCodecs::optional).encode(out, info.lastDeathLocation());
        out.writeVarInt(info.portalCooldown());
        out.writeVarInt(info.seaLevel());
    }

    public static void encodeLoginPacket777(
        final RegistryFriendlyByteBuf out,
        final ClientboundLoginPacket packet,
        final long obfuscatedSeed,
        final boolean isDebug
    ) {
        out.writeInt(packet.playerId());
        out.writeBoolean(packet.hardcore());
        out.writeVarInt(packet.levels().size());
        for (net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> levelKey : packet.levels()) {
            ResourceKey.streamCodec(Registries.DIMENSION).encode(out, levelKey);
        }
        out.writeVarInt(packet.maxPlayers());
        out.writeVarInt(packet.chunkRadius());
        out.writeVarInt(packet.simulationDistance());
        out.writeBoolean(packet.reducedDebugInfo());
        out.writeBoolean(packet.showDeathScreen());
        out.writeBoolean(packet.doLimitedCrafting());
        encodeCommonPlayerSpawnInfo777(out, packet.commonPlayerSpawnInfo(), obfuscatedSeed, isDebug);
        out.writeBoolean(packet.onlineMode());
        out.writeBoolean(packet.enforcesSecureChat());
    }

    public static void encodeRespawnPacket777(
        final RegistryFriendlyByteBuf out,
        final ClientboundRespawnPacket packet,
        final long obfuscatedSeed,
        final boolean isDebug
    ) {
        encodeCommonPlayerSpawnInfo777(out, packet.commonPlayerSpawnInfo(), obfuscatedSeed, isDebug);
        out.writeByte(packet.dataToKeep());
    }

    public static void encodeTransferPacket777(final ByteBuf rawOut, final ClientboundTransferPacket packet) {
        FriendlyByteBuf out = new FriendlyByteBuf(rawOut);
        out.writeUtf(packet.host());
        out.writeVarInt(packet.port());
        // 26.3 omits Map<String, String> properties
    }

    public static ServerboundPlayerActionPacket decodePlayerAction777(final ByteBuf rawIn) {
        FriendlyByteBuf in = new FriendlyByteBuf(rawIn);
        int ordinal777 = in.readVarInt();
        int ordinal779 = Compat777Mappings.mapPlayerActionOrdinalTo779(ordinal777);
        ServerboundPlayerActionPacket.Action[] actions = ServerboundPlayerActionPacket.Action.values();
        if (ordinal779 < 0 || ordinal779 >= actions.length) {
            throw new DecoderException("Invalid 26.3 PlayerAction ordinal: " + ordinal777);
        }
        BlockPos pos = in.readBlockPos();
        Direction dir = Direction.from3DDataValue(in.readUnsignedByte());
        int seq = in.readVarInt();
        return new ServerboundPlayerActionPacket(actions[ordinal779], pos, dir, seq);
    }
}
