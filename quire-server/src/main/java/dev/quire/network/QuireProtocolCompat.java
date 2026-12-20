package dev.quire.network;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.DecoderException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.game.ServerboundSetGameRulePacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.gamerules.GameRule;

/**
 * Native backward-compatibility layer allowing Minecraft Java 26.4 (protocol 778)
 * clients to connect directly to a Quire 26.4.1 (protocol 779) server without
 * external protocol translation plugins.
 *
 * <p>Bytecode verification between 26.4 and 26.4.1 confirmed:
 * <ul>
 *   <li>Zero clientbound packet changes and zero registry/block/item/entity changes.</li>
 *   <li>Login {@code SessionKeyExchange} signs the client's protocol version, handled
 *       natively via Paper's {@code ChannelAttributes.KEY_EXCHANGE_PROTOCOL_VERSION}.</li>
 *   <li>The only serverbound wire-format change is {@link ServerboundSetGameRulePacket},
 *       where 26.4 encoded {@code ResourceKey<GameRule<?>>} + UTF-8 value and 26.4.1
 *       switched to {@code Holder<GameRule<?>>} + bounded UTF-8 value (max 64, list max 256).</li>
 * </ul>
 *
 * <p>Enabled by default; set {@code -Dquire.compat.26_4=false} to disable.
 */
public final class QuireProtocolCompat {
    public static final int PROTOCOL_26_3 = 777;
    public static final int PROTOCOL_26_4 = 778;
    public static final int PROTOCOL_26_4_1 = 779;
    public static final int MAX_GAME_RULE_ENTRIES = 256;
    public static final int MAX_GAME_RULE_VALUE_LENGTH = 64;

    public static final boolean COMPAT_26_3_ENABLED = !"false".equalsIgnoreCase(
        System.getProperty("quire.compat.26_3", "true")
    );
    public static final boolean COMPAT_26_4_ENABLED = !"false".equalsIgnoreCase(
        System.getProperty("quire.compat.26_4", "true")
    );

    private static final StreamCodec<ByteBuf, ResourceKey<GameRule<?>>> GAME_RULE_KEY_CODEC =
        ResourceKey.streamCodec(Registries.GAME_RULE);
    private static final StreamCodec<ByteBuf, String> GAME_RULE_VALUE_CODEC =
        ByteBufCodecs.stringUtf8(MAX_GAME_RULE_VALUE_LENGTH);

    public static final StreamCodec<RegistryFriendlyByteBuf, ServerboundSetGameRulePacket> SET_GAME_RULE_26_4_CODEC =
        new StreamCodec<>() {
            @Override
            public ServerboundSetGameRulePacket decode(final RegistryFriendlyByteBuf input) {
                int count = ByteBufCodecs.readCount(input, MAX_GAME_RULE_ENTRIES);
                if (count < 0) {
                    throw new DecoderException("Negative game rule entry count: " + count);
                }
                HolderGetter<GameRule<?>> registry =
                    input.registries().lookupOrThrow(Registries.GAME_RULE);
                List<ServerboundSetGameRulePacket.Entry> entries = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    ResourceKey<GameRule<?>> key = GAME_RULE_KEY_CODEC.decode(input);
                    String value = GAME_RULE_VALUE_CODEC.decode(input);
                    Optional<Holder.Reference<GameRule<?>>> holder = registry.get(key);
                    if (holder.isPresent()) {
                        entries.add(new ServerboundSetGameRulePacket.Entry(holder.get(), value));
                    }
                }
                return new ServerboundSetGameRulePacket(List.copyOf(entries));
            }

            @Override
            public void encode(final RegistryFriendlyByteBuf output, final ServerboundSetGameRulePacket packet) {
                List<ServerboundSetGameRulePacket.Entry> entries = packet.entries();
                ByteBufCodecs.writeCount(output, entries.size(), MAX_GAME_RULE_ENTRIES);
                for (ServerboundSetGameRulePacket.Entry entry : entries) {
                    ResourceKey<GameRule<?>> key = entry.gameRule().unwrapKey()
                        .orElseThrow(() -> new IllegalArgumentException("Unregistered game rule holder: " + entry.gameRule()));
                    GAME_RULE_KEY_CODEC.encode(output, key);
                    GAME_RULE_VALUE_CODEC.encode(output, entry.value());
                }
            }
        };

    private QuireProtocolCompat() {
    }

    public static boolean isCompat26_3(final int clientProtocol) {
        return isCompat26_3(clientProtocol, SharedConstants.getCurrentVersion().protocolVersion(), COMPAT_26_3_ENABLED);
    }

    public static boolean isCompat26_3(final int clientProtocol, final int serverProtocol, final boolean enabled) {
        return enabled && serverProtocol == PROTOCOL_26_4_1 && clientProtocol == PROTOCOL_26_3;
    }

    public static boolean isCompat26_4(final int clientProtocol) {
        return isCompat26_4(clientProtocol, SharedConstants.getCurrentVersion().protocolVersion(), COMPAT_26_4_ENABLED);
    }

    public static boolean isCompat26_4(final int clientProtocol, final int serverProtocol, final boolean enabled) {
        return enabled && serverProtocol == PROTOCOL_26_4_1 && clientProtocol == PROTOCOL_26_4;
    }

    public static boolean isSupportedProtocol(final int clientProtocol) {
        return isSupportedProtocol(clientProtocol, SharedConstants.getCurrentVersion().protocolVersion(), COMPAT_26_4_ENABLED)
            || isCompat26_3(clientProtocol);
    }

    public static boolean isSupportedProtocol(final int clientProtocol, final int serverProtocol, final boolean enabled) {
        return clientProtocol == serverProtocol
            || isCompat26_4(clientProtocol, serverProtocol, enabled)
            || isCompat26_3(clientProtocol, serverProtocol, enabled);
    }

    public static int resolveStatusProtocol(final int clientProtocol, final int defaultServerProtocol) {
        if (isCompat26_3(clientProtocol)) {
            return PROTOCOL_26_3;
        }
        return resolveStatusProtocol(clientProtocol, defaultServerProtocol, COMPAT_26_4_ENABLED);
    }

    public static int resolveStatusProtocol(final int clientProtocol, final int defaultServerProtocol, final boolean enabled) {
        if (isCompat26_3(clientProtocol, defaultServerProtocol, enabled)) {
            return PROTOCOL_26_3;
        }
        return isCompat26_4(clientProtocol, defaultServerProtocol, enabled) ? PROTOCOL_26_4 : defaultServerProtocol;
    }
}
