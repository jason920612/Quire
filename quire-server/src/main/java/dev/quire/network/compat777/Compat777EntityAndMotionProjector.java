package dev.quire.network.compat777;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.Holder;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.core.particles.ItemParticleOption;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.protocol.game.ClientboundAddEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveMobEffectPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundStopSoundPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateMobEffectPacket;
import net.minecraft.network.protocol.game.VecDelta;
import net.minecraft.network.syncher.EntityDataSerializer;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.util.random.WeightedList;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.entity.PositionStep;
import net.minecraft.world.item.ItemStack;
import net.minecraft.core.particles.ExplosionParticleInfo;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Projects entity spawning, metadata, stepped movement, position sync, explosions,
 * additive player knockback impulses, particles, sounds, and virtual Freezing mob effect
 * from Minecraft 26.4.1 (779) to Minecraft 26.3 (777).
 */
public final class Compat777EntityAndMotionProjector {
    private static final int ZOMBIE_DATA_FROSTBITE_CONVERSION_ID = 19;

    private Compat777EntityAndMotionProjector() {
    }

    public static void encodeAddEntity777(
        final RegistryFriendlyByteBuf out,
        final ClientboundAddEntityPacket packet,
        final Compat777SessionState state
    ) {
        int entityType779 = BuiltInRegistries.ENTITY_TYPE.getId(packet.getType());
        if (state != null) {
            state.trackEntity(packet.getId(), entityType779);
        }

        out.writeVarInt(packet.getId());
        out.writeUUID(packet.getUUID());
        // Uses Compat777IdMapProvider -> frostbite (57) -> zombie (154), ice_ball (70) -> snowball (123)
        ByteBufCodecs.registry(net.minecraft.core.registries.Registries.ENTITY_TYPE).encode(out, packet.getType());
        out.writeDouble(packet.getX());
        out.writeDouble(packet.getY());
        out.writeDouble(packet.getZ());
        Vec3.LP_STREAM_CODEC.encode(out, packet.getMovement());
        out.writeByte(Mth.packDegrees(packet.getXRot()));
        out.writeByte(Mth.packDegrees(packet.getYRot()));
        out.writeByte(Mth.packDegrees(packet.getYHeadRot()));

        int data = packet.getData();
        if (packet.getType() == EntityTypes.FALLING_BLOCK) {
            data = Compat777Mappings.mapBlockState(data);
        }
        out.writeVarInt(data);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void encodeSetEntityData777(
        final RegistryFriendlyByteBuf out,
        final ClientboundSetEntityDataPacket packet,
        final Compat777SessionState state
    ) {
        int entityId = packet.id();
        int entityType779 = state != null ? state.trackedEntityType779(entityId) : -1;
        if (entityType779 < 0) {
            net.minecraft.server.MinecraftServer server = net.minecraft.server.MinecraftServer.getServer();
            if (server != null) {
                for (net.minecraft.server.level.ServerLevel level : server.getAllLevels()) {
                    net.minecraft.world.entity.Entity e = level.getEntity(entityId);
                    if (e != null) {
                        entityType779 = BuiltInRegistries.ENTITY_TYPE.getId(e.getType());
                        if (state != null) {
                            state.trackEntity(entityId, entityType779);
                        }
                        break;
                    }
                }
            }
        }
        boolean isZombieLineage = Compat777Mappings.isZombieLineage(entityType779);
        boolean isZombieVillager = entityType779 == Compat777Mappings.ENTITY_ZOMBIE_VILLAGER_779;

        out.writeVarInt(entityId);
        for (SynchedEntityData.DataValue<?> entry : packet.packedItems()) {
            int id779 = entry.id();
            int id777 = id779;
            if (isZombieLineage) {
                if (id779 == ZOMBIE_DATA_FROSTBITE_CONVERSION_ID) {
                    continue; // Drop 26.4-only DATA_FROSTBITE_CONVERSION_ID
                }
                if (isZombieVillager && id779 >= 20 && id779 <= 22) {
                    id777 = id779 - 1; // Shift DATA_CONVERTING_ID / VILLAGER_DATA / VILLAGER_DATA_FINALIZED
                }
            }

            EntityDataSerializer<?> serializer = entry.serializer();
            int serializerId = EntityDataSerializers.getSerializedId(serializer);
            if (serializerId < 0) {
                continue;
            }

            out.writeByte(id777);
            out.writeVarInt(serializerId);

            Object val = entry.value();
            if (serializer == EntityDataSerializers.BLOCK_STATE && val instanceof BlockState bs) {
                out.writeVarInt(Compat777Mappings.mapBlockState(Block.getId(bs)));
            } else if (serializer == EntityDataSerializers.OPTIONAL_BLOCK_STATE && val instanceof Optional<?> opt) {
                if (opt.isEmpty()) {
                    out.writeVarInt(0);
                } else {
                    int bsId = Block.getId((BlockState) opt.get());
                    out.writeVarInt(Compat777Mappings.mapBlockState(bsId));
                }
            } else if (serializer == EntityDataSerializers.ITEM_STACK && val instanceof ItemStack stack) {
                Compat777ItemProjector.encodeOptionalItemStack777(out, stack, state);
            } else if (serializer == EntityDataSerializers.PARTICLE && val instanceof ParticleOptions po) {
                encodeParticleOptions777(out, po, state);
            } else if (serializer == EntityDataSerializers.PARTICLES && val instanceof List<?> list) {
                out.writeVarInt(list.size());
                for (Object item : list) {
                    encodeParticleOptions777(out, (ParticleOptions) item, state);
                }
            } else {
                // Remaining serializers (BYTE, INT, FLOAT, COMPONENT, VILLAGER_DATA, variants, etc.)
                // use Compat777IdMapProvider on `out` automatically!
                ((EntityDataSerializer) serializer).codec().encode(out, val);
            }
        }
        out.writeByte(ClientboundSetEntityDataPacket.EOF_MARKER);
    }

    /**
     * Encodes {@link ClientboundEntityPositionSyncPacket} in 26.3 (777) format:
     * strips {@code PositionPath.Stepped.startImmediately} and omits {@code yHeadRot}.
     */
    public static void encodeEntityPositionSync777(
        final ByteBuf rawOut,
        final ClientboundEntityPositionSyncPacket packet
    ) {
        FriendlyByteBuf out = new FriendlyByteBuf(rawOut);
        out.writeVarInt(packet.id());
        encodePositionPath777(out, packet.position());
        out.writeFloat(packet.yRot());
        out.writeFloat(packet.xRot());
        // 26.3 omits float yHeadRot (caller emits ClientboundRotateHeadPacket!)
        out.writeBoolean(packet.onGround());
    }

    public static void encodeRotateHeadFollowup777(final ByteBuf rawOut, final int entityId, final float yHeadRot) {
        FriendlyByteBuf out = new FriendlyByteBuf(rawOut);
        out.writeVarInt(entityId);
        out.writeByte(Mth.packDegrees(yHeadRot));
    }

    private static void encodePositionPath777(final FriendlyByteBuf out, final PositionPath path) {
        if (path instanceof PositionPath.Linear linear) {
            out.writeVarInt(0); // PositionPath.Type.LINEAR
            Vec3.STREAM_CODEC.encode(out, linear.endPosition());
        } else if (path instanceof PositionPath.Stepped stepped) {
            out.writeVarInt(1); // PositionPath.Type.STEPPED
            // 26.3 PositionPath.Stepped encodes ONLY List<PositionStep> (no startImmediately boolean!)
            PositionStep.STREAM_CODEC.apply(ByteBufCodecs.list()).encode(out, stepped.steps());
        } else {
            out.writeVarInt(0);
            Vec3.STREAM_CODEC.encode(out, path.endPosition());
        }
    }

    public static void encodeMoveEntityPos777(final ByteBuf rawOut, final ClientboundMoveEntityPacket.Pos packet) {
        FriendlyByteBuf out = new FriendlyByteBuf(rawOut);
        if (!(packet.getPositionDelta() instanceof VecDelta.Stepped)) {
            ClientboundMoveEntityPacket.Pos.STREAM_CODEC.encode(out, packet);
            return;
        }
        stripSteppedStartImmediately(rawOut, scratch -> ClientboundMoveEntityPacket.Pos.STREAM_CODEC.encode(new FriendlyByteBuf(scratch), packet));
    }

    public static void encodeMoveEntityPosRot777(final ByteBuf rawOut, final ClientboundMoveEntityPacket.PosRot packet) {
        FriendlyByteBuf out = new FriendlyByteBuf(rawOut);
        if (!(packet.getPositionDelta() instanceof VecDelta.Stepped)) {
            ClientboundMoveEntityPacket.PosRot.STREAM_CODEC.encode(out, packet);
            return;
        }
        stripSteppedStartImmediately(rawOut, scratch -> ClientboundMoveEntityPacket.PosRot.STREAM_CODEC.encode(new FriendlyByteBuf(scratch), packet));
    }

    private static void stripSteppedStartImmediately(final ByteBuf rawOut, final java.util.function.Consumer<ByteBuf> encoder) {
        ByteBuf scratch = Unpooled.buffer(48);
        try {
            encoder.accept(scratch);
            FriendlyByteBuf in = new FriendlyByteBuf(scratch);
            FriendlyByteBuf out = new FriendlyByteBuf(rawOut);
            // Layout in 779 when stepCount > 0: VarInt entityId, byte packedProps, boolean startImmediately, ...steps [+ yRot, xRot]
            out.writeVarInt(in.readVarInt()); // entityId
            out.writeByte(in.readByte());     // packedProperties
            in.readBoolean();                 // drop 26.4-only startImmediately!
            out.writeBytes(in, in.readableBytes());
        } finally {
            scratch.release();
        }
    }

    /**
     * Encodes {@link ClientboundExplodePacket} in 26.3 (777) format:
     * {@code (Vec3 center, float radius, int blockCount, Optional<Vec3> playerKnockback,
     * ParticleOptions explosionParticle, Holder<SoundEvent> explosionSound,
     * WeightedList<ExplosionParticleInfo> blockParticles, boolean playSound)}.
     */
    public static void encodeExplode777(
        final RegistryFriendlyByteBuf out,
        final ClientboundExplodePacket packet,
        final Compat777SessionState state
    ) {
        Vec3.STREAM_CODEC.encode(out, packet.center());
        out.writeFloat(packet.radius());
        out.writeInt(packet.blockCount());
        // Knockback in 26.4.1 is delivered separately via ClientboundAddEntityMotionPacket
        out.writeBoolean(false); // Optional.empty() playerKnockback
        ParticleOptions particle = packet.explosionParticle().orElse(ParticleTypes.EXPLOSION_EMITTER);
        encodeParticleOptions777(out, particle, state);
        Compat777ItemProjector.encodeMandatorySoundHolder777(out, packet.explosionSound());
        encodeExplosionBlockParticles777(out, packet.blockParticles(), state);
        out.writeBoolean(packet.explosionSound().isPresent()); // playSound
    }

    /**
     * Encodes a player-targeted {@link ClientboundAddEntityMotionPacket} as a silent, zero-block
     * 26.3 {@link ClientboundExplodePacket} carrying {@code playerKnockback = Optional.of(impulse)}
     * and {@code playSound = false}, preserving exact additive velocity impulse physics!
     */
    public static void encodePlayerImpulseAsSilentExplode777(
        final RegistryFriendlyByteBuf out,
        final ClientboundAddEntityMotionPacket packet,
        final Compat777SessionState state
    ) {
        // Place center far below void (-10000) so fallback particle is never visible while client still applies exact playerKnockback
        Vec3.STREAM_CODEC.encode(out, new Vec3(0.0, -10000.0, 0.0));
        out.writeFloat(0.0F);
        out.writeInt(0); // blockCount = 0
        out.writeBoolean(true); // playerKnockback present
        Vec3.STREAM_CODEC.encode(out, packet.impulse());
        encodeParticleOptions777(out, ParticleTypes.SMOKE, state);
        Compat777ItemProjector.encodeMandatorySoundHolder777(out, Optional.empty());
        out.writeVarInt(0); // empty WeightedList<ExplosionParticleInfo>
        out.writeBoolean(false); // playSound = false
    }

    private static void encodeExplosionBlockParticles777(
        final RegistryFriendlyByteBuf out,
        final WeightedList<ExplosionParticleInfo> list,
        final Compat777SessionState state
    ) {
        var unwrapped = list.unwrap();
        out.writeVarInt(unwrapped.size());
        for (var weighted : unwrapped) {
            ExplosionParticleInfo info = weighted.value();
            encodeParticleOptions777(out, info.particle(), state);
            out.writeFloat(info.scaling());
            out.writeFloat(info.speed());
            out.writeVarInt(weighted.weight());
        }
    }

    /**
     * Encodes {@link ParticleOptions} for 26.3 (777):
     * <ul>
     *   <li>{@code minecraft:freezing} (31) -> {@code minecraft:snowflake} (104, no payload)</li>
     *   <li>{@code minecraft:current_down} &amp; {@code minecraft:bubble_column_up} -> strip 26.4 {@code float} payload!</li>
     *   <li>{@link BlockParticleOption} -> remap {@code BlockState} via 37,840 LUT</li>
     *   <li>{@link ItemParticleOption} -> remap {@code ItemStack} via {@link Compat777ItemProjector}</li>
     * </ul>
     */
    public static void encodeParticleOptions777(
        final RegistryFriendlyByteBuf out,
        final ParticleOptions options,
        final Compat777SessionState state
    ) {
        ParticleType<?> type = options.getType();
        int typeId779 = BuiltInRegistries.PARTICLE_TYPE.getId(type);

        if (typeId779 == Compat777Mappings.PARTICLE_FREEZING_779) {
            out.writeVarInt(Compat777Mappings.PARTICLE_SNOWFLAKE_777);
            return;
        }
        if (typeId779 == Compat777Mappings.PARTICLE_CURRENT_DOWN_779) {
            out.writeVarInt(Compat777Mappings.PARTICLE_CURRENT_DOWN_777);
            return; // 26.3 has NO float radius payload!
        }
        if (typeId779 == Compat777Mappings.PARTICLE_BUBBLE_COLUMN_UP_779) {
            out.writeVarInt(Compat777Mappings.PARTICLE_BUBBLE_COLUMN_UP_777);
            return; // 26.3 has NO float popChance payload!
        }
        if (options instanceof BlockParticleOption bpo) {
            out.writeVarInt(Compat777Mappings.mapParticle(typeId779));
            out.writeVarInt(Compat777Mappings.mapBlockState(Block.getId(bpo.getState())));
            return;
        }
        if (options instanceof ItemParticleOption ipo) {
            out.writeVarInt(Compat777Mappings.mapParticle(typeId779));
            Compat777ItemProjector.encodeItemStack777(out, ipo.getItem().create(), state);
            return;
        }

        // All remaining particle types have identical payload layout; Compat777IdMapProvider remaps ParticleType ID!
        ParticleTypes.STREAM_CODEC.encode(out, options);
    }

    public static void encodeLevelParticles777(
        final RegistryFriendlyByteBuf out,
        final ClientboundLevelParticlesPacket packet,
        final Compat777SessionState state
    ) {
        encodeParticleOptions777(out, packet.particle(), state);
        out.writeBoolean(packet.overrideLimiter());
        out.writeBoolean(packet.alwaysShow());
        out.writeDouble(packet.x());
        out.writeDouble(packet.y());
        out.writeDouble(packet.z());
        out.writeFloat(packet.xDist());
        out.writeFloat(packet.yDist());
        out.writeFloat(packet.zDist());
        out.writeFloat(packet.xMaxSpeed());
        out.writeFloat(packet.yMaxSpeed());
        out.writeFloat(packet.zMaxSpeed());
        out.writeVarInt(packet.count());
        ClientboundLevelParticlesPacket.RandomizationType.STREAM_CODEC.encode(out, packet.randomizationType());
    }

    public static void encodeStopSound777(final ByteBuf rawOut, final ClientboundStopSoundPacket packet) {
        FriendlyByteBuf out = new FriendlyByteBuf(rawOut);
        SoundSource source = packet.getSource();
        Identifier name = packet.getName();
        int flags = 0;
        if (source != null) {
            flags |= 1;
        }
        if (name != null) {
            flags |= 2;
        }
        out.writeByte(flags);
        if (source != null) {
            out.writeEnum(source);
        }
        if (name != null) {
            String mapped = Compat777Mappings.mapSoundName(name.toString());
            out.writeIdentifier(Identifier.parse(mapped));
        }
    }

    public static boolean shouldSuppressUpdateMobEffect(
        final ClientboundUpdateMobEffectPacket packet,
        final Compat777SessionState state
    ) {
        int effId779 = BuiltInRegistries.MOB_EFFECT.getId(packet.getEffect().value());
        if (effId779 == Compat777Mappings.EFFECT_FREEZING_779) {
            if (state != null && packet.getEntityId() == state.playerEntityId()) {
                state.setVirtualFreezing(packet.getEffectDurationTicks(), packet.getEffectAmplifier());
            }
            return true;
        }
        return false;
    }

    public static boolean shouldSuppressRemoveMobEffect(
        final ClientboundRemoveMobEffectPacket packet,
        final Compat777SessionState state
    ) {
        int effId779 = BuiltInRegistries.MOB_EFFECT.getId(packet.effect().value());
        if (effId779 == Compat777Mappings.EFFECT_FREEZING_779) {
            if (state != null && packet.entityId() == state.playerEntityId()) {
                state.clearVirtualFreezing();
            }
            return true;
        }
        return false;
    }
}
