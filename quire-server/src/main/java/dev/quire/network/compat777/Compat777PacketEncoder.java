package dev.quire.network.compat777;

import com.mojang.logging.LogUtils;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.PacketListener;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.ProtocolSwapHandler;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.SkipPacketEncoderException;
import net.minecraft.network.VarInt;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundTransferPacket;
import net.minecraft.network.protocol.common.ClientboundUpdateTagsPacket;
import net.minecraft.network.protocol.configuration.ClientboundRegistryDataPacket;
import net.minecraft.network.protocol.configuration.ClientboundSelectKnownPacks;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ClientboundBlockEventPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundChunksBiomesPacket;
import net.minecraft.network.protocol.game.ClientboundCommandsPacket;
import net.minecraft.network.protocol.game.ClientboundContainerClosePacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetDataPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundDisguisedChatPacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLevelEventPacket;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundMerchantOffersPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerCombatKillPacket;
import net.minecraft.network.protocol.game.ClientboundPlaceGhostRecipePacket;
import net.minecraft.network.protocol.game.ClientboundRecipeBookAddPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveMobEffectPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetCursorItemPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundSetPlayerInventoryPacket;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundStopSoundPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAdvancementsPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateMobEffectPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateRecipesPacket;
import net.minecraft.network.protocol.game.CommonPlayerSpawnInfo;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.BiomeManager;
import org.slf4j.Logger;

/**
 * Dedicated 0-to-N outbound packet encoder installed ONLY on Minecraft 26.3 (protocol 777)
 * connections during {@code CONFIGURATION} and {@code PLAY}.
 *
 * <p>Native 26.4 (778) and 26.4.1 (779) connections never instantiate or touch this handler.
 */
public final class Compat777PacketEncoder<T extends PacketListener> extends ChannelOutboundHandlerAdapter {
    private static final Logger LOGGER = LogUtils.getLogger();

    private final Connection connection;
    private final ProtocolInfo<T> nativeProtocol;
    private final Compat777SessionState state;
    private final RegistryAccess registryAccess;
    private final Compat777IdMapProvider compatIds;
    private final int biomeRegistrySize;
    private final ProtocolInfo<ClientGamePacketListener> compatPlayProtocol;

    public Compat777PacketEncoder(
        final Connection connection,
        final ProtocolInfo<T> nativeProtocol,
        final Compat777SessionState state,
        final RegistryAccess registryAccess,
        final Compat777IdMapProvider compatIds
    ) {
        this.connection = connection;
        this.nativeProtocol = nativeProtocol;
        this.state = state;
        this.registryAccess = registryAccess;
        this.compatIds = compatIds;
        this.biomeRegistrySize = registryAccess != null
            ? registryAccess.lookup(Registries.BIOME).map(net.minecraft.core.Registry::size).orElse(68)
            : 68;
        this.compatPlayProtocol = nativeProtocol.id() == ConnectionProtocol.PLAY && registryAccess != null
            ? GameProtocols.CLIENTBOUND_TEMPLATE.bind(buf -> new RegistryFriendlyByteBuf(buf, registryAccess, compatIds))
            : null;
    }

    @Override
    @SuppressWarnings("unchecked")
    public void write(final ChannelHandlerContext ctx, final Object msg, final ChannelPromise promise) throws Exception {
        if (!(msg instanceof Packet<?> rawPacket)) {
            ctx.write(msg, promise);
            return;
        }
        Packet<T> packet = (Packet<T>) rawPacket;
        try {
            if (this.nativeProtocol.id() == ConnectionProtocol.CONFIGURATION) {
                writeConfigurationPacket(ctx, packet, promise);
            } else if (this.nativeProtocol.id() == ConnectionProtocol.PLAY) {
                writePlayPacket(ctx, packet, promise);
            } else {
                writeNativeFallback(ctx, packet, promise, false);
            }
        } catch (Throwable t) {
            LOGGER.error("[Compat777] Error encoding outbound {} packet {}", this.nativeProtocol.id(), packet.type(), t);
            if (this.connection != null) {
                this.connection.quireDiagnostics.recordFault("Compat777-S2C(" + packet.type().id().getPath() + ")", t);
            }
            if (packet.isSkippable()) {
                promise.setSuccess();
                throw new SkipPacketEncoderException(t);
            }
            promise.tryFailure(t);
            throw t;
        } finally {
            ProtocolSwapHandler.handleOutboundTerminalPacket(ctx, packet);
        }
    }

    private void writeConfigurationPacket(
        final ChannelHandlerContext ctx,
        final Packet<T> packet,
        final ChannelPromise promise
    ) {
        if (packet instanceof ClientboundCommandsPacket cmd) {
            // 26.3 only accepts Commands in PLAY -> buffer and emit right after ClientboundLoginPacket!
            this.state.setPendingConfigCommands(cmd);
            promise.setSuccess();
            return;
        }
        if (packet instanceof ClientboundSelectKnownPacks knownPacks) {
            ClientboundSelectKnownPacks projected = Compat777RegistryProjector.projectKnownPacks(knownPacks);
            ByteBuf out = ctx.alloc().buffer(16);
            VarInt.write(out, Compat777Mappings.CFG_CB_SELECT_KNOWN_PACKS_777);
            ClientboundSelectKnownPacks.STREAM_CODEC.encode(out, projected);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundRegistryDataPacket regData) {
            ClientboundRegistryDataPacket projected = Compat777RegistryProjector.projectRegistryData(regData);
            if (projected == null) {
                // Drop 26.4-only block_sound_set / dispense_behavior registries
                promise.setSuccess();
                return;
            }
            ByteBuf out = ctx.alloc().buffer(1024);
            VarInt.write(out, Compat777Mappings.CFG_CB_REGISTRY_DATA_777);
            ClientboundRegistryDataPacket.STREAM_CODEC.encode(new FriendlyByteBuf(out), projected);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundUpdateTagsPacket tags) {
            ClientboundUpdateTagsPacket projected = Compat777RegistryProjector.projectTags(tags);
            ByteBuf out = ctx.alloc().buffer(1024);
            VarInt.write(out, Compat777Mappings.CFG_CB_UPDATE_TAGS_777);
            ClientboundUpdateTagsPacket.STREAM_CODEC.encode(out, projected);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundTransferPacket transfer) {
            ByteBuf out = ctx.alloc().buffer(64);
            VarInt.write(out, Compat777Mappings.CFG_CB_TRANSFER_777);
            Compat777PlayLoginCodec.encodeTransferPacket777(out, transfer);
            ctx.write(out, promise);
            return;
        }

        // All remaining 20 configuration.clientbound packets (0x00..0x14) are wire-identical!
        writeNativeFallback(ctx, packet, promise, false);
    }

    @SuppressWarnings("unchecked")
    private void writePlayPacket(
        final ChannelHandlerContext ctx,
        final Packet<T> packet,
        final ChannelPromise promise
    ) {
        if (packet instanceof ClientboundLoginPacket login) {
            this.state.setPlayerEntityId(login.playerId());
            this.state.clearTrackedEntities();
            long[] seedAndDebug = resolveSpawnContext(login.commonPlayerSpawnInfo());
            ByteBuf out = ctx.alloc().buffer(256);
            VarInt.write(out, Compat777Mappings.PLAY_CB_LOGIN_777);
            Compat777PlayLoginCodec.encodeLoginPacket777(newCompatBuf(out), login, seedAndDebug[0], seedAndDebug[1] != 0L);

            ClientboundCommandsPacket pendingCmd = this.state.consumePendingConfigCommands();
            if (pendingCmd != null) {
                ctx.write(out);
                ByteBuf cmdBuf = ctx.alloc().buffer(2048);
                VarInt.write(cmdBuf, Compat777Mappings.PLAY_CB_COMMANDS_777);
                Compat777GuiRecipeCommandProjector.encodeCommands777(cmdBuf, pendingCmd);
                ctx.write(cmdBuf, promise);
            } else {
                ctx.write(out, promise);
            }
            return;
        }

        if (packet instanceof ClientboundRespawnPacket respawn) {
            this.state.clearTrackedEntities();
            long[] seedAndDebug = resolveSpawnContext(respawn.commonPlayerSpawnInfo());
            ByteBuf out = ctx.alloc().buffer(128);
            VarInt.write(out, Compat777Mappings.PLAY_CB_RESPAWN_777);
            Compat777PlayLoginCodec.encodeRespawnPacket777(newCompatBuf(out), respawn, seedAndDebug[0], seedAndDebug[1] != 0L);
            ctx.write(out, promise);
            return;
        }

        if (packet instanceof ClientboundTransferPacket transfer) {
            ByteBuf out = ctx.alloc().buffer(64);
            VarInt.write(out, Compat777Mappings.PLAY_CB_TRANSFER_777);
            Compat777PlayLoginCodec.encodeTransferPacket777(out, transfer);
            ctx.write(out, promise);
            return;
        }

        if (packet instanceof ClientboundUpdateTagsPacket tags) {
            ClientboundUpdateTagsPacket projected = Compat777RegistryProjector.projectTags(tags);
            ByteBuf out = ctx.alloc().buffer(1024);
            VarInt.write(out, Compat777Mappings.PLAY_CB_UPDATE_TAGS_777);
            ClientboundUpdateTagsPacket.STREAM_CODEC.encode(out, projected);
            ctx.write(out, promise);
            return;
        }

        if (packet instanceof ClientboundCommandsPacket cmd) {
            ByteBuf out = ctx.alloc().buffer(2048);
            VarInt.write(out, Compat777Mappings.PLAY_CB_COMMANDS_777);
            Compat777GuiRecipeCommandProjector.encodeCommands777(out, cmd);
            ctx.write(out, promise);
            return;
        }

        // Chunks & Blocks
        if (packet instanceof ClientboundLevelChunkWithLightPacket chunk) {
            ByteBuf out = ctx.alloc().buffer(8192);
            VarInt.write(out, Compat777Mappings.PLAY_CB_LEVEL_CHUNK_WITH_LIGHT_777);
            Compat777ChunkProjector.encodeLevelChunkWithLight777(newCompatBuf(out), chunk, this.biomeRegistrySize);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundChunksBiomesPacket biomes) {
            ByteBuf out = ctx.alloc().buffer(2048);
            VarInt.write(out, 13); // PLAY_CB_CHUNKS_BIOMES_777
            Compat777ChunkProjector.encodeChunksBiomes777(out, biomes, this.biomeRegistrySize);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundSectionBlocksUpdatePacket sbu) {
            ByteBuf out = ctx.alloc().buffer(128);
            VarInt.write(out, Compat777Mappings.PLAY_CB_SECTION_BLOCKS_UPDATE_777);
            Compat777ChunkProjector.encodeSectionBlocksUpdate777(out, sbu);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundBlockUpdatePacket bu) {
            ByteBuf out = ctx.alloc().buffer(32);
            VarInt.write(out, Compat777Mappings.PLAY_CB_BLOCK_UPDATE_777);
            Compat777ChunkProjector.encodeBlockUpdate777(out, bu);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundBlockEventPacket be) {
            ByteBuf out = ctx.alloc().buffer(32);
            VarInt.write(out, Compat777Mappings.PLAY_CB_BLOCK_EVENT_777);
            Compat777ChunkProjector.encodeBlockEvent777(newCompatBuf(out), be);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundLevelEventPacket le) {
            ByteBuf out = ctx.alloc().buffer(32);
            VarInt.write(out, Compat777Mappings.PLAY_CB_LEVEL_EVENT_777);
            Compat777ChunkProjector.encodeLevelEvent777(out, le);
            ctx.write(out, promise);
            return;
        }

        // Entities, Motion, Explode, Particles, Sounds, Effects
        if (packet instanceof ClientboundAddEntityPacket addEnt) {
            ByteBuf out = ctx.alloc().buffer(96);
            VarInt.write(out, Compat777Mappings.PLAY_CB_ADD_ENTITY_777);
            Compat777EntityAndMotionProjector.encodeAddEntity777(newCompatBuf(out), addEnt, this.state);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundRemoveEntitiesPacket remEnt) {
            for (int i = 0; i < remEnt.entityIds().size(); i++) {
                this.state.untrackEntity(remEnt.entityIds().getInt(i));
            }
            writeNativeFallback(ctx, packet, promise, true);
            return;
        }
        if (packet instanceof ClientboundSetEntityDataPacket entityData) {
            ByteBuf out = ctx.alloc().buffer(128);
            VarInt.write(out, Compat777Mappings.PLAY_CB_SET_ENTITY_DATA_777);
            Compat777EntityAndMotionProjector.encodeSetEntityData777(newCompatBuf(out), entityData, this.state);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundEntityPositionSyncPacket posSync) {
            ByteBuf out = ctx.alloc().buffer(64);
            VarInt.write(out, Compat777Mappings.PLAY_CB_ENTITY_POSITION_SYNC_777);
            Compat777EntityAndMotionProjector.encodeEntityPositionSync777(out, posSync);
            ctx.write(out);
            // Preserve yHeadRot via follow-up ClientboundRotateHeadPacket
            ByteBuf headBuf = ctx.alloc().buffer(16);
            VarInt.write(headBuf, Compat777Mappings.PLAY_CB_ROTATE_HEAD_777);
            Compat777EntityAndMotionProjector.encodeRotateHeadFollowup777(headBuf, posSync.id(), posSync.yHeadRot());
            ctx.write(headBuf, promise);
            return;
        }
        if (packet instanceof ClientboundMoveEntityPacket.Pos movePos) {
            ByteBuf out = ctx.alloc().buffer(48);
            VarInt.write(out, Compat777Mappings.PLAY_CB_MOVE_ENTITY_POS_777);
            Compat777EntityAndMotionProjector.encodeMoveEntityPos777(out, movePos);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundMoveEntityPacket.PosRot movePosRot) {
            ByteBuf out = ctx.alloc().buffer(48);
            VarInt.write(out, Compat777Mappings.PLAY_CB_MOVE_ENTITY_POS_ROT_777);
            Compat777EntityAndMotionProjector.encodeMoveEntityPosRot777(out, movePosRot);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundExplodePacket explode) {
            ByteBuf out = ctx.alloc().buffer(128);
            VarInt.write(out, Compat777Mappings.PLAY_CB_EXPLODE_777);
            Compat777EntityAndMotionProjector.encodeExplode777(newCompatBuf(out), explode, this.state);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundAddEntityMotionPacket motion) {
            if (motion.id() == this.state.playerEntityId()) {
                ByteBuf out = ctx.alloc().buffer(96);
                VarInt.write(out, Compat777Mappings.PLAY_CB_EXPLODE_777);
                Compat777EntityAndMotionProjector.encodePlayerImpulseAsSilentExplode777(newCompatBuf(out), motion, this.state);
                ctx.write(out, promise);
            } else {
                promise.setSuccess();
            }
            return;
        }
        if (packet instanceof ClientboundLevelParticlesPacket particles) {
            ByteBuf out = ctx.alloc().buffer(96);
            VarInt.write(out, Compat777Mappings.PLAY_CB_LEVEL_PARTICLES_777);
            Compat777EntityAndMotionProjector.encodeLevelParticles777(newCompatBuf(out), particles, this.state);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundStopSoundPacket stopSound) {
            ByteBuf out = ctx.alloc().buffer(64);
            VarInt.write(out, Compat777Mappings.PLAY_CB_STOP_SOUND_777);
            Compat777EntityAndMotionProjector.encodeStopSound777(out, stopSound);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundUpdateMobEffectPacket updEff) {
            if (Compat777EntityAndMotionProjector.shouldSuppressUpdateMobEffect(updEff, this.state)) {
                promise.setSuccess();
                return;
            }
            writeNativeFallback(ctx, packet, promise, true);
            return;
        }
        if (packet instanceof ClientboundRemoveMobEffectPacket remEff) {
            if (Compat777EntityAndMotionProjector.shouldSuppressRemoveMobEffect(remEff, this.state)) {
                promise.setSuccess();
                return;
            }
            writeNativeFallback(ctx, packet, promise, true);
            return;
        }

        // GUIs & Inventory Items
        if (packet instanceof ClientboundOpenScreenPacket openScreen) {
            ByteBuf out = ctx.alloc().buffer(128);
            VarInt.write(out, Compat777Mappings.PLAY_CB_OPEN_SCREEN_777);
            Compat777GuiRecipeCommandProjector.encodeOpenScreen777(newCompatBuf(out), openScreen, this.state);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundContainerClosePacket closeContainer) {
            this.state.onCloseScreen(closeContainer.getContainerId());
            writeNativeFallback(ctx, packet, promise, true);
            return;
        }
        if (packet instanceof ClientboundContainerSetDataPacket setData) {
            if (Compat777GuiRecipeCommandProjector.shouldSuppressContainerSetData(setData, this.state)) {
                promise.setSuccess();
                return;
            }
            writeNativeFallback(ctx, packet, promise, true);
            return;
        }
        if (packet instanceof ClientboundContainerSetSlotPacket setSlot) {
            ByteBuf out = ctx.alloc().buffer(128);
            VarInt.write(out, Compat777Mappings.PLAY_CB_CONTAINER_SET_SLOT_777);
            Compat777GuiRecipeCommandProjector.encodeContainerSetSlot777(newCompatBuf(out), setSlot, this.state);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundContainerSetContentPacket setContent) {
            ByteBuf out = ctx.alloc().buffer(1024);
            VarInt.write(out, Compat777Mappings.PLAY_CB_CONTAINER_SET_CONTENT_777);
            Compat777GuiRecipeCommandProjector.encodeContainerSetContent777(newCompatBuf(out), setContent, this.state);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundSetCursorItemPacket setCursor) {
            ByteBuf out = ctx.alloc().buffer(128);
            VarInt.write(out, Compat777Mappings.PLAY_CB_SET_CURSOR_ITEM_777);
            Compat777GuiRecipeCommandProjector.encodeSetCursorItem777(newCompatBuf(out), setCursor, this.state);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundSetPlayerInventoryPacket setInv) {
            ByteBuf out = ctx.alloc().buffer(128);
            VarInt.write(out, Compat777Mappings.PLAY_CB_SET_PLAYER_INVENTORY_777);
            Compat777GuiRecipeCommandProjector.encodeSetPlayerInventory777(newCompatBuf(out), setInv, this.state);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundSetEquipmentPacket setEquip) {
            ByteBuf out = ctx.alloc().buffer(128);
            VarInt.write(out, Compat777Mappings.PLAY_CB_SET_EQUIPMENT_777);
            Compat777GuiRecipeCommandProjector.encodeSetEquipment777(newCompatBuf(out), setEquip, this.state);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundMerchantOffersPacket merchantOffers) {
            ByteBuf out = ctx.alloc().buffer(512);
            VarInt.write(out, Compat777Mappings.PLAY_CB_MERCHANT_OFFERS_777);
            Compat777GuiRecipeCommandProjector.encodeMerchantOffers777(newCompatBuf(out), merchantOffers, this.state);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundUpdateAdvancementsPacket advancements) {
            ByteBuf out = ctx.alloc().buffer(1024);
            VarInt.write(out, Compat777Mappings.PLAY_CB_UPDATE_ADVANCEMENTS_777);
            Compat777GuiRecipeCommandProjector.encodeUpdateAdvancements777(newCompatBuf(out), advancements, this.state);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundUpdateRecipesPacket updateRecipes) {
            ByteBuf out = ctx.alloc().buffer(2048);
            VarInt.write(out, Compat777Mappings.PLAY_CB_UPDATE_RECIPES_777);
            Compat777GuiRecipeCommandProjector.encodeUpdateRecipes777(newCompatBuf(out), updateRecipes, this.state);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundRecipeBookAddPacket recipeBookAdd) {
            ByteBuf out = ctx.alloc().buffer(2048);
            VarInt.write(out, Compat777Mappings.PLAY_CB_RECIPE_BOOK_ADD_777);
            Compat777GuiRecipeCommandProjector.encodeRecipeBookAdd777(newCompatBuf(out), recipeBookAdd, this.state);
            ctx.write(out, promise);
            return;
        }
        if (packet instanceof ClientboundPlaceGhostRecipePacket ghostRecipe) {
            ByteBuf out = ctx.alloc().buffer(256);
            VarInt.write(out, Compat777Mappings.PLAY_CB_PLACE_GHOST_RECIPE_777);
            Compat777GuiRecipeCommandProjector.encodePlaceGhostRecipe777(newCompatBuf(out), ghostRecipe, this.state);
            ctx.write(out, promise);
            return;
        }

        // Chat / Title / ActionBar components (sanitize 26.4 HoverEvent.ShowItem & ShowEntity so /give & /summon never disconnect 26.3!)
        if (packet instanceof ClientboundSystemChatPacket sysChat) {
            var sanitized = Compat777ComponentSanitizer.sanitize(sysChat.content(), this.state);
            Packet<T> toSend = sanitized == sysChat.content()
                ? packet
                : (Packet<T>) new ClientboundSystemChatPacket(sanitized, sysChat.overlay());
            writeNativeFallback(ctx, toSend, promise, true);
            return;
        }
        if (packet instanceof ClientboundDisguisedChatPacket disgChat) {
            var sanitized = Compat777ComponentSanitizer.sanitize(disgChat.message(), this.state);
            Packet<T> toSend = sanitized == disgChat.message()
                ? packet
                : (Packet<T>) new ClientboundDisguisedChatPacket(sanitized, disgChat.chatType());
            writeNativeFallback(ctx, toSend, promise, true);
            return;
        }
        if (packet instanceof ClientboundSetActionBarTextPacket bar) {
            var sanitized = Compat777ComponentSanitizer.sanitize(bar.text(), this.state);
            Packet<T> toSend = sanitized == bar.text()
                ? packet
                : (Packet<T>) new ClientboundSetActionBarTextPacket(sanitized);
            writeNativeFallback(ctx, toSend, promise, true);
            return;
        }
        if (packet instanceof ClientboundSetTitleTextPacket title) {
            var sanitized = Compat777ComponentSanitizer.sanitize(title.text(), this.state);
            Packet<T> toSend = sanitized == title.text()
                ? packet
                : (Packet<T>) new ClientboundSetTitleTextPacket(sanitized);
            writeNativeFallback(ctx, toSend, promise, true);
            return;
        }
        if (packet instanceof ClientboundSetSubtitleTextPacket sub) {
            var sanitized = Compat777ComponentSanitizer.sanitize(sub.text(), this.state);
            Packet<T> toSend = sanitized == sub.text()
                ? packet
                : (Packet<T>) new ClientboundSetSubtitleTextPacket(sanitized);
            writeNativeFallback(ctx, toSend, promise, true);
            return;
        }
        if (packet instanceof ClientboundPlayerCombatKillPacket combatKill) {
            var sanitized = Compat777ComponentSanitizer.sanitize(combatKill.message(), this.state);
            Packet<T> toSend = sanitized == combatKill.message()
                ? packet
                : (Packet<T>) new ClientboundPlayerCombatKillPacket(combatKill.playerId(), sanitized);
            writeNativeFallback(ctx, toSend, promise, true);
            return;
        }

        // All remaining ~110 Play packets: encode via Compat777IdMapProvider-bound codec and remap Packet ID 779 -> 777!
        writeNativeFallback(ctx, packet, promise, true);
    }

    @SuppressWarnings("unchecked")
    private void writeNativeFallback(
        final ChannelHandlerContext ctx,
        final Packet<T> packet,
        final ChannelPromise promise,
        final boolean isPlay
    ) {
        ByteBuf scratch = ctx.alloc().buffer(256);
        try {
            if (isPlay && this.compatPlayProtocol != null) {
                this.compatPlayProtocol.codec().encode(scratch, (Packet<? super ClientGamePacketListener>) packet);
            } else {
                this.nativeProtocol.codec().encode(scratch, packet);
            }

            int id779 = VarInt.read(scratch);
            int[] table = isPlay
                ? Compat777Mappings.PLAY_CB_PACKET_779_TO_777
                : Compat777Mappings.CONFIG_CB_PACKET_779_TO_777;
            int id777 = (id779 >= 0 && id779 < table.length) ? table[id779] : -1;
            if (id777 < 0) {
                promise.setSuccess();
                return;
            }

            ByteBuf out = ctx.alloc().buffer(scratch.readableBytes() + 5);
            VarInt.write(out, id777);
            out.writeBytes(scratch, scratch.readableBytes());
            ctx.write(out, promise);
        } finally {
            scratch.release();
        }
    }

    private RegistryFriendlyByteBuf newCompatBuf(final ByteBuf out) {
        return new RegistryFriendlyByteBuf(out, this.registryAccess, this.compatIds);
    }

    private long[] resolveSpawnContext(final CommonPlayerSpawnInfo info) {
        long obfSeed = this.state.lastObfuscatedSeed();
        boolean isDebug = this.state.lastIsDebug();
        MinecraftServer server = MinecraftServer.getServer();
        if (server != null && info != null) {
            ServerLevel level = server.getLevel(info.dimension());
            if (level != null) {
                obfSeed = BiomeManager.obfuscateSeed(level.getSeed());
                isDebug = false;
                this.state.updateLevelSpawnContext(obfSeed, isDebug);
            }
        }
        return new long[] {obfSeed, isDebug ? 1L : 0L};
    }
}
