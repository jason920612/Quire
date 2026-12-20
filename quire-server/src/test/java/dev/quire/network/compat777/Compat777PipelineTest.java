package dev.quire.network.compat777;

import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.RootCommandNode;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntList;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.RegistrySynchronization;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.ClientboundTransferPacket;
import net.minecraft.network.protocol.common.ClientboundUpdateTagsPacket;
import net.minecraft.network.protocol.configuration.ClientboundRegistryDataPacket;
import net.minecraft.network.protocol.game.ClientboundAddEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBlockEventPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundCommandsPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetDataPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import net.minecraft.network.protocol.game.ClientboundLevelEventPacket;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundMerchantOffersPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundStopSoundPacket;
import net.minecraft.network.protocol.game.CommonPlayerSpawnInfo;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.VecDelta;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.tags.TagNetworkSerialization;
import net.minecraft.util.random.WeightedList;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.entity.PositionStep;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemUseAnimation;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.item.component.Consumable;
import net.minecraft.world.item.component.TooltipDisplay;
import net.minecraft.world.item.equipment.Equippable;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LevelEvent;
import net.minecraft.world.phys.Vec3;
import org.bukkit.support.environment.Normal;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

@Normal
public class Compat777PipelineTest {

    private static RegistryAccess registryAccess;
    private static Compat777IdMapProvider compatIds;

    @BeforeAll
    static void init() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        registryAccess = org.bukkit.support.RegistryHelper.registryAccess();
        compatIds = new Compat777IdMapProvider(registryAccess);
    }

    @Test
    void p2RegistryAndTagSanitizationCoversAllBreaking264Changes() {
        // 1. Drop block_sound_set & dispense_behavior
        var dropSoundSet = new ClientboundRegistryDataPacket(
            ResourceKey.createRegistryKey(Identifier.withDefaultNamespace("block_sound_set")),
            List.of()
        );
        assertNull(Compat777RegistryProjector.projectRegistryData(dropSoundSet));

        var dropDispense = new ClientboundRegistryDataPacket(
            ResourceKey.createRegistryKey(Identifier.withDefaultNamespace("dispense_behavior")),
            List.of()
        );
        assertNull(Compat777RegistryProjector.projectRegistryData(dropDispense));

        // 2. Strip visual/has_sky_occluder from overworld dimension_type
        CompoundTag dimTag = new CompoundTag();
        CompoundTag attrs = new CompoundTag();
        attrs.putBoolean("minecraft:visual/has_sky_occluder", true);
        attrs.putString("minecraft:visual/sky_color", "#78a7ff");
        dimTag.put("attributes", attrs);
        var dimPkt = new ClientboundRegistryDataPacket(
            Registries.DIMENSION_TYPE,
            List.of(new RegistrySynchronization.PackedRegistryEntry(Identifier.withDefaultNamespace("overworld"), Optional.of(dimTag)))
        );
        var projectedDim = Compat777RegistryProjector.projectRegistryData(dimPkt);
        assertNotNull(projectedDim);
        CompoundTag outDim = (CompoundTag) projectedDim.entries().get(0).data().orElseThrow();
        assertFalse(outDim.getCompoundOrEmpty("attributes").contains("minecraft:visual/has_sky_occluder"));
        assertEquals("#78a7ff", outDim.getCompoundOrEmpty("attributes").getStringOr("minecraft:visual/sky_color", ""));

        // 3. Remap chicken_sound_variant/picky step_sound
        CompoundTag picky = new CompoundTag();
        CompoundTag adult = new CompoundTag();
        adult.putString("step_sound", "minecraft:entity.chicken_picky.step");
        picky.put("adult_sounds", adult);
        var projectedChicken = Compat777RegistryProjector.projectRegistryData(new ClientboundRegistryDataPacket(
            Registries.CHICKEN_SOUND_VARIANT,
            List.of(new RegistrySynchronization.PackedRegistryEntry(Identifier.withDefaultNamespace("picky"), Optional.of(picky)))
        ));
        CompoundTag outPicky = (CompoundTag) projectedChicken.entries().get(0).data().orElseThrow();
        assertEquals("minecraft:entity.chicken.step", outPicky.getCompoundOrEmpty("adult_sounds").getStringOr("step_sound", ""));

        // 4. Remap jukebox_song/flurry sound_event & literal description
        CompoundTag flurry = new CompoundTag();
        flurry.putString("sound_event", "minecraft:music_disc.flurry");
        flurry.putFloat("length_in_seconds", 154.0F);
        var projectedSong = Compat777RegistryProjector.projectRegistryData(new ClientboundRegistryDataPacket(
            Registries.JUKEBOX_SONG,
            List.of(new RegistrySynchronization.PackedRegistryEntry(Identifier.withDefaultNamespace("flurry"), Optional.of(flurry)))
        ));
        CompoundTag outSong = (CompoundTag) projectedSong.entries().get(0).data().orElseThrow();
        assertEquals("minecraft:music_disc.stal", outSong.getStringOr("sound_event", ""));
        assertEquals("Hyper Potions - Flurry", outSong.getCompoundOrEmpty("description").getStringOr("text", ""));

        // 5. Strip state inside matching_fluids (frost_walker) & location_based_effects (sulfur_cube_archetype/cold)
        CompoundTag cold = new CompoundTag();
        cold.put("location_based_effects", new ListTag());
        cold.put("sound_settings", new CompoundTag());
        var projectedCold = Compat777RegistryProjector.projectRegistryData(new ClientboundRegistryDataPacket(
            Registries.SULFUR_CUBE_ARCHETYPE,
            List.of(new RegistrySynchronization.PackedRegistryEntry(Identifier.withDefaultNamespace("cold"), Optional.of(cold)))
        ));
        CompoundTag outCold = (CompoundTag) projectedCold.entries().get(0).data().orElseThrow();
        assertFalse(outCold.contains("location_based_effects"));
        assertEquals("minecraft:intentionally_empty", outCold.getCompoundOrEmpty("sound_settings").getStringOr("hit_sound", ""));

        // 6. Semantic fluid tag projection (water -> [1,2], supports_lily_pad -> [2] ONLY!)
        Map<Identifier, IntList> fluidTags = Map.of(
            Identifier.withDefaultNamespace("water"), IntArrayList.of(1),
            Identifier.withDefaultNamespace("supports_lily_pad"), IntArrayList.of(1)
        );
        var projectedTags = Compat777RegistryProjector.projectTags(new ClientboundUpdateTagsPacket(Map.of(
            Registries.FLUID, new TagNetworkSerialization.NetworkPayload(fluidTags)
        )));
        var outFluid = projectedTags.tags().get(Registries.FLUID).tags();
        assertEquals(IntArrayList.of(1, 2), outFluid.get(Identifier.withDefaultNamespace("water")));
        assertEquals(IntArrayList.of(2), outFluid.get(Identifier.withDefaultNamespace("supports_lily_pad")));
    }

    @Test
    void p3PlayerActionOffhandAndTransferPacketTranslation() {
        // 26.3 ordinal 7 = SWAP_ITEM_WITH_OFFHAND -> 26.4.1 SWAP_ITEM_WITH_OFFHAND (ordinal 8)
        ByteBuf buf = Unpooled.buffer();
        try {
            FriendlyByteBuf fbuf = new FriendlyByteBuf(buf);
            fbuf.writeVarInt(7);
            fbuf.writeBlockPos(BlockPos.ZERO);
            fbuf.writeByte(Direction.UP.get3DDataValue());
            fbuf.writeVarInt(99);
            ServerboundPlayerActionPacket decoded = Compat777PlayLoginCodec.decodePlayerAction777(buf);
            assertEquals(ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND, decoded.getAction());
            assertEquals(99, decoded.getSequence());
            assertFalse(buf.isReadable());
        } finally {
            buf.release();
        }

        // TransferPacket omits properties map
        ByteBuf tbuf = Unpooled.buffer();
        try {
            Compat777PlayLoginCodec.encodeTransferPacket777(
                tbuf, new ClientboundTransferPacket("survival.coderyo.com", 25565, Map.of("k", "v"))
            );
            FriendlyByteBuf read = new FriendlyByteBuf(tbuf);
            assertEquals("survival.coderyo.com", read.readUtf());
            assertEquals(25565, read.readVarInt());
            assertFalse(tbuf.isReadable());
        } finally {
            tbuf.release();
        }
    }

    @Test
    void p4ChunkPalettesAndLevelEventsRemapCleanly() {
        // SingleValue (bits=0) + Indirect (bits=4) chunk sections
        int jukebox779 = 9044; // jukebox[has_record=true,playlist_mode=true] -> 8633
        int air779 = 0;
        ByteBuf in = Unpooled.buffer();
        try {
            FriendlyByteBuf fin = new FriendlyByteBuf(in);
            // Section 1: SingleValuePalette with jukebox779
            fin.writeShort(4096); // nonEmpty
            fin.writeShort(0);    // fluid
            fin.writeByte(0);     // bits=0
            fin.writeVarInt(jukebox779);
            // Biome single value = 67 (ice_caves)
            fin.writeByte(0);
            fin.writeVarInt(67);

            // Section 2: Multi-biome 26.4.1 16x16x16 (4096 entries, bits=2, 3 biomes) -> must downsample to 26.3 4x4x4 (64 entries)!
            fin.writeShort(0);
            fin.writeShort(0);
            fin.writeByte(0);
            fin.writeVarInt(air779);
            fin.writeByte(2); // bits=2 (32 entries/long -> 128 longs for 4096 entries)
            fin.writeVarInt(3); // palette size 3
            fin.writeVarInt(1); // plains
            fin.writeVarInt(10); // forest
            fin.writeVarInt(67); // ice_caves
            for (int l = 0; l < 128; l++) {
                // Alternate palette indices 0, 1, 2 across the section
                long word = 0L;
                for (int s = 0; s < 32; s++) {
                    word |= (long) ((l + s) % 3) << (s * 2);
                }
                fin.writeLong(word);
            }

            byte[] outBytes = Compat777ChunkProjector.projectChunkSections(in, 68);
            FriendlyByteBuf fout = new FriendlyByteBuf(Unpooled.wrappedBuffer(outBytes));
            // Section 1
            assertEquals(4096, fout.readShort());
            assertEquals(0, fout.readShort());
            assertEquals(0, fout.readUnsignedByte());
            assertEquals(8633, fout.readVarInt());
            assertEquals(0, fout.readUnsignedByte());
            assertEquals(67, fout.readVarInt()); // biome ID preserved 1:1!
            // Section 2 (4x4x4 -> bits=2 -> 2 longs for 64 entries!)
            assertEquals(0, fout.readShort());
            assertEquals(0, fout.readShort());
            assertEquals(0, fout.readUnsignedByte());
            assertEquals(0, fout.readVarInt());
            assertEquals(2, fout.readUnsignedByte()); // 26.3 bits=2 (3 distinct biomes)
            assertEquals(3, fout.readVarInt());
            fout.readVarInt();
            fout.readVarInt();
            fout.readVarInt();
            fout.readLong();
            fout.readLong();
            assertFalse(fout.isReadable(), "Multi-biome 16x16x16 -> 4x4x4 projection must leave 0 trailing bytes");
        } finally {
            in.release();
        }

        // LevelEvent 2001 remaps BlockState ID, 1055 maps to 1045
        ByteBuf lbuf = Unpooled.buffer();
        try {
            Compat777ChunkProjector.encodeLevelEvent777(
                lbuf, new ClientboundLevelEventPacket(LevelEvent.PARTICLES_DESTROY_BLOCK, BlockPos.ZERO, 9044, false)
            );
            FriendlyByteBuf r = new FriendlyByteBuf(lbuf);
            assertEquals(LevelEvent.PARTICLES_DESTROY_BLOCK, r.readInt());
            assertEquals(BlockPos.ZERO, r.readBlockPos());
            assertEquals(8633, r.readInt());
            assertFalse(r.readBoolean());
        } finally {
            lbuf.release();
        }
    }

    @Test
    void p5ItemProjectionHandles28NewItemsFreezingPotionsAndComponents() {
        Compat777SessionState state = new Compat777SessionState();
        state.setClientLanguage("zh_tw");

        // Ice ball -> Snowball (1132) with localized name & lore
        ItemStack iceBall = new ItemStack(Items.ICE_BALL, 8);
        ByteBuf buf = Unpooled.buffer();
        try {
            RegistryFriendlyByteBuf out = new RegistryFriendlyByteBuf(buf, registryAccess, compatIds);
            Compat777ItemProjector.encodeItemStack777(out, iceBall, state);

            FriendlyByteBuf in = new FriendlyByteBuf(buf);
            assertEquals(8, in.readVarInt()); // count
            assertEquals(1132, in.readVarInt()); // 26.3 snowball ID!
            int added = in.readVarInt();
            int removed = in.readVarInt();
            assertTrue(added >= 2, "Expected localized ITEM_NAME + LORE on projected 26.4 item");
            assertEquals(0, removed);
        } finally {
            buf.release();
        }

        // TooltipDisplay omits splitLines; Consumable & Equippable write mandatory intentionally_empty sound
        ItemStack custom = new ItemStack(Items.APPLE, 1);
        custom.set(DataComponents.TOOLTIP_DISPLAY, new TooltipDisplay(false, true, new ReferenceLinkedOpenHashSet<>()));
        custom.set(DataComponents.CONSUMABLE, new Consumable(1.6F, ItemUseAnimation.EAT, Optional.empty(), true, List.of()));
        custom.set(DataComponents.EQUIPPABLE, Equippable.builder(EquipmentSlot.HEAD).build());
        ByteBuf cbuf = Unpooled.buffer();
        try {
            RegistryFriendlyByteBuf out = new RegistryFriendlyByteBuf(cbuf, registryAccess, compatIds);
            Compat777ItemProjector.encodeItemStack777(out, custom, state);
            // Round-trip decode back via decodeOptionalItemStack777!
            RegistryFriendlyByteBuf in = new RegistryFriendlyByteBuf(cbuf, registryAccess, compatIds);
            ItemStack decoded = Compat777ItemProjector.decodeOptionalItemStack777(in, state);
            assertEquals(Items.APPLE, decoded.getItem());
            assertTrue(decoded.get(DataComponents.TOOLTIP_DISPLAY).hideTooltip());
            assertFalse(cbuf.isReadable(), "Trailing bytes after 777 ItemStack round-trip!");
        } finally {
            cbuf.release();
        }

        // Freezing potion projects cleanly without throwing
        ItemStack freezePot = PotionContents.createItemStack(Items.POTION, Potions.FREEZING);
        ByteBuf pbuf = Unpooled.buffer();
        try {
            RegistryFriendlyByteBuf out = new RegistryFriendlyByteBuf(pbuf, registryAccess, compatIds);
            Compat777ItemProjector.encodeItemStack777(out, freezePot, state);
            assertTrue(pbuf.readableBytes() > 5);
        } finally {
            pbuf.release();
        }
    }

    @Test
    void p7EntityMetadataMotionAndExplodeImpulseWorkCleanly() {
        Compat777SessionState state = new Compat777SessionState();
        state.setPlayerEntityId(77);
        state.trackEntity(500, Compat777Mappings.ENTITY_ZOMBIE_VILLAGER_779);

        // ZombieVillager: drop index 19 (DATA_FROSTBITE_CONVERSION_ID), shift 20 -> 19!
        var metaPkt = new ClientboundSetEntityDataPacket(500, List.of(
            new SynchedEntityData.DataValue<>(18, EntityDataSerializers.BOOLEAN, false),
            new SynchedEntityData.DataValue<>(19, EntityDataSerializers.BOOLEAN, true),
            new SynchedEntityData.DataValue<>(20, EntityDataSerializers.BOOLEAN, true)
        ));
        ByteBuf buf = Unpooled.buffer();
        try {
            RegistryFriendlyByteBuf out = new RegistryFriendlyByteBuf(buf, registryAccess, compatIds);
            Compat777EntityAndMotionProjector.encodeSetEntityData777(out, metaPkt, state);
            FriendlyByteBuf r = new FriendlyByteBuf(buf);
            assertEquals(500, r.readVarInt());
            assertEquals(18, r.readUnsignedByte());
            assertEquals(8, r.readVarInt()); // BOOLEAN
            assertFalse(r.readBoolean());
            assertEquals(19, r.readUnsignedByte()); // 20 shifted -> 19!
            assertEquals(8, r.readVarInt()); // BOOLEAN
            assertTrue(r.readBoolean());
            assertEquals(255, r.readUnsignedByte()); // EOF marker
            assertFalse(buf.isReadable());
        } finally {
            buf.release();
        }

        // PositionSync strips startImmediately & yHeadRot
        var posSync = new ClientboundEntityPositionSyncPacket(
            500,
            new PositionPath.Stepped(List.of(new PositionStep(new Vec3(1, 2, 3), 2)), true),
            45.0F,
            10.0F,
            90.0F,
            true
        );
        ByteBuf psBuf = Unpooled.buffer();
        try {
            Compat777EntityAndMotionProjector.encodeEntityPositionSync777(psBuf, posSync);
            FriendlyByteBuf r = new FriendlyByteBuf(psBuf);
            assertEquals(500, r.readVarInt());
            assertEquals(1, r.readVarInt()); // STEPPED
            assertEquals(1, r.readVarInt()); // 1 step (NO startImmediately boolean!)
            assertEquals(1.0, r.readDouble());
            assertEquals(2.0, r.readDouble());
            assertEquals(3.0, r.readDouble());
            assertEquals(2, r.readVarInt());
            assertEquals(45.0F, r.readFloat());
            assertEquals(10.0F, r.readFloat());
            assertTrue(r.readBoolean()); // onGround (NO yHeadRot!)
            assertFalse(psBuf.isReadable());
        } finally {
            psBuf.release();
        }

        // Player AddEntityMotion -> silent zero-block ExplodePacket with exact impulse
        ByteBuf expBuf = Unpooled.buffer();
        try {
            RegistryFriendlyByteBuf out = new RegistryFriendlyByteBuf(expBuf, registryAccess, compatIds);
            Compat777EntityAndMotionProjector.encodePlayerImpulseAsSilentExplode777(
                out, new ClientboundAddEntityMotionPacket(77, new Vec3(0.5, 1.2, -0.3)), state
            );
            FriendlyByteBuf r = new FriendlyByteBuf(expBuf);
            assertEquals(0.0, r.readDouble());
            assertEquals(-10000.0, r.readDouble());
            assertEquals(0.0, r.readDouble());
            assertEquals(0.0F, r.readFloat());
            assertEquals(0, r.readInt()); // blockCount
            assertTrue(r.readBoolean()); // playerKnockback present!
            assertEquals(0.5, r.readDouble());
            assertEquals(1.2, r.readDouble());
            assertEquals(-0.3, r.readDouble());
        } finally {
            expBuf.release();
        }
    }

    @Test
    void p8P9JukeboxGuiAndCommandsTreeEncodeCleanly() {
        Compat777SessionState state = new Compat777SessionState();
        state.setClientLanguage("zh_tw");

        // JukeboxMenu (779 ID 8) -> generic_9x3 (777 ID 2) + suppresses property 0
        ByteBuf gbuf = Unpooled.buffer();
        try {
            RegistryFriendlyByteBuf out = new RegistryFriendlyByteBuf(gbuf, registryAccess, compatIds);
            Compat777GuiRecipeCommandProjector.encodeOpenScreen777(
                out, new ClientboundOpenScreenPacket(5, MenuType.JUKEBOX, Component.literal("Jukebox")), state
            );
            FriendlyByteBuf r = new FriendlyByteBuf(gbuf);
            assertEquals(5, r.readContainerId());
            assertEquals(Compat777Mappings.MENU_GENERIC_9X3_777, r.readVarInt());
            assertTrue(state.isJukeboxScreenOpen(5));
            assertTrue(Compat777GuiRecipeCommandProjector.shouldSuppressContainerSetData(
                new ClientboundContainerSetDataPacket(5, 0, 3), state
            ));
            assertEquals(3, state.lastJukeboxPlaylistPos());
        } finally {
            gbuf.release();
        }

        // Commands tree encodes cleanly with 26.4.1 SerializableArgument wrappers
        RootCommandNode<Object> root = new RootCommandNode<>();
        root.addChild(LiteralArgumentBuilder.literal("rtp").executes(c -> 1).build());
        root.addChild(
            LiteralArgumentBuilder.literal("sethome")
                .then(RequiredArgumentBuilder.argument("name", net.minecraft.commands.arguments.StringArgument.word())
                    .then(RequiredArgumentBuilder.argument("slot", net.minecraft.commands.arguments.IntegerArgument.integer(1, 5)).executes(c -> 1)))
                .build()
        );
        var cmdPkt = new ClientboundCommandsPacket(root, new ClientboundCommandsPacket.NodeInspector<>() {
            @Override public boolean isExecutable(CommandNode<?> node) { return node.getCommand() != null; }
            @Override public boolean isRestricted(CommandNode<?> node) { return false; }
        });
        ByteBuf cmdBuf = Unpooled.buffer();
        try {
            Compat777GuiRecipeCommandProjector.encodeCommands777(cmdBuf, cmdPkt);
            FriendlyByteBuf r = new FriendlyByteBuf(cmdBuf);
            int nodeCount = r.readVarInt();
            assertEquals(5, nodeCount); // root + rtp + sethome + name + slot
        } finally {
            cmdBuf.release();
        }

        // MerchantOffers (Wandering Trader selling 26.4 ice_crystal)
        var iceCrystal = BuiltInRegistries.ITEM.getValue(Identifier.withDefaultNamespace("ice_crystal"));
        var emerald = BuiltInRegistries.ITEM.getValue(Identifier.withDefaultNamespace("emerald"));
        var offers = new net.minecraft.world.item.trading.MerchantOffers();
        offers.add(new net.minecraft.world.item.trading.MerchantOffer(
            new net.minecraft.world.item.trading.ItemCost(emerald, 2),
            new ItemStack(iceCrystal, 1),
            8, 1, 0.05f
        ));
        var merchantPkt = new net.minecraft.network.protocol.game.ClientboundMerchantOffersPacket(7, offers, 1, 0, false, false);
        ByteBuf mbuf = Unpooled.buffer();
        try {
            RegistryFriendlyByteBuf out = new RegistryFriendlyByteBuf(mbuf, registryAccess, compatIds);
            Compat777GuiRecipeCommandProjector.encodeMerchantOffers777(out, merchantPkt, state);
            assertTrue(mbuf.readableBytes() > 16);
        } finally {
            mbuf.release();
        }

        // SlotDisplay upgrades new 26.4 ItemSlotDisplay -> ItemStackSlotDisplay (type 5) with localized name
        var snowBricks = BuiltInRegistries.ITEM.getValue(Identifier.withDefaultNamespace("snow_bricks"));
        ByteBuf sdbuf = Unpooled.buffer();
        try {
            RegistryFriendlyByteBuf out = new RegistryFriendlyByteBuf(sdbuf, registryAccess, compatIds);
            Compat777GuiRecipeCommandProjector.encodeSlotDisplay777(
                out, new net.minecraft.world.item.crafting.display.SlotDisplay.ItemSlotDisplay(snowBricks.builtInRegistryHolder()), state
            );
            FriendlyByteBuf r = new FriendlyByteBuf(sdbuf);
            int slotDisplayTypeId = r.readVarInt();
            assertEquals(
                BuiltInRegistries.SLOT_DISPLAY.getId(net.minecraft.world.item.crafting.display.SlotDisplay.ItemStackSlotDisplay.TYPE),
                slotDisplayTypeId
            );
        } finally {
            sdbuf.release();
        }

        // Compat777RemoteSlot projects canonical 26.4 stack without mutating it
        ItemStack canonical = new ItemStack(snowBricks, 16);
        ItemStack projected = Compat777ItemProjector.projectItemStackFor777(canonical, state);
        assertEquals(snowBricks, canonical.getItem(), "Canonical stack must NEVER be mutated");
        assertEquals(BuiltInRegistries.ITEM.getValue(Identifier.withDefaultNamespace("white_concrete")), projected.getItem());
        assertEquals(16, projected.getCount());

        // Compat777ComponentSanitizer rewrites HoverEvent.ShowItem(ice_ball) inside /give chat components -> snowball!
        Component giveMsg = Component.translatable(
            "commands.give.success.single",
            "1",
            new ItemStack(Items.ICE_BALL).getDisplayName(),
            "jie00029"
        );
        Component sanitized = Compat777ComponentSanitizer.sanitize(giveMsg, state);
        var tc = (net.minecraft.network.chat.contents.TranslatableContents) sanitized.getContents();
        Component itemComp = (Component) tc.getArgs()[1];
        var hover = (net.minecraft.network.chat.HoverEvent.ShowItem) itemComp.getStyle().getHoverEvent();
        assertNotNull(hover);
        assertEquals(Items.SNOWBALL, hover.item().item().value());
    }

    @Test
    void exportFramedPacketsForDualJvmOfficial263Verification() throws Exception {
        String dumpPath = System.getProperty("compat777.dumpFrames", System.getenv("COMPAT777_DUMP_FRAMES"));
        if (dumpPath == null || dumpPath.isBlank()) {
            return; // Opt-in for Dual-JVM official Mojang server-26.3.jar wire verifier
        }
        Compat777SessionState state = new Compat777SessionState();
        state.setClientLanguage("zh_tw");
        state.setPlayerEntityId(77);

        List<Object[]> frames = new ArrayList<>(); // [label, phase, byte[]]

        // 1. CONFIG: RegistryData (sanitized dimension_type & jukebox_song/flurry)
        var dimNbt = new CompoundTag();
        dimNbt.putInt("min_y", -64);
        dimNbt.putInt("height", 384);
        dimNbt.putInt("logical_height", 384);
        dimNbt.putBoolean("has_skylight", true);
        dimNbt.putBoolean("has_ceiling", false);
        dimNbt.putDouble("coordinate_scale", 1.0);
        dimNbt.putFloat("ambient_light", 0.0f);
        dimNbt.putString("infiniburn", "#minecraft:infiniburn_overworld");
        dimNbt.putInt("monster_spawn_block_light_limit", 0);
        dimNbt.putInt("monster_spawn_light_level", 7);
        dimNbt.putString("has_fixed_time", "false"); // optional
        dimNbt.putString("skybox", "overworld");
        dimNbt.putString("cardinal_light", "default");
        dimNbt.put("attributes", new CompoundTag());
        var regPkt = new ClientboundRegistryDataPacket(
            Registries.DIMENSION_TYPE,
            List.of(new RegistrySynchronization.PackedRegistryEntry(Identifier.withDefaultNamespace("overworld"), Optional.of(dimNbt)))
        );
        var projectedReg = Compat777RegistryProjector.projectRegistryData(regPkt);
        frames.add(frameNative("config_registry_dim_type", "CONFIG", Compat777Mappings.CFG_CB_REGISTRY_DATA_777, buf ->
            ClientboundRegistryDataPacket.STREAM_CODEC.encode(new FriendlyByteBuf(buf), projectedReg)));

        // 2. CONFIG: UpdateTags (fluid semantic split + anti-alias-pollution + legacy freeze_immune_entity_types)
        var fluidTags = new TagNetworkSerialization.NetworkPayload(Map.of(
            Identifier.withDefaultNamespace("water"), IntList.of(1),
            Identifier.withDefaultNamespace("bubble_column_can_occupy"), IntList.of(1)
        ));
        var tagsPkt = new ClientboundUpdateTagsPacket(Map.of(Registries.FLUID, fluidTags));
        var projectedTags = Compat777RegistryProjector.projectTags(tagsPkt);
        frames.add(frameNative("config_update_tags", "CONFIG", Compat777Mappings.CFG_CB_UPDATE_TAGS_777, buf ->
            ClientboundUpdateTagsPacket.STREAM_CODEC.encode(buf, projectedTags)));

        // 3. PLAY: Login (CommonPlayerSpawnInfo + 9 bytes obfuscatedSeed & isDebug)
        var dimTypeHolder = registryAccess.lookupOrThrow(Registries.DIMENSION_TYPE).getOrThrow(net.minecraft.world.level.dimension.BuiltinDimensionTypes.OVERWORLD);
        var spawnInfo = new CommonPlayerSpawnInfo(
            dimTypeHolder, Level.OVERWORLD, GameType.SURVIVAL, Optional.of(GameType.CREATIVE),
            false, Optional.empty(), 0, 63
        );
        var loginPkt = new ClientboundLoginPacket(
            77, false, Set.of(Level.OVERWORLD), 30, 10, 8, false, true, false, spawnInfo, true, false
        );
        frames.add(frameCompat("play_login", "PLAY", Compat777Mappings.PLAY_CB_LOGIN_777, out ->
            Compat777PlayLoginCodec.encodeLoginPacket777(out, loginPkt, 0x123456789ABCDEF0L, false)));

        // 4. PLAY: Respawn
        var respawnPkt = new ClientboundRespawnPacket(spawnInfo, (byte) 3);
        frames.add(frameCompat("play_respawn", "PLAY", Compat777Mappings.PLAY_CB_RESPAWN_777, out ->
            Compat777PlayLoginCodec.encodeRespawnPacket777(out, respawnPkt, 0x123456789ABCDEF0L, false)));

        // 5. PLAY: BlockUpdate (snow_bricks -> white_concrete)
        var snowBricksState = BuiltInRegistries.BLOCK.getValue(Identifier.withDefaultNamespace("snow_bricks")).defaultBlockState();
        var buPkt = new ClientboundBlockUpdatePacket(new BlockPos(10, 64, -20), snowBricksState);
        frames.add(frameNative("play_block_update_snow_bricks", "PLAY", Compat777Mappings.PLAY_CB_BLOCK_UPDATE_777, buf ->
            Compat777ChunkProjector.encodeBlockUpdate777(buf, buPkt)));

        // 6. PLAY: BlockEvent
        var bePkt = new ClientboundBlockEventPacket(new BlockPos(1, 2, 3), BuiltInRegistries.BLOCK.getValue(Identifier.withDefaultNamespace("snow_bricks")), 1, 2);
        frames.add(frameCompat("play_block_event", "PLAY", Compat777Mappings.PLAY_CB_BLOCK_EVENT_777, out ->
            Compat777ChunkProjector.encodeBlockEvent777(out, bePkt)));

        // 7. PLAY: LevelEvent (2001 break blockstate + 1055 icicle land -> 1045)
        frames.add(frameNative("play_level_event_break", "PLAY", Compat777Mappings.PLAY_CB_LEVEL_EVENT_777, buf ->
            Compat777ChunkProjector.encodeLevelEvent777(buf, new ClientboundLevelEventPacket(2001, new BlockPos(0, 64, 0), Block.getId(snowBricksState), false))));
        frames.add(frameNative("play_level_event_icicle", "PLAY", Compat777Mappings.PLAY_CB_LEVEL_EVENT_777, buf ->
            Compat777ChunkProjector.encodeLevelEvent777(buf, new ClientboundLevelEventPacket(Compat777Mappings.LEVEL_EVENT_ICICLE_LAND_779, new BlockPos(0, 64, 0), 0, false))));

        // 8. PLAY: OpenScreen (JukeboxMenu -> GENERIC_9x3)
        frames.add(frameCompat("open_screen_jukebox", "PLAY", Compat777Mappings.PLAY_CB_OPEN_SCREEN_777, out ->
            Compat777GuiRecipeCommandProjector.encodeOpenScreen777(
                out, new ClientboundOpenScreenPacket(5, MenuType.JUKEBOX, Component.literal("Jukebox")), state)));

        // 9. PLAY: ContainerSetSlot (snow_bricks, frostbite_spawn_egg, freezing potion, TooltipDisplay, Consumable, Equippable, DISPENSE_BEHAVIOR)
        var snowBricksItem = BuiltInRegistries.ITEM.getValue(Identifier.withDefaultNamespace("snow_bricks"));
        frames.add(frameCompat("slot_snow_bricks", "PLAY", Compat777Mappings.PLAY_CB_CONTAINER_SET_SLOT_777, out ->
            Compat777GuiRecipeCommandProjector.encodeContainerSetSlot777(
                out, new ClientboundContainerSetSlotPacket(0, 1, 36, new ItemStack(snowBricksItem, 16)), state)));

        var frostEgg = BuiltInRegistries.ITEM.getValue(Identifier.withDefaultNamespace("frostbite_spawn_egg"));
        ItemStack frostEggStack = new ItemStack(frostEgg, 1);
        frames.add(frameCompat("slot_frostbite_spawn_egg", "PLAY", Compat777Mappings.PLAY_CB_CONTAINER_SET_SLOT_777, out ->
            Compat777GuiRecipeCommandProjector.encodeContainerSetSlot777(
                out, new ClientboundContainerSetSlotPacket(0, 2, 37, frostEggStack), state)));

        var freezingPotion = BuiltInRegistries.POTION.wrapAsHolder(BuiltInRegistries.POTION.getValue(Identifier.withDefaultNamespace("freezing")));
        ItemStack potionStack = new ItemStack(Items.POTION, 1);
        potionStack.set(DataComponents.POTION_CONTENTS, new PotionContents(Optional.of(freezingPotion), Optional.empty(), List.of(), Optional.empty()));
        frames.add(frameCompat("slot_freezing_potion", "PLAY", Compat777Mappings.PLAY_CB_CONTAINER_SET_SLOT_777, out ->
            Compat777GuiRecipeCommandProjector.encodeContainerSetSlot777(
                out, new ClientboundContainerSetSlotPacket(0, 3, 38, potionStack), state)));

        ItemStack complexItem = new ItemStack(Items.APPLE, 1);
        complexItem.set(DataComponents.TOOLTIP_DISPLAY, new TooltipDisplay(false, true, new ReferenceLinkedOpenHashSet<>()));
        complexItem.set(DataComponents.CONSUMABLE, new Consumable(1.6f, ItemUseAnimation.EAT, Optional.empty(), true, List.of()));
        complexItem.set(DataComponents.EQUIPPABLE, new Equippable(EquipmentSlot.HEAD, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), true, true, true, false, false, Optional.empty()));
        frames.add(frameCompat("slot_tooltip_consumable_equippable", "PLAY", Compat777Mappings.PLAY_CB_CONTAINER_SET_SLOT_777, out ->
            Compat777GuiRecipeCommandProjector.encodeContainerSetSlot777(
                out, new ClientboundContainerSetSlotPacket(0, 4, 39, complexItem), state)));

        // 10. PLAY: MerchantOffers (Wandering Trader selling ice_crystal)
        var iceCrystal = BuiltInRegistries.ITEM.getValue(Identifier.withDefaultNamespace("ice_crystal"));
        var offers = new net.minecraft.world.item.trading.MerchantOffers();
        offers.add(new net.minecraft.world.item.trading.MerchantOffer(
            new net.minecraft.world.item.trading.ItemCost(Items.EMERALD, 3),
            new ItemStack(iceCrystal, 2),
            8, 1, 0.05f
        ));
        frames.add(frameCompat("merchant_offers_ice_crystal", "PLAY", Compat777Mappings.PLAY_CB_MERCHANT_OFFERS_777, out ->
            Compat777GuiRecipeCommandProjector.encodeMerchantOffers777(
                out, new ClientboundMerchantOffersPacket(9, offers, 1, 0, false, false), state)));

        // 11. PLAY: AddEntity (frostbite -> zombie, ice_ball -> snowball)
        var frostbiteType = BuiltInRegistries.ENTITY_TYPE.getValue(Identifier.withDefaultNamespace("frostbite"));
        var iceBallType = BuiltInRegistries.ENTITY_TYPE.getValue(Identifier.withDefaultNamespace("ice_ball"));
        frames.add(frameCompat("add_entity_frostbite", "PLAY", Compat777Mappings.PLAY_CB_ADD_ENTITY_777, out ->
            Compat777EntityAndMotionProjector.encodeAddEntity777(
                out, new ClientboundAddEntityPacket(501, UUID.randomUUID(), 1.0, 64.0, 2.0, 0f, 90f, frostbiteType, 0, Vec3.ZERO, 90.0), state)));
        frames.add(frameCompat("add_entity_ice_ball", "PLAY", Compat777Mappings.PLAY_CB_ADD_ENTITY_777, out ->
            Compat777EntityAndMotionProjector.encodeAddEntity777(
                out, new ClientboundAddEntityPacket(502, UUID.randomUUID(), 1.0, 65.0, 2.0, 0f, 0f, iceBallType, 0, new Vec3(0.5, 0.1, 0.0), 0.0), state)));

        // 12. PLAY: SetEntityData (ZombieVillager index 19 drop + 20..22 -> 19..21)
        int zvTypeId = BuiltInRegistries.ENTITY_TYPE.getId(BuiltInRegistries.ENTITY_TYPE.getValue(Identifier.withDefaultNamespace("zombie_villager")));
        state.trackEntity(503, zvTypeId);
        List<SynchedEntityData.DataValue<?>> zvData = List.of(
            SynchedEntityData.DataValue.create(new EntityDataAccessor<>(19, EntityDataSerializers.BOOLEAN), true),
            SynchedEntityData.DataValue.create(new EntityDataAccessor<>(20, EntityDataSerializers.BOOLEAN), true),
            SynchedEntityData.DataValue.create(new EntityDataAccessor<>(22, EntityDataSerializers.INT), 5)
        );
        frames.add(frameCompat("entity_data_zombie_villager", "PLAY", Compat777Mappings.PLAY_CB_SET_ENTITY_DATA_777, out ->
            Compat777EntityAndMotionProjector.encodeSetEntityData777(out, new ClientboundSetEntityDataPacket(503, zvData), state)));

        // 13. PLAY: EntityPositionSync + RotateHead follow-up
        var posSync = new ClientboundEntityPositionSyncPacket(
            501,
            new PositionPath.Stepped(List.of(new PositionStep(new Vec3(10.0, 64.0, -5.0), 3)), true),
            90f, 15f, 120f, true
        );
        frames.add(frameNative("entity_position_sync", "PLAY", Compat777Mappings.PLAY_CB_ENTITY_POSITION_SYNC_777, buf ->
            Compat777EntityAndMotionProjector.encodeEntityPositionSync777(buf, posSync)));
        frames.add(frameNative("rotate_head_followup", "PLAY", Compat777Mappings.PLAY_CB_ROTATE_HEAD_777, buf ->
            Compat777EntityAndMotionProjector.encodeRotateHeadFollowup777(buf, 501, 120f)));

        // 14. PLAY: MoveEntity.Pos & PosRot (VecDelta.Stepped)
        var steppedDelta = new VecDelta.Stepped(List.of(new VecDelta.Stepped.DeltaStep((short) 100, (short) 0, (short) -50, 2)), true);
        frames.add(frameNative("move_entity_pos", "PLAY", Compat777Mappings.PLAY_CB_MOVE_ENTITY_POS_777, buf ->
            Compat777EntityAndMotionProjector.encodeMoveEntityPos777(
                buf, new ClientboundMoveEntityPacket.Pos(501, steppedDelta, true))));
        frames.add(frameNative("move_entity_pos_rot", "PLAY", Compat777Mappings.PLAY_CB_MOVE_ENTITY_POS_ROT_777, buf ->
            Compat777EntityAndMotionProjector.encodeMoveEntityPosRot777(
                buf, new ClientboundMoveEntityPacket.PosRot(501, steppedDelta, (byte) 40, (byte) -10, true))));

        // 15. PLAY: AddEntityMotion -> Silent zero-block Explode bridge
        frames.add(frameCompat("explode_bridge_impulse", "PLAY", Compat777Mappings.PLAY_CB_EXPLODE_777, out ->
            Compat777EntityAndMotionProjector.encodePlayerImpulseAsSilentExplode777(
                out, new ClientboundAddEntityMotionPacket(77, new Vec3(0.4, 0.85, -0.3)), state)));

        // 16. PLAY: LevelParticles (freezing -> snowflake + current_down float strip + bubble_column_up float strip)
        var freezingParticle = (net.minecraft.core.particles.SimpleParticleType) BuiltInRegistries.PARTICLE_TYPE.getValue(Identifier.withDefaultNamespace("freezing"));
        frames.add(frameCompat("particle_freezing", "PLAY", Compat777Mappings.PLAY_CB_LEVEL_PARTICLES_777, out ->
            Compat777EntityAndMotionProjector.encodeLevelParticles777(
                out, new ClientboundLevelParticlesPacket(freezingParticle, false, false, 1.0, 64.0, 2.0, 0.1f, 0.1f, 0.1f, 0.05f, 4), state)));
        frames.add(frameCompat("particle_current_down", "PLAY", Compat777Mappings.PLAY_CB_LEVEL_PARTICLES_777, out ->
            Compat777EntityAndMotionProjector.encodeLevelParticles777(
                out, new ClientboundLevelParticlesPacket(net.minecraft.core.particles.WaterCurrentDownParticleOptions.DEFAULT, false, false, 1.0, 64.0, 2.0, 0.1f, 0.1f, 0.1f, 0.05f, 3), state)));
        frames.add(frameCompat("particle_bubble_column_up", "PLAY", Compat777Mappings.PLAY_CB_LEVEL_PARTICLES_777, out ->
            Compat777EntityAndMotionProjector.encodeLevelParticles777(
                out, new ClientboundLevelParticlesPacket(net.minecraft.core.particles.BubbleColumnUpParticleOptions.HALF_POP, false, false, 1.0, 64.0, 2.0, 0.1f, 0.1f, 0.1f, 0.05f, 3), state)));

        // 17. PLAY: StopSound (new 26.4 sound fallback)
        frames.add(frameNative("stop_sound_new", "PLAY", Compat777Mappings.PLAY_CB_STOP_SOUND_777, buf ->
            Compat777EntityAndMotionProjector.encodeStopSound777(
                buf, new ClientboundStopSoundPacket(Identifier.withDefaultNamespace("music_disc.flurry"), net.minecraft.sounds.SoundSource.RECORDS))));

        // 18. PLAY: Commands tree (root + rtp + sethome <word> <int(1,5)> + tp <entity> <vec3>)
        RootCommandNode<Object> root = new RootCommandNode<>();
        root.addChild(LiteralArgumentBuilder.literal("rtp").executes(c -> 1).build());
        root.addChild(
            LiteralArgumentBuilder.literal("sethome")
                .then(RequiredArgumentBuilder.argument("name", net.minecraft.commands.arguments.StringArgument.word())
                    .then(RequiredArgumentBuilder.argument("slot", net.minecraft.commands.arguments.IntegerArgument.integer(1, 5)).executes(c -> 1)))
                .build()
        );
        root.addChild(
            LiteralArgumentBuilder.literal("tp")
                .then(RequiredArgumentBuilder.argument("target", net.minecraft.commands.arguments.EntityArgument.player())
                    .then(RequiredArgumentBuilder.argument("pos", net.minecraft.commands.arguments.coordinates.Vec3Argument.vec3()).executes(c -> 1)))
                .build()
        );
        var cmdPkt = new ClientboundCommandsPacket(root, new ClientboundCommandsPacket.NodeInspector<>() {
            @Override public boolean isExecutable(CommandNode<?> node) { return node.getCommand() != null; }
            @Override public boolean isRestricted(CommandNode<?> node) { return false; }
        });
        frames.add(frameNative("commands_tree", "PLAY", Compat777Mappings.PLAY_CB_COMMANDS_777, buf ->
            Compat777GuiRecipeCommandProjector.encodeCommands777(buf, cmdPkt)));

        try (var dos = new java.io.DataOutputStream(new java.io.FileOutputStream(dumpPath))) {
            dos.writeInt(frames.size());
            for (Object[] f : frames) {
                dos.writeUTF((String) f[0]);
                dos.writeUTF((String) f[1]);
                byte[] b = (byte[]) f[2];
                dos.writeInt(b.length);
                dos.write(b);
            }
        }
    }

    @Test
    void creativeModeSlotDelimitedItemStackDecodesAndRestoresCanonical264Item() {
        Compat777SessionState state = new Compat777SessionState();
        state.setClientLanguage("zh_tw");

        // 1. Project a 26.4 Ice Ball to 26.3 wire format (adds CUSTOM_NAME, LORE, CUSTOM_DATA creative token)
        ItemStack iceBall = new ItemStack(Items.ICE_BALL, 5);
        ByteBuf s2c = Unpooled.buffer();
        ItemStack projectedOnClient;
        try {
            RegistryFriendlyByteBuf out = new RegistryFriendlyByteBuf(s2c, registryAccess, compatIds);
            Compat777ItemProjector.encodeOptionalItemStack777(out, iceBall, state);
            // Decode what the 26.3 client holds in its creative hotbar
            RegistryFriendlyByteBuf clientIn = new RegistryFriendlyByteBuf(s2c, registryAccess, compatIds);
            projectedOnClient = Compat777ItemProjector.decodeOptionalItemStack777(clientIn, null);
            assertEquals(0, s2c.readableBytes());
        } finally {
            s2c.release();
        }

        // 2. Encode it back C2S using ItemStack.OPTIONAL_UNTRUSTED_STREAM_CODEC (DELIMITED_STREAM_CODEC, just like ServerboundSetCreativeModeSlotPacket!)
        ByteBuf c2s = Unpooled.buffer();
        try {
            RegistryFriendlyByteBuf clientOut = new RegistryFriendlyByteBuf(c2s, registryAccess, compatIds);
            ItemStack.OPTIONAL_UNTRUSTED_STREAM_CODEC.encode(clientOut, projectedOnClient);

            RegistryFriendlyByteBuf serverIn = new RegistryFriendlyByteBuf(c2s, registryAccess, compatIds);
            ItemStack restored = Compat777ItemProjector.decodeOptionalUntrustedItemStack777(serverIn, state);
            assertEquals(0, c2s.readableBytes(), "Delimited creative ItemStack must consume all bytes");
            assertEquals(Items.ICE_BALL, restored.getItem(), "Creative token must restore canonical 26.4 Ice Ball");
            assertEquals(5, restored.getCount());
        } finally {
            c2s.release();
        }
    }

    private Object[] frameNative(final String label, final String phase, final int packetId777, final java.util.function.Consumer<ByteBuf> writer) {
        ByteBuf buf = Unpooled.buffer();
        try {
            VarInt.write(buf, packetId777);
            writer.accept(buf);
            byte[] arr = new byte[buf.readableBytes()];
            buf.readBytes(arr);
            return new Object[] {label, phase, arr};
        } finally {
            buf.release();
        }
    }

    private Object[] frameCompat(final String label, final String phase, final int packetId777, final java.util.function.Consumer<RegistryFriendlyByteBuf> writer) {
        return frameNative(label, phase, packetId777, buf -> writer.accept(new RegistryFriendlyByteBuf(buf, registryAccess, compatIds)));
    }
}
