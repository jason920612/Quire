import dev.quire.network.compat777.Compat777Mappings;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Dual-JVM Official 26.3 (777) Verifier Harness.
 *
 * Runs directly on the official Mojang {@code server-26.3.jar} classpath to empirically
 * verify that EVERY mapped BlockState, Block, Item, EntityType, MenuType, DataComponentType,
 * SoundEvent, ParticleType, MobEffect, Potion, Fluid, and BlockUpdate wire encoding emitted
 * by {@link Compat777Mappings} resolves cleanly inside Mojang's genuine 26.3 runtime!
 */
public final class Verify777AgainstOfficialJar {
    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        int proto = SharedConstants.getCurrentVersion().protocolVersion();
        if (proto != 777) {
            throw new IllegalStateException("Expected official 26.3 (777) classpath, got " + proto);
        }

        // 1. Verify ALL 37,840 779 BlockStates map to valid 777 BlockStates and round-trip via 777 BlockUpdatePacket
        int stateCount777 = Block.BLOCK_STATE_REGISTRY.size();
        if (stateCount777 != Compat777Mappings.TOTAL_BLOCK_STATES_777) {
            throw new AssertionError("777 BlockState count mismatch: " + stateCount777);
        }

        RegistryAccess frozen = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        ByteBuf raw = Unpooled.buffer(32);
        BlockPos pos = new BlockPos(12, 64, -34);
        for (int s779 = 0; s779 < Compat777Mappings.TOTAL_BLOCK_STATES_779; s779++) {
            int s777 = Compat777Mappings.mapBlockState(s779);
            BlockState bs = Block.BLOCK_STATE_REGISTRY.byId(s777);
            if (bs == null) {
                throw new AssertionError("Null 777 BlockState for 779=" + s779 + " -> 777=" + s777);
            }
            raw.clear();
            FriendlyByteBuf fbuf = new FriendlyByteBuf(raw);
            fbuf.writeBlockPos(pos);
            fbuf.writeVarInt(s777);
            RegistryFriendlyByteBuf rbuf = new RegistryFriendlyByteBuf(raw, frozen);
            ClientboundBlockUpdatePacket decoded = ClientboundBlockUpdatePacket.STREAM_CODEC.decode(rbuf);
            if (decoded.getBlockState() != bs || !decoded.getPos().equals(pos) || raw.isReadable()) {
                throw new AssertionError("777 BlockUpdate decode mismatch at s779=" + s779);
            }
        }

        // 2. Verify ALL BuiltInRegistries IDs resolve non-null inside Mojang 26.3
        verifyRegistry("block", Compat777Mappings.BLOCK_779_TO_777, BuiltInRegistries.BLOCK);
        verifyRegistry("item", Compat777Mappings.ITEM_779_TO_777, BuiltInRegistries.ITEM);
        verifyRegistry("entity_type", Compat777Mappings.ENTITY_779_TO_777, BuiltInRegistries.ENTITY_TYPE);
        verifyRegistry("menu", Compat777Mappings.MENU_779_TO_777, BuiltInRegistries.MENU);
        verifyRegistry("sound_event", Compat777Mappings.SOUND_779_TO_777, BuiltInRegistries.SOUND_EVENT);
        verifyRegistry("particle_type", Compat777Mappings.PARTICLE_779_TO_777, BuiltInRegistries.PARTICLE_TYPE);
        verifyRegistry("fluid", Compat777Mappings.FLUID_779_TO_777, BuiltInRegistries.FLUID);
        verifyRegistryAllowDrop("data_component_type", Compat777Mappings.DATA_COMPONENT_779_TO_777, BuiltInRegistries.DATA_COMPONENT_TYPE);
        verifyRegistryAllowDrop("mob_effect", Compat777Mappings.MOB_EFFECT_779_TO_777, BuiltInRegistries.MOB_EFFECT);
        verifyRegistryAllowDrop("potion", Compat777Mappings.POTION_779_TO_777, BuiltInRegistries.POTION);
        verifyRegistry("command_argument_type", Compat777Mappings.COMMAND_ARG_779_TO_777, BuiltInRegistries.COMMAND_ARGUMENT_TYPE);

        System.out.println("PASS: Official Mojang 26.3 (777) runtime verified all 37,840 BlockStates + 11 registries (fingerprint=" + Compat777Mappings.FINGERPRINT + ")");
    }

    private static void verifyRegistry(String name, int[] lut, net.minecraft.core.IdMap<?> reg) {
        for (int i = 0; i < lut.length; i++) {
            int mapped = lut[i];
            if (mapped < 0 || reg.byId(mapped) == null) {
                throw new AssertionError("Invalid 777 " + name + " mapping: 779=" + i + " -> 777=" + mapped);
            }
        }
    }

    private static void verifyRegistryAllowDrop(String name, int[] lut, net.minecraft.core.IdMap<?> reg) {
        for (int i = 0; i < lut.length; i++) {
            int mapped = lut[i];
            if (mapped == -1) {
                continue;
            }
            if (mapped < 0 || reg.byId(mapped) == null) {
                throw new AssertionError("Invalid 777 " + name + " mapping: 779=" + i + " -> 777=" + mapped);
            }
        }
    }
}
