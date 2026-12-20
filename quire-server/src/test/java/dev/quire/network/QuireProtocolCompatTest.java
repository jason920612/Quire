package dev.quire.network;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.DefaultChannelId;
import io.netty.handler.codec.DecoderException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.network.protocol.game.ServerGamePacketListener;
import net.minecraft.network.protocol.game.ServerboundSetGameRulePacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.crypto.PublicPeerInfo;
import net.minecraft.util.crypto.SessionKeyExchange;
import net.minecraft.util.crypto.SessionKeys;
import net.minecraft.world.level.gamerules.GameRule;
import net.minecraft.world.level.gamerules.GameRules;
import org.bukkit.support.environment.Normal;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Normal
public class QuireProtocolCompatTest {

    @BeforeAll
    public static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    public void testProtocolAcceptanceAndGuards() {
        assertEquals(779, SharedConstants.getCurrentVersion().protocolVersion());

        // Enabled on 26.4.1 (779): accepts 779, 778, and 777; rejects others
        assertTrue(QuireProtocolCompat.isSupportedProtocol(779, 779, true));
        assertTrue(QuireProtocolCompat.isSupportedProtocol(778, 779, true));
        assertTrue(QuireProtocolCompat.isSupportedProtocol(777, 779, true));
        assertFalse(QuireProtocolCompat.isSupportedProtocol(776, 779, true));
        assertFalse(QuireProtocolCompat.isSupportedProtocol(780, 779, true));
        assertFalse(QuireProtocolCompat.isSupportedProtocol(-1, 779, true));

        assertTrue(QuireProtocolCompat.isCompat26_4(778, 779, true));
        assertFalse(QuireProtocolCompat.isCompat26_4(779, 779, true));
        assertTrue(QuireProtocolCompat.isCompat26_3(777, 779, true));
        assertFalse(QuireProtocolCompat.isCompat26_3(778, 779, true));

        // Disabled via property: only 779 accepted
        assertTrue(QuireProtocolCompat.isSupportedProtocol(779, 779, false));
        assertFalse(QuireProtocolCompat.isSupportedProtocol(778, 779, false));
        assertFalse(QuireProtocolCompat.isSupportedProtocol(777, 779, false));
        assertFalse(QuireProtocolCompat.isCompat26_4(778, 779, false));
        assertFalse(QuireProtocolCompat.isCompat26_3(777, 779, false));

        // Future server guard (e.g. 26.5 = 780): never accidentally accepts 778
        assertTrue(QuireProtocolCompat.isSupportedProtocol(780, 780, true));
        assertFalse(QuireProtocolCompat.isSupportedProtocol(778, 780, true));
        assertFalse(QuireProtocolCompat.isCompat26_4(778, 780, true));
    }

    @Test
    public void testStatusPingProtocolNegotiation() {
        assertEquals(777, QuireProtocolCompat.resolveStatusProtocol(777, 779, true));
        assertEquals(778, QuireProtocolCompat.resolveStatusProtocol(778, 779, true));
        assertEquals(779, QuireProtocolCompat.resolveStatusProtocol(779, 779, true));
        assertEquals(779, QuireProtocolCompat.resolveStatusProtocol(-1, 779, true));
        assertEquals(779, QuireProtocolCompat.resolveStatusProtocol(767, 779, true));
        assertEquals(779, QuireProtocolCompat.resolveStatusProtocol(780, 779, true));
        assertEquals(779, QuireProtocolCompat.resolveStatusProtocol(778, 779, false));
        assertEquals(779, QuireProtocolCompat.resolveStatusProtocol(777, 779, false));
    }

    @Test
    public void testSessionKeyExchangeMatchesFor778Client() throws Exception {
        SessionKeyExchange.ServerSideFactory factory = new SessionKeyExchange.ServerSideFactory(new SecureRandom(), 0L);

        // Server honors KEY_EXCHANGE_PROTOCOL_VERSION = 778 for a 26.4 client
        SessionKeyExchange server778 = factory.createServerSide(DefaultChannelId.newInstance(), "server", 778, true);
        SessionKeyExchange client778 = SessionKeyExchange.createClientSide(
            "TestPlayer", 778, server778.commonInfo().salt(), true
        );

        SessionKeys clientKeys = client778.createSessionKeys(new PublicPeerInfo(server778.publicKey(), "server"));
        SessionKeys serverKeys = server778.createSessionKeys(new PublicPeerInfo(client778.publicKey(), "TestPlayer"));

        assertArrayEquals(clientKeys.computeIntegrityDigest(), serverKeys.computeIntegrityDigest());
        assertEquals(clientKeys.computeKeysAuthenticationDigest(), serverKeys.computeKeysAuthenticationDigest());

        // Contrast: if server mistakenly used 779 against a 778 client, integrity digests would NOT match
        SessionKeyExchange server779 = factory.createServerSide(DefaultChannelId.newInstance(), "server", 779, true);
        SessionKeyExchange client778Mismatch = SessionKeyExchange.createClientSide(
            "TestPlayer", 778, server779.commonInfo().salt(), true
        );
        SessionKeys mismatchClientKeys = client778Mismatch.createSessionKeys(new PublicPeerInfo(server779.publicKey(), "server"));
        SessionKeys mismatchServerKeys = server779.createSessionKeys(new PublicPeerInfo(client778Mismatch.publicKey(), "TestPlayer"));
        assertFalse(Arrays.equals(
            mismatchClientKeys.computeIntegrityDigest(),
            mismatchServerKeys.computeIntegrityDigest()
        ));
    }

    @Test
    public void testSetGameRule26_4CodecDecodesResourceKeysAndSkipsUnknown() {
        RegistryAccess registryAccess = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), registryAccess);
        try {
            // Write 3 entries in exact 26.4 (778) wire format: VarInt count + (Identifier, UTF-8 String)
            VarInt.write(buf, 3);
            Identifier.STREAM_CODEC.encode(buf, Identifier.withDefaultNamespace("keep_inventory"));
            ByteBufCodecs.STRING_UTF8.encode(buf, "true");
            Identifier.STREAM_CODEC.encode(buf, Identifier.withDefaultNamespace("nonexistent_custom_rule"));
            ByteBufCodecs.STRING_UTF8.encode(buf, "42");
            Identifier.STREAM_CODEC.encode(buf, Identifier.withDefaultNamespace("advance_time"));
            ByteBufCodecs.STRING_UTF8.encode(buf, "false");

            ServerboundSetGameRulePacket decoded = QuireProtocolCompat.SET_GAME_RULE_26_4_CODEC.decode(buf);
            assertEquals(0, buf.readableBytes());
            assertEquals(2, decoded.entries().size());
            assertEquals(GameRules.KEEP_INVENTORY, decoded.entries().get(0).gameRule().value());
            assertEquals("true", decoded.entries().get(0).value());
            assertEquals(GameRules.ADVANCE_TIME, decoded.entries().get(1).gameRule().value());
            assertEquals("false", decoded.entries().get(1).value());

            // Round-trip encode -> decode with 26.4 codec
            RegistryFriendlyByteBuf roundTripBuf = new RegistryFriendlyByteBuf(Unpooled.buffer(), registryAccess);
            try {
                QuireProtocolCompat.SET_GAME_RULE_26_4_CODEC.encode(roundTripBuf, decoded);
                ServerboundSetGameRulePacket roundTrip = QuireProtocolCompat.SET_GAME_RULE_26_4_CODEC.decode(roundTripBuf);
                assertEquals(0, roundTripBuf.readableBytes());
                assertEquals(decoded, roundTrip);
            } finally {
                roundTripBuf.release();
            }
        } finally {
            buf.release();
        }
    }

    @Test
    public void testSetGameRule26_4CodecEnforcesBounds() {
        RegistryAccess registryAccess = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);

        // Count > 256 rejected
        RegistryFriendlyByteBuf tooMany = new RegistryFriendlyByteBuf(Unpooled.buffer(), registryAccess);
        try {
            VarInt.write(tooMany, 257);
            assertThrows(DecoderException.class, () -> QuireProtocolCompat.SET_GAME_RULE_26_4_CODEC.decode(tooMany));
        } finally {
            tooMany.release();
        }

        // Negative count rejected
        RegistryFriendlyByteBuf negative = new RegistryFriendlyByteBuf(Unpooled.buffer(), registryAccess);
        try {
            VarInt.write(negative, -1);
            assertThrows(DecoderException.class, () -> QuireProtocolCompat.SET_GAME_RULE_26_4_CODEC.decode(negative));
        } finally {
            negative.release();
        }

        // Value length > 64 rejected
        RegistryFriendlyByteBuf longValue = new RegistryFriendlyByteBuf(Unpooled.buffer(), registryAccess);
        try {
            VarInt.write(longValue, 1);
            ResourceKey.streamCodec(Registries.GAME_RULE).encode(
                longValue, ResourceKey.create(Registries.GAME_RULE, Identifier.withDefaultNamespace("keep_inventory"))
            );
            ByteBufCodecs.STRING_UTF8.encode(longValue, "x".repeat(65));
            assertThrows(DecoderException.class, () -> QuireProtocolCompat.SET_GAME_RULE_26_4_CODEC.decode(longValue));
        } finally {
            longValue.release();
        }
    }

    @Test
    public void testGameProtocolsDispatchesCodecByProtocolVersion() {
        RegistryAccess registryAccess = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);

        ProtocolInfo<ServerGamePacketListener> protocol778 = GameProtocols.SERVERBOUND_TEMPLATE.bind(
            RegistryFriendlyByteBuf.decorator(registryAccess),
            new GameProtocols.Context() {
                @Override
                public boolean hasInfiniteMaterials() {
                    return false;
                }

                @Override
                public boolean canUseCommandBlocks() {
                    return true;
                }

                @Override
                public int quireProtocolVersion() {
                    return 778;
                }
            }
        );

        ProtocolInfo<ServerGamePacketListener> protocol779 = GameProtocols.SERVERBOUND_TEMPLATE.bind(
            RegistryFriendlyByteBuf.decorator(registryAccess),
            new GameProtocols.Context() {
                @Override
                public boolean hasInfiniteMaterials() {
                    return false;
                }

                @Override
                public boolean canUseCommandBlocks() {
                    return true;
                }

                @Override
                public int quireProtocolVersion() {
                    return 779;
                }
            }
        );

        var keepInventoryHolder = registryAccess.lookupOrThrow(Registries.GAME_RULE)
            .getOrThrow(ResourceKey.create(Registries.GAME_RULE, Identifier.withDefaultNamespace("keep_inventory")));
        ServerboundSetGameRulePacket packet = new ServerboundSetGameRulePacket(
            List.of(new ServerboundSetGameRulePacket.Entry(keepInventoryHolder, "true"))
        );

        // Encode via 778 protocol -> wire format must contain UTF-8 identifier ("minecraft:keep_inventory")
        ByteBuf buf778 = Unpooled.buffer();
        ByteBuf buf779 = Unpooled.buffer();
        try {
            protocol778.codec().encode(buf778, packet);
            protocol779.codec().encode(buf779, packet);

            // 778 uses string ResourceKey, so it must be longer than 779's VarInt registry ID
            assertTrue(buf778.readableBytes() > buf779.readableBytes());

            Packet<? super ServerGamePacketListener> decoded778 = protocol778.codec().decode(buf778);
            Packet<? super ServerGamePacketListener> decoded779 = protocol779.codec().decode(buf779);

            assertEquals(0, buf778.readableBytes());
            assertEquals(0, buf779.readableBytes());
            assertEquals(packet, assertInstanceOf(ServerboundSetGameRulePacket.class, decoded778));
            assertEquals(packet, assertInstanceOf(ServerboundSetGameRulePacket.class, decoded779));
        } finally {
            buf778.release();
            buf779.release();
        }
    }
}
