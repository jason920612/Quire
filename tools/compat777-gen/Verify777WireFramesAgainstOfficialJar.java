import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.io.DataInputStream;
import java.io.FileInputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.configuration.ClientConfigurationPacketListener;
import net.minecraft.network.protocol.configuration.ConfigurationProtocols;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBlockEventPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundCommandsPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import net.minecraft.network.protocol.game.ClientboundLevelEventPacket;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundMerchantOffersPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import net.minecraft.network.protocol.game.ClientboundRecipeBookAddPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundStopSoundPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAdvancementsPacket;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.inventory.MenuType;

/**
 * Dual-JVM Official Mojang 26.3 (protocol 777) Wire Frame Verifier.
 *
 * <p>Reads framed packets emitted by Quire 26.4.1's {@code Compat777PacketEncoder} and decodes
 * EVERY SINGLE FRAME using unmodified Mojang {@code server-26.3.jar}'s real
 * {@link ConfigurationProtocols#CLIENTBOUND} and {@link GameProtocols#CLIENTBOUND_TEMPLATE},
 * asserting ZERO decode exceptions, ZERO trailing unread bytes, and exact semantic fields!
 */
public final class Verify777WireFramesAgainstOfficialJar {
    public static void main(final String[] args) throws Exception {
        if (args.length != 1) {
            System.err.println("Usage: Verify777WireFramesAgainstOfficialJar <frames.bin>");
            System.exit(2);
        }

        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        RegistryAccess.Frozen builtinAccess = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        var repo = ServerPacksSource.createVanillaTrustedRepository();
        repo.reload();
        repo.setSelected(List.of("vanilla"));
        var rm = new MultiPackResourceManager(PackType.SERVER_DATA, repo.openAllSelected());
        var pendingTags = net.minecraft.tags.TagLoader.loadTagsForExistingRegistries(rm, builtinAccess);
        List<HolderLookup.RegistryLookup<?>> builtinLookups = net.minecraft.tags.TagLoader.buildUpdatedLookups(builtinAccess, pendingTags);
        RegistryAccess.Frozen worldAccess = RegistryDataLoader.load(
            rm, builtinLookups, RegistryDataLoader.WORLD_REGISTRIES, Runnable::run
        ).join();
        Map<ResourceKey<? extends Registry<?>>, Registry<?>> merged = new HashMap<>();
        builtinAccess.registries().forEach(e -> merged.put(e.key(), e.value()));
        worldAccess.registries().forEach(e -> merged.put(e.key(), e.value()));
        RegistryAccess.Frozen fullAccess = new RegistryAccess.ImmutableRegistryAccess(merged).freeze();
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(fullAccess)
            .forEach(net.minecraft.core.component.DataComponentInitializers.PendingComponents::apply);

        ProtocolInfo<ClientConfigurationPacketListener> cfgProto = ConfigurationProtocols.CLIENTBOUND;
        ProtocolInfo<ClientGamePacketListener> playProto = GameProtocols.CLIENTBOUND_TEMPLATE.bind(
            RegistryFriendlyByteBuf.decorator(fullAccess)
        );

        int total = 0;
        try (DataInputStream in = new DataInputStream(new FileInputStream(args[0]))) {
            int count = in.readInt();
            for (int i = 0; i < count; i++) {
                String label = in.readUTF();
                String phase = in.readUTF(); // "CONFIG" or "PLAY"
                int len = in.readInt();
                byte[] bytes = new byte[len];
                in.readFully(bytes);

                ByteBuf buf = Unpooled.wrappedBuffer(bytes);
                Packet<?> decoded;
                try {
                    if ("CONFIG".equals(phase)) {
                        decoded = cfgProto.codec().decode(buf);
                    } else if ("PLAY".equals(phase)) {
                        decoded = playProto.codec().decode(buf);
                    } else {
                        throw new IllegalArgumentException("Unknown phase: " + phase);
                    }
                    if (buf.readableBytes() != 0) {
                        throw new AssertionError(
                            "Frame [" + label + "] left " + buf.readableBytes() + " trailing unread bytes after 26.3 decode ("
                                + decoded.getClass().getSimpleName() + ")"
                        );
                    }
                } catch (Throwable t) {
                    throw new AssertionError("Official 26.3 decoder FAILED on frame [" + label + "] (" + len + " bytes): " + t, t);
                } finally {
                    buf.release();
                }

                // Semantic spot-checks using real 26.3 decoded objects
                verifySemantics(label, decoded);
                System.out.println("  [OK 26.3] " + label + " -> " + decoded.getClass().getSimpleName() + " (" + len + " bytes, 0 trailing)");
                total++;
            }
        }

        System.out.println("PASS: Official Mojang 26.3 (777) decoded all " + total + " framed Compat777 packets with 0 errors and 0 trailing bytes!");
    }

    private static void verifySemantics(final String label, final Packet<?> pkt) {
        if ("open_screen_jukebox".equals(label)) {
            ClientboundOpenScreenPacket p = (ClientboundOpenScreenPacket) pkt;
            if (p.getType() != MenuType.GENERIC_9x3) {
                throw new AssertionError("Expected GENERIC_9x3, got " + p.getType());
            }
        } else if ("add_entity_frostbite".equals(label)) {
            ClientboundAddEntityPacket p = (ClientboundAddEntityPacket) pkt;
            if (p.getType() != EntityTypes.ZOMBIE) {
                throw new AssertionError("Expected ZOMBIE, got " + p.getType());
            }
        } else if ("add_entity_ice_ball".equals(label)) {
            ClientboundAddEntityPacket p = (ClientboundAddEntityPacket) pkt;
            if (p.getType() != EntityTypes.SNOWBALL) {
                throw new AssertionError("Expected SNOWBALL, got " + p.getType());
            }
        } else if ("entity_data_zombie_villager".equals(label)) {
            ClientboundSetEntityDataPacket p = (ClientboundSetEntityDataPacket) pkt;
            if (p.packedItems().size() != 2 || p.packedItems().get(0).id() != 19 || p.packedItems().get(1).id() != 21) {
                throw new AssertionError("Unexpected ZombieVillager metadata IDs: " + p.packedItems());
            }
        } else if ("explode_bridge_impulse".equals(label)) {
            ClientboundExplodePacket p = (ClientboundExplodePacket) pkt;
            if (p.playerKnockback().isEmpty() || Math.abs(p.playerKnockback().get().y - 0.85) > 1e-6) {
                throw new AssertionError("Unexpected impulse knockback: " + p.playerKnockback());
            }
        } else if ("commands_tree".equals(label)) {
            if (!(pkt instanceof ClientboundCommandsPacket)) {
                throw new AssertionError("Expected ClientboundCommandsPacket");
            }
        } else if ("slot_snow_bricks".equals(label)) {
            ClientboundContainerSetSlotPacket p = (ClientboundContainerSetSlotPacket) pkt;
            if (p.getItem().isEmpty() || p.getItem().getCount() != 16) {
                throw new AssertionError("Expected 16 projected snow_bricks, got " + p.getItem());
            }
        } else if ("merchant_offers_ice_crystal".equals(label)) {
            ClientboundMerchantOffersPacket p = (ClientboundMerchantOffersPacket) pkt;
            if (p.getOffers().size() != 1) {
                throw new AssertionError("Expected 1 merchant offer");
            }
        }
    }
}
