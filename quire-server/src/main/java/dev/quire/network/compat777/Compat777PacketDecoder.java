package dev.quire.network.compat777;

import com.mojang.logging.LogUtils;
import dev.quire.network.QuireProtocolCompat;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import java.io.IOException;
import java.util.List;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.PacketListener;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.ProtocolSwapHandler;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.SkipPacketException;
import net.minecraft.network.VarInt;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ServerboundClientInformationPacket;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.network.protocol.game.ServerGamePacketListener;
import net.minecraft.network.protocol.game.ServerboundContainerClosePacket;
import net.minecraft.network.protocol.game.ServerboundSetCreativeModeSlotPacket;
import net.minecraft.world.item.ItemStack;
import org.slf4j.Logger;

/**
 * Dedicated inbound packet decoder installed ONLY on Minecraft 26.3 (protocol 777)
 * connections during {@code CONFIGURATION} and {@code PLAY}.
 *
 * <p>All 10 {@code configuration.serverbound} and all 69 {@code play.serverbound} packet IDs
 * match 26.4.1 (779) 1:1. This decoder explicitly handles:
 * <ul>
 *   <li>{@code ServerboundPlayerActionPacket (41)}: remaps {@code SWAP_ITEM_WITH_OFFHAND} (7->8)
 *       and {@code STAB} (8->9).</li>
 *   <li>{@code ServerboundSetCreativeModeSlotPacket (57)}: decodes 26.3 {@code ItemStack} /
 *       {@code TooltipDisplay} / {@code Consumable} / {@code Equippable} and restores canonical
 *       26.4.1 items from {@code CreativeProjectionLedger}.</li>
 *   <li>{@code ServerboundSetGameRulePacket (58)}: decodes 26.3/26.4 {@code ResourceKey + String}.</li>
 *   <li>All other Play C2S packets (including {@code ServerboundContainerClickPacket} {@code HashedStack}):
 *       decoded through {@link Compat777IdMapProvider}-bound {@code GameProtocols.SERVERBOUND_TEMPLATE}!</li>
 *   <li>Captures {@link ServerboundClientInformationPacket#information()} language for localized
 *       item &amp; GUI titles.</li>
 * </ul>
 */
public final class Compat777PacketDecoder<T extends PacketListener> extends ByteToMessageDecoder implements ProtocolSwapHandler {
    private static final Logger LOGGER = LogUtils.getLogger();

    private final Connection connection;
    private final ProtocolInfo<T> nativeProtocol;
    private final Compat777SessionState state;
    private final RegistryAccess registryAccess;
    private final Compat777IdMapProvider compatIds;
    private final ProtocolInfo<ServerGamePacketListener> compatPlayProtocol;

    public Compat777PacketDecoder(
        final Connection connection,
        final ProtocolInfo<T> nativeProtocol,
        final Compat777SessionState state,
        final RegistryAccess registryAccess,
        final Compat777IdMapProvider compatIds,
        final GameProtocols.Context gameContext
    ) {
        this.connection = connection;
        this.nativeProtocol = nativeProtocol;
        this.state = state;
        this.registryAccess = registryAccess;
        this.compatIds = compatIds;
        this.compatPlayProtocol = nativeProtocol.id() == ConnectionProtocol.PLAY && registryAccess != null && gameContext != null
            ? GameProtocols.SERVERBOUND_TEMPLATE.bind(buf -> new RegistryFriendlyByteBuf(buf, registryAccess, compatIds), gameContext)
            : null;
    }

    @Override
    @SuppressWarnings("unchecked")
    protected void decode(final ChannelHandlerContext ctx, final ByteBuf input, final List<Object> out) throws Exception {
        if (!input.isReadable()) {
            return;
        }

        Packet<? super T> packet;
        int startReaderIdx = input.readerIndex();
        int initialBytes = input.readableBytes();
        try {
            if (this.nativeProtocol.id() == ConnectionProtocol.PLAY) {
                packet = (Packet<? super T>) decodePlayPacket(input);
            } else {
                packet = this.nativeProtocol.codec().decode(input);
            }
        } catch (Exception e) {
            if (!(e instanceof SkipPacketException)) {
                int rawId = -1;
                try {
                    input.readerIndex(startReaderIdx);
                    rawId = VarInt.read(input);
                } catch (Exception ignored) {
                }
                LOGGER.warn("[Compat777] Inbound decode error in {} (packetId={}, len={}): {}",
                    this.nativeProtocol.id().id(), rawId, initialBytes, e.toString(), e);
                if (this.connection != null) {
                    this.connection.quireDiagnostics.recordFault("Compat777-C2S(id=" + rawId + ",len=" + initialBytes + ")", e);
                }
            }
            // Always drain the failed frame so ByteToMessageDecoder never re-parses leftover bytes as a phantom packet!
            input.skipBytes(input.readableBytes());
            throw e;
        }

        if (packet == null) {
            // Intentionally dropped non-critical packet (e.g. incompatible chat_session_update when enforce-secure-profile=false)
            input.skipBytes(input.readableBytes());
            return;
        }

        if (input.readableBytes() > 0) {
            throw new IOException(
                "[Compat777] Packet " + this.nativeProtocol.id().id() + "/" + packet.type()
                    + " (" + packet.getClass().getSimpleName() + ") left " + input.readableBytes() + " trailing bytes"
            );
        }

        if (packet instanceof ServerboundClientInformationPacket infoPkt) {
            this.state.setClientLanguage(infoPkt.information().language());
        } else if (packet instanceof ServerboundContainerClosePacket closePkt) {
            this.state.onCloseScreen(closePkt.getContainerId());
        }

        out.add(packet);
        ProtocolSwapHandler.handleInboundTerminalPacket(ctx, packet);
    }

    private Packet<?> decodePlayPacket(final ByteBuf input) {
        int startIdx = input.readerIndex();
        int packetId = VarInt.read(input);

        if (packetId == 10) { // serverbound/minecraft:chat_session_update
            int bodyLen = input.readableBytes();
            try {
                return net.minecraft.network.protocol.game.ServerboundChatSessionUpdatePacket.STREAM_CODEC.decode(input);
            } catch (Exception e) {
                LOGGER.warn("[Compat777] Ignoring incompatible 26.3 chat_session_update (bodyLen={}, cause={})", bodyLen, e.toString());
                input.skipBytes(input.readableBytes());
                return null;
            }
        }
        if (packetId == Compat777Mappings.PLAY_SB_PLAYER_ACTION_777) {
            return Compat777PlayLoginCodec.decodePlayerAction777(input);
        }
        if (packetId == Compat777Mappings.PLAY_SB_SET_CREATIVE_MODE_SLOT_777) {
            short slot = input.readShort();
            RegistryFriendlyByteBuf rbuf = new RegistryFriendlyByteBuf(input, this.registryAccess, this.compatIds);
            rbuf.trackCodecDepth = true;
            ItemStack stack = Compat777ItemProjector.decodeOptionalUntrustedItemStack777(rbuf, this.state);
            return new ServerboundSetCreativeModeSlotPacket(slot, stack);
        }
        if (packetId == Compat777Mappings.PLAY_SB_SET_GAME_RULE_777) {
            RegistryFriendlyByteBuf rbuf = new RegistryFriendlyByteBuf(input, this.registryAccess, this.compatIds);
            return QuireProtocolCompat.SET_GAME_RULE_26_4_CODEC.decode(rbuf);
        }

        input.readerIndex(startIdx);
        if (this.compatPlayProtocol != null) {
            return this.compatPlayProtocol.codec().decode(input);
        }
        return this.nativeProtocol.codec().decode(input);
    }
}
