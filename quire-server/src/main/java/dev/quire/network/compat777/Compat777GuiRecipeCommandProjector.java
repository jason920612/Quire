package dev.quire.network.compat777;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import com.mojang.brigadier.tree.RootCommandNode;
import com.mojang.datafixers.util.Pair;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.objects.Reference2IntMap;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.advancements.AdvancementRequirements;
import net.minecraft.advancements.AdvancementType;
import net.minecraft.advancements.DisplayInfo;
import net.minecraft.commands.arguments.BooleanArgument;
import net.minecraft.commands.arguments.DoubleArgument;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.FloatArgument;
import net.minecraft.commands.arguments.IntegerArgument;
import net.minecraft.commands.arguments.LongArgument;
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.arguments.SerializableArgument;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.commands.arguments.TimeArgument;
import net.minecraft.commands.arguments.coordinates.Vec2Argument;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.commands.suggestions.CustomSuggestion;
import net.minecraft.core.ClientAsset;
import net.minecraft.core.HolderSet;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.protocol.game.ClientboundCommandsPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetDataPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundMerchantOffersPacket;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import net.minecraft.network.protocol.game.ClientboundPlaceGhostRecipePacket;
import net.minecraft.network.protocol.game.ClientboundRecipeBookAddPacket;
import net.minecraft.network.protocol.game.ClientboundSetCursorItemPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundSetPlayerInventoryPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAdvancementsPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateRecipesPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeBookCategory;
import net.minecraft.world.item.crafting.RecipePropertySet;
import net.minecraft.world.item.crafting.SelectableRecipe;
import net.minecraft.world.item.crafting.StonecutterRecipe;
import net.minecraft.world.item.crafting.display.FurnaceRecipeDisplay;
import net.minecraft.world.item.crafting.display.RecipeDisplay;
import net.minecraft.world.item.crafting.display.RecipeDisplayEntry;
import net.minecraft.world.item.crafting.display.RecipeDisplayId;
import net.minecraft.world.item.crafting.display.ShapedCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.ShapelessCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplay;
import net.minecraft.world.item.crafting.display.SmithingRecipeDisplay;
import net.minecraft.world.item.crafting.display.StonecutterRecipeDisplay;
import net.minecraft.world.item.equipment.trim.TrimPattern;
import net.minecraft.world.item.trading.ItemCost;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;
import org.jspecify.annotations.Nullable;

/**
 * Projects GUI screens ({@code JukeboxMenu -> generic_9x3} + all 29 vanilla menus),
 * inventory/equipment/merchant/advancement/recipe item packets, and
 * {@link ClientboundCommandsPacket} command trees from Minecraft 26.4.1 (779) to 26.3 (777).
 */
public final class Compat777GuiRecipeCommandProjector {
    // 26.3 command_argument_type protocol IDs (reports-26.3/registries.json)
    private static final int ARG_777_BOOL = 0;
    private static final int ARG_777_FLOAT = 1;
    private static final int ARG_777_DOUBLE = 2;
    private static final int ARG_777_INTEGER = 3;
    private static final int ARG_777_LONG = 4;
    private static final int ARG_777_STRING = 5;
    private static final int ARG_777_ENTITY = 6;
    private static final int ARG_777_VEC3 = 10;
    private static final int ARG_777_VEC2 = 11;
    private static final int ARG_777_SCORE_HOLDER = 31;
    private static final int ARG_777_TIME = 43;

    // 779 command argument IDs that have non-empty or special payloads and must NOT be emitted as bare singletons
    private static final Set<Integer> SPECIAL_779_CMD_ARGS = Set.of(
        7,  // context_float_provider
        8,  // context_int_provider
        11, // double
        12, // entity
        15, // float
        20, // greedy_string
        24, // integer
        29, // long
        30, // loot_modifier
        31, // loot_predicate
        32, // loot_table
        41, // pattern
        42, // quoted_string
        43, // resource
        45, // resource_or_tag
        46, // resource_selector
        48, // score_holder
        50, // slot_source
        58, // time
        60, // vec2
        61, // vec3
        62  // word
    );

    private static final int CMD_TYPE_ROOT = 0;
    private static final int CMD_TYPE_LITERAL = 1;
    private static final int CMD_TYPE_ARGUMENT = 2;
    private static final int CMD_FLAG_EXECUTABLE = 4;
    private static final int CMD_FLAG_REDIRECT = 8;
    private static final int CMD_FLAG_SUGGESTIONS = 16;
    private static final int CMD_FLAG_RESTRICTED = 32;

    private static final Identifier SUGGEST_ASK_SERVER = Identifier.withDefaultNamespace("ask_server");

    private Compat777GuiRecipeCommandProjector() {
    }

    // -------------------------------------------------------------------------
    // Screens & Container Inventories
    // -------------------------------------------------------------------------

    public static void encodeOpenScreen777(
        final RegistryFriendlyByteBuf out,
        final ClientboundOpenScreenPacket packet,
        final Compat777SessionState state
    ) {
        int menuId779 = BuiltInRegistries.MENU.getId(packet.getType());
        if (state != null) {
            state.onOpenScreen(packet.getContainerId(), menuId779);
        }

        out.writeContainerId(packet.getContainerId());
        // Compat777IdMapProvider maps MENU_JUKEBOX (8) -> GENERIC_9x3 (2), and shifts 9..25 -> 8..24
        ByteBufCodecs.registry(Registries.MENU).encode(out, packet.getType());

        Component title = packet.getTitle();
        if (menuId779 == Compat777Mappings.MENU_JUKEBOX_779) {
            String lang = state != null ? state.clientLanguage() : "en_us";
            String prefix = (lang != null && lang.toLowerCase(java.util.Locale.ROOT).startsWith("zh_"))
                ? "♫ 唱片播放清單"
                : "♫ Jukebox Playlist";
            title = Component.literal(prefix);
        }
        ComponentSerialization.TRUSTED_STREAM_CODEC.encode(out, title);
    }

    public static boolean shouldSuppressContainerSetData(
        final ClientboundContainerSetDataPacket packet,
        final Compat777SessionState state
    ) {
        if (state != null && state.isJukeboxScreenOpen(packet.getContainerId()) && packet.getId() == 0) {
            // Suppress JukeboxMenu property 0 (playlistPosition) so 26.3 generic_9x3 ChestMenu never receives unknown data
            state.setLastJukeboxPlaylistPos(packet.getValue());
            return true;
        }
        return false;
    }

    public static void encodeContainerSetSlot777(
        final RegistryFriendlyByteBuf out,
        final ClientboundContainerSetSlotPacket packet,
        final Compat777SessionState state
    ) {
        out.writeContainerId(packet.getContainerId());
        out.writeVarInt(packet.getStateId());
        out.writeShort(packet.getSlot());
        Compat777ItemProjector.encodeOptionalItemStack777(out, packet.getItem(), state);
    }

    public static void encodeContainerSetContent777(
        final RegistryFriendlyByteBuf out,
        final ClientboundContainerSetContentPacket packet,
        final Compat777SessionState state
    ) {
        out.writeContainerId(packet.containerId());
        out.writeVarInt(packet.stateId());
        List<ItemStack> items = packet.items();
        out.writeVarInt(items.size());
        for (ItemStack item : items) {
            Compat777ItemProjector.encodeOptionalItemStack777(out, item, state);
        }
        Compat777ItemProjector.encodeOptionalItemStack777(out, packet.carriedItem(), state);
    }

    public static void encodeSetCursorItem777(
        final RegistryFriendlyByteBuf out,
        final ClientboundSetCursorItemPacket packet,
        final Compat777SessionState state
    ) {
        Compat777ItemProjector.encodeOptionalItemStack777(out, packet.contents(), state);
    }

    public static void encodeSetPlayerInventory777(
        final RegistryFriendlyByteBuf out,
        final ClientboundSetPlayerInventoryPacket packet,
        final Compat777SessionState state
    ) {
        out.writeVarInt(packet.slot());
        Compat777ItemProjector.encodeOptionalItemStack777(out, packet.contents(), state);
    }

    public static void encodeSetEquipment777(
        final RegistryFriendlyByteBuf out,
        final ClientboundSetEquipmentPacket packet,
        final Compat777SessionState state
    ) {
        out.writeVarInt(packet.getEntity());
        List<Pair<EquipmentSlot, ItemStack>> slots = packet.getSlots();
        int size = slots.size();
        for (int i = 0; i < size; i++) {
            Pair<EquipmentSlot, ItemStack> pair = slots.get(i);
            int slotByte = pair.getFirst().ordinal();
            if (i < size - 1) {
                slotByte |= 0x80; // continuation flag
            }
            out.writeByte(slotByte);
            Compat777ItemProjector.encodeOptionalItemStack777(out, pair.getSecond(), state);
        }
    }

    // -------------------------------------------------------------------------
    // Merchant Offers (Wandering Trader ice_crystal / icicle + all villagers)
    // -------------------------------------------------------------------------

    public static void encodeMerchantOffers777(
        final RegistryFriendlyByteBuf out,
        final ClientboundMerchantOffersPacket packet,
        final Compat777SessionState state
    ) {
        out.writeContainerId(packet.getContainerId());
        MerchantOffers offers = packet.getOffers();
        out.writeVarInt(offers.size());
        for (MerchantOffer offer : offers) {
            encodeItemCost777(out, offer.getItemCostA(), state);
            Compat777ItemProjector.encodeItemStack777(out, offer.getResult(), state);
            Optional<ItemCost> costB = offer.getItemCostB();
            out.writeBoolean(costB.isPresent());
            if (costB.isPresent()) {
                encodeItemCost777(out, costB.get(), state);
            }
            out.writeBoolean(offer.isOutOfStock());
            out.writeInt(offer.getUses());
            out.writeInt(offer.getMaxUses());
            out.writeInt(offer.getXp());
            out.writeInt(offer.getSpecialPriceDiff());
            out.writeFloat(offer.getPriceMultiplier());
            out.writeInt(offer.getDemand());
        }
        out.writeVarInt(packet.getVillagerLevel());
        out.writeVarInt(packet.getVillagerXp());
        out.writeBoolean(packet.showProgress());
        out.writeBoolean(packet.canRestock());
    }

    private static void encodeItemCost777(
        final RegistryFriendlyByteBuf out,
        final ItemCost cost,
        final Compat777SessionState state
    ) {
        Item.STREAM_CODEC.encode(out, cost.item());
        out.writeVarInt(cost.count());
        Compat777ItemProjector.encodeDataComponentExactPredicate777(out, cost.components(), state);
    }

    // -------------------------------------------------------------------------
    // Advancements (DisplayInfo icon ItemStackTemplate)
    // -------------------------------------------------------------------------

    public static void encodeUpdateAdvancements777(
        final RegistryFriendlyByteBuf out,
        final ClientboundUpdateAdvancementsPacket packet,
        final Compat777SessionState state
    ) {
        out.writeBoolean(packet.shouldReset());
        List<ClientboundUpdateAdvancementsPacket.PositionedAdvancement> added = packet.added();
        out.writeVarInt(added.size());
        for (ClientboundUpdateAdvancementsPacket.PositionedAdvancement pa : added) {
            encodeAdvancementHolder777(out, pa.advancement(), state);
            out.writeFloat(pa.x());
            out.writeFloat(pa.y());
        }
        Set<Identifier> removed = packet.removed();
        out.writeVarInt(removed.size());
        for (Identifier id : removed) {
            out.writeIdentifier(id);
        }
        Map<Identifier, AdvancementProgress> progress = packet.progress();
        out.writeVarInt(progress.size());
        for (Map.Entry<Identifier, AdvancementProgress> entry : progress.entrySet()) {
            out.writeIdentifier(entry.getKey());
            AdvancementProgress.STREAM_CODEC.encode(out, entry.getValue());
        }
        out.writeBoolean(packet.showAdvancements());
    }

    private static void encodeAdvancementHolder777(
        final RegistryFriendlyByteBuf out,
        final AdvancementHolder holder,
        final Compat777SessionState state
    ) {
        out.writeIdentifier(holder.id());
        Advancement adv = holder.value();
        out.writeBoolean(adv.parent().isPresent());
        adv.parent().ifPresent(out::writeIdentifier);
        out.writeBoolean(adv.display().isPresent());
        if (adv.display().isPresent()) {
            encodeDisplayInfo777(out, adv.display().get(), state);
        }
        AdvancementRequirements.STREAM_CODEC.encode(out, adv.requirements());
        out.writeBoolean(adv.sendsTelemetryEvent());
    }

    private static void encodeDisplayInfo777(
        final RegistryFriendlyByteBuf out,
        final DisplayInfo info,
        final Compat777SessionState state
    ) {
        ComponentSerialization.TRUSTED_STREAM_CODEC.encode(out, info.title());
        ComponentSerialization.TRUSTED_STREAM_CODEC.encode(out, info.description());
        Compat777ItemProjector.encodeItemStackTemplate777(out, info.icon(), state);
        AdvancementType.STREAM_CODEC.encode(out, info.type());
        int flags = 0;
        if (info.background().isPresent()) {
            flags |= 1;
        }
        if (info.showToast()) {
            flags |= 2;
        }
        if (info.hidden()) {
            flags |= 4;
        }
        out.writeInt(flags);
        info.background().map(ClientAsset::id).ifPresent(out::writeIdentifier);
    }

    // -------------------------------------------------------------------------
    // Recipes, RecipeBook & Ghost Recipes (SlotDisplay + ItemStackTemplate)
    // -------------------------------------------------------------------------

    public static void encodeUpdateRecipes777(
        final RegistryFriendlyByteBuf out,
        final ClientboundUpdateRecipesPacket packet,
        final Compat777SessionState state
    ) {
        Map<ResourceKey<RecipePropertySet>, RecipePropertySet> itemSets = packet.itemSets();
        out.writeVarInt(itemSets.size());
        for (Map.Entry<ResourceKey<RecipePropertySet>, RecipePropertySet> e : itemSets.entrySet()) {
            ResourceKey.streamCodec(RecipePropertySet.TYPE_KEY).encode(out, e.getKey());
            // Compat777IdMapProvider automatically maps all Item IDs inside RecipePropertySet
            RecipePropertySet.STREAM_CODEC.encode(out, e.getValue());
        }
        List<SelectableRecipe.SingleInputEntry<StonecutterRecipe>> entries = packet.stonecutterRecipes().entries();
        out.writeVarInt(entries.size());
        for (SelectableRecipe.SingleInputEntry<StonecutterRecipe> entry : entries) {
            Ingredient.CONTENTS_STREAM_CODEC.encode(out, entry.input());
            encodeSlotDisplay777(out, entry.recipe().optionDisplay(), state);
        }
    }

    public static void encodeRecipeBookAdd777(
        final RegistryFriendlyByteBuf out,
        final ClientboundRecipeBookAddPacket packet,
        final Compat777SessionState state
    ) {
        List<ClientboundRecipeBookAddPacket.Entry> entries = packet.entries();
        out.writeVarInt(entries.size());
        for (ClientboundRecipeBookAddPacket.Entry entry : entries) {
            RecipeDisplayEntry rde = entry.contents();
            RecipeDisplayId.STREAM_CODEC.encode(out, rde.id());
            encodeRecipeDisplay777(out, rde.display(), state);
            ByteBufCodecs.OPTIONAL_VAR_INT.encode(out, rde.group());
            ByteBufCodecs.registry(Registries.RECIPE_BOOK_CATEGORY).encode(out, rde.category());
            Optional<List<Ingredient>> reqs = rde.craftingRequirements();
            out.writeBoolean(reqs.isPresent());
            if (reqs.isPresent()) {
                out.writeVarInt(reqs.get().size());
                for (Ingredient ing : reqs.get()) {
                    Ingredient.CONTENTS_STREAM_CODEC.encode(out, ing);
                }
            }
            out.writeByte(entry.flags());
        }
        out.writeBoolean(packet.replace());
    }

    public static void encodePlaceGhostRecipe777(
        final RegistryFriendlyByteBuf out,
        final ClientboundPlaceGhostRecipePacket packet,
        final Compat777SessionState state
    ) {
        out.writeContainerId(packet.containerId());
        encodeRecipeDisplay777(out, packet.recipeDisplay(), state);
    }

    public static void encodeRecipeDisplay777(
        final RegistryFriendlyByteBuf out,
        final RecipeDisplay display,
        final Compat777SessionState state
    ) {
        ByteBufCodecs.registry(Registries.RECIPE_DISPLAY).encode(out, display.type());
        if (display instanceof ShapelessCraftingRecipeDisplay d) {
            out.writeVarInt(d.ingredients().size());
            for (SlotDisplay sd : d.ingredients()) {
                encodeSlotDisplay777(out, sd, state);
            }
            encodeSlotDisplay777(out, d.result(), state);
            encodeSlotDisplay777(out, d.craftingStation(), state);
        } else if (display instanceof ShapedCraftingRecipeDisplay d) {
            out.writeVarInt(d.width());
            out.writeVarInt(d.height());
            out.writeVarInt(d.ingredients().size());
            for (SlotDisplay sd : d.ingredients()) {
                encodeSlotDisplay777(out, sd, state);
            }
            encodeSlotDisplay777(out, d.result(), state);
            encodeSlotDisplay777(out, d.craftingStation(), state);
        } else if (display instanceof FurnaceRecipeDisplay d) {
            encodeSlotDisplay777(out, d.ingredient(), state);
            encodeSlotDisplay777(out, d.fuel(), state);
            encodeSlotDisplay777(out, d.result(), state);
            encodeSlotDisplay777(out, d.craftingStation(), state);
            out.writeVarInt(d.duration());
            out.writeFloat(d.experience());
        } else if (display instanceof StonecutterRecipeDisplay d) {
            encodeSlotDisplay777(out, d.input(), state);
            encodeSlotDisplay777(out, d.result(), state);
            encodeSlotDisplay777(out, d.craftingStation(), state);
        } else if (display instanceof SmithingRecipeDisplay d) {
            encodeSlotDisplay777(out, d.template(), state);
            encodeSlotDisplay777(out, d.base(), state);
            encodeSlotDisplay777(out, d.addition(), state);
            encodeSlotDisplay777(out, d.result(), state);
            encodeSlotDisplay777(out, d.craftingStation(), state);
        } else {
            // Fallback: use native codec for any unknown custom RecipeDisplay
            @SuppressWarnings("unchecked")
            RecipeDisplay.Type<RecipeDisplay> t = (RecipeDisplay.Type<RecipeDisplay>) display.type();
            t.streamCodec().encode(out, display);
        }
    }

    public static void encodeSlotDisplay777(
        final RegistryFriendlyByteBuf out,
        final SlotDisplay display,
        final Compat777SessionState state
    ) {
        // Upgrade ItemSlotDisplay of any of the 28 new 26.4 items -> ItemStackSlotDisplay with localized name + lore!
        if (display instanceof SlotDisplay.ItemSlotDisplay itemDisplay) {
            int itemId779 = BuiltInRegistries.ITEM.getId(itemDisplay.item().value());
            if (Compat777Mappings.addedItemInfo(itemId779) != null) {
                ByteBufCodecs.registry(Registries.SLOT_DISPLAY).encode(out, SlotDisplay.ItemStackSlotDisplay.TYPE);
                Compat777ItemProjector.encodeItemStackTemplate777(
                    out,
                    new ItemStackTemplate(itemDisplay.item(), 1, net.minecraft.core.component.DataComponentPatch.EMPTY),
                    state
                );
                return;
            }
            ByteBufCodecs.registry(Registries.SLOT_DISPLAY).encode(out, SlotDisplay.ItemSlotDisplay.TYPE);
            Item.STREAM_CODEC.encode(out, itemDisplay.item());
            return;
        }
        if (display instanceof SlotDisplay.ItemStackSlotDisplay stackDisplay) {
            ByteBufCodecs.registry(Registries.SLOT_DISPLAY).encode(out, SlotDisplay.ItemStackSlotDisplay.TYPE);
            Compat777ItemProjector.encodeItemStackTemplate777(out, stackDisplay.stack(), state);
            return;
        }
        if (display instanceof SlotDisplay.OnlyWithComponent owc) {
            int compId779 = BuiltInRegistries.DATA_COMPONENT_TYPE.getId(owc.component());
            if (Compat777Mappings.mapDataComponent(compId779) < 0) {
                // 26.4-only component (e.g. dispense_behavior): safely collapse to underlying source SlotDisplay
                encodeSlotDisplay777(out, owc.source(), state);
                return;
            }
            ByteBufCodecs.registry(Registries.SLOT_DISPLAY).encode(out, SlotDisplay.OnlyWithComponent.TYPE);
            encodeSlotDisplay777(out, owc.source(), state);
            DataComponentType.STREAM_CODEC.encode(out, owc.component());
            return;
        }
        if (display instanceof SlotDisplay.Composite comp) {
            ByteBufCodecs.registry(Registries.SLOT_DISPLAY).encode(out, SlotDisplay.Composite.TYPE);
            out.writeVarInt(comp.contents().size());
            for (SlotDisplay sub : comp.contents()) {
                encodeSlotDisplay777(out, sub, state);
            }
            return;
        }
        if (display instanceof SlotDisplay.DyedSlotDemo dyed) {
            ByteBufCodecs.registry(Registries.SLOT_DISPLAY).encode(out, SlotDisplay.DyedSlotDemo.TYPE);
            encodeSlotDisplay777(out, dyed.dye(), state);
            encodeSlotDisplay777(out, dyed.target(), state);
            return;
        }
        if (display instanceof SlotDisplay.WithAnyPotion pot) {
            ByteBufCodecs.registry(Registries.SLOT_DISPLAY).encode(out, SlotDisplay.WithAnyPotion.TYPE);
            encodeSlotDisplay777(out, pot.display(), state);
            return;
        }
        if (display instanceof SlotDisplay.WithRemainder rem) {
            ByteBufCodecs.registry(Registries.SLOT_DISPLAY).encode(out, SlotDisplay.WithRemainder.TYPE);
            encodeSlotDisplay777(out, rem.input(), state);
            encodeSlotDisplay777(out, rem.remainder(), state);
            return;
        }
        if (display instanceof SlotDisplay.SmithingTrimDemoSlotDisplay trim) {
            ByteBufCodecs.registry(Registries.SLOT_DISPLAY).encode(out, SlotDisplay.SmithingTrimDemoSlotDisplay.TYPE);
            encodeSlotDisplay777(out, trim.base(), state);
            encodeSlotDisplay777(out, trim.material(), state);
            TrimPattern.STREAM_CODEC.encode(out, trim.pattern());
            return;
        }
        // Empty, AnyFuel, TagSlotDisplay (HolderSet<Item> uses Compat777IdMapProvider)
        SlotDisplay.STREAM_CODEC.encode(out, display);
    }

    // -------------------------------------------------------------------------
    // Commands Tree (26.4.1 SerializableArgument -> 26.3 Brigadier wire format)
    // -------------------------------------------------------------------------

    private record ExtractedNodeMeta(boolean executable, boolean restricted, @Nullable CustomSuggestion suggestion) {
    }

    /**
     * Translates a 26.4.1 (779) {@link ClientboundCommandsPacket} into the exact 26.3 (777)
     * {@code FriendlyByteBuf} command tree wire format so tab-completion works cleanly in PLAY.
     */
    public static void encodeCommands777(final ByteBuf rawOut, final ClientboundCommandsPacket packet) {
        Map<CommandNode<Object>, ExtractedNodeMeta> metaByNode = new IdentityHashMap<>();
        Map<ArgumentBuilder<Object, ?>, ExtractedNodeMeta> pendingMeta = new IdentityHashMap<>();

        ClientboundCommandsPacket.NodeBuilder<Object> extractor = new ClientboundCommandsPacket.NodeBuilder<>() {
            @Override
            public ArgumentBuilder<Object, ?> createLiteral(final String id) {
                return LiteralArgumentBuilder.literal(id);
            }

            @Override
            public ArgumentBuilder<Object, ?> createArgument(
                final String id,
                final ArgumentType<?> argumentType,
                final @Nullable CustomSuggestion customSuggestion
            ) {
                RequiredArgumentBuilder<Object, ?> b = RequiredArgumentBuilder.argument(id, argumentType);
                if (customSuggestion != null) {
                    pendingMeta.put(b, new ExtractedNodeMeta(false, false, customSuggestion));
                }
                return b;
            }

            @Override
            public ArgumentBuilder<Object, ?> configure(
                final ArgumentBuilder<Object, ?> input,
                final boolean executable,
                final boolean restricted
            ) {
                ExtractedNodeMeta prev = pendingMeta.get(input);
                CustomSuggestion sug = prev != null ? prev.suggestion() : null;
                pendingMeta.put(input, new ExtractedNodeMeta(executable, restricted, sug));
                if (executable) {
                    input.executes(ctx -> 0);
                }
                return new MetaCapturingBuilder(input, metaByNode, new ExtractedNodeMeta(executable, restricted, sug));
            }
        };

        RootCommandNode<Object> root = packet.getRoot(extractor);

        // BFS enumerate all nodes
        Reference2IntMap<CommandNode<Object>> nodeToId = new Reference2IntOpenHashMap<>();
        List<CommandNode<Object>> ordered = new ArrayList<>();
        Queue<CommandNode<Object>> queue = new ArrayDeque<>();
        queue.add(root);
        while (!queue.isEmpty()) {
            CommandNode<Object> node = queue.poll();
            if (!nodeToId.containsKey(node)) {
                nodeToId.put(node, ordered.size());
                ordered.add(node);
                queue.addAll(node.getChildren());
                if (node.getRedirect() != null) {
                    queue.add(node.getRedirect());
                }
            }
        }

        FriendlyByteBuf out = new FriendlyByteBuf(rawOut);
        out.writeVarInt(ordered.size());

        for (CommandNode<Object> node : ordered) {
            ExtractedNodeMeta meta = metaByNode.get(node);
            int flags = 0;
            if (node instanceof RootCommandNode<?>) {
                flags |= CMD_TYPE_ROOT;
            } else if (node instanceof LiteralCommandNode<?>) {
                flags |= CMD_TYPE_LITERAL;
            } else if (node instanceof ArgumentCommandNode<?, ?>) {
                flags |= CMD_TYPE_ARGUMENT;
            }
            if ((meta != null && meta.executable()) || node.getCommand() != null) {
                flags |= CMD_FLAG_EXECUTABLE;
            }
            if (node.getRedirect() != null) {
                flags |= CMD_FLAG_REDIRECT;
            }
            if (meta != null && meta.restricted()) {
                flags |= CMD_FLAG_RESTRICTED;
            }

            boolean forceAskServer = false;
            if (node instanceof ArgumentCommandNode<?, ?> argNode) {
                forceAskServer = needsAskServerSuggestion(argNode.getType());
                if (forceAskServer || (meta != null && meta.suggestion() != null)) {
                    flags |= CMD_FLAG_SUGGESTIONS;
                }
            }

            out.writeByte(flags);

            // Children indices
            out.writeVarInt(node.getChildren().size());
            for (CommandNode<Object> child : node.getChildren()) {
                out.writeVarInt(nodeToId.getInt(child));
            }

            // Redirect index
            if (node.getRedirect() != null) {
                out.writeVarInt(nodeToId.getInt(node.getRedirect()));
            }

            // Stub payload
            if (node instanceof LiteralCommandNode<?> lit) {
                out.writeUtf(lit.getLiteral());
            } else if (node instanceof ArgumentCommandNode<?, ?> argNode) {
                out.writeUtf(argNode.getName());
                encodeCommandArgument777(out, argNode.getType());
                if ((flags & CMD_FLAG_SUGGESTIONS) != 0) {
                    out.writeIdentifier(SUGGEST_ASK_SERVER);
                }
            }
        }

        out.writeVarInt(nodeToId.getInt(root));
    }

    private static boolean needsAskServerSuggestion(final ArgumentType<?> type) {
        if (type instanceof SerializableArgument.BrigadierWrapper<?> wrapper) {
            SerializableArgument<?> sa = wrapper.argument();
            if (sa instanceof BooleanArgument
                || sa instanceof FloatArgument
                || sa instanceof DoubleArgument
                || sa instanceof IntegerArgument
                || sa instanceof LongArgument
                || sa instanceof StringArgument
                || sa instanceof EntityArgument
                || sa instanceof ScoreHolderArgument
                || sa instanceof TimeArgument
                || sa instanceof Vec2Argument
                || sa instanceof Vec3Argument) {
                return false;
            }
            int id779 = BuiltInRegistries.COMMAND_ARGUMENT_TYPE.getId(sa.type());
            return SPECIAL_779_CMD_ARGS.contains(id779) || mapCommandArg(id779) < 0;
        }
        return !(type instanceof BoolArgumentType
            || type instanceof FloatArgumentType
            || type instanceof DoubleArgumentType
            || type instanceof IntegerArgumentType
            || type instanceof LongArgumentType
            || type instanceof StringArgumentType);
    }

    private static void encodeCommandArgument777(final FriendlyByteBuf out, final ArgumentType<?> type) {
        // 26.4.1 wraps all command argument types in SerializableArgument.BrigadierWrapper
        if (type instanceof SerializableArgument.BrigadierWrapper<?> wrapper) {
            SerializableArgument<?> sa = wrapper.argument();
            if (sa instanceof BooleanArgument) {
                out.writeVarInt(ARG_777_BOOL);
                return;
            }
            if (sa instanceof FloatArgument fa) {
                out.writeVarInt(ARG_777_FLOAT);
                // MinMaxBounds.Bounds<Float> wire format matches 26.3 FloatArgumentInfo (flags + min + max)
                encodeArgCodec(FloatArgument.TYPE.streamCodec(), out, fa);
                return;
            }
            if (sa instanceof DoubleArgument da) {
                out.writeVarInt(ARG_777_DOUBLE);
                encodeArgCodec(DoubleArgument.TYPE.streamCodec(), out, da);
                return;
            }
            if (sa instanceof IntegerArgument ia) {
                out.writeVarInt(ARG_777_INTEGER);
                encodeArgCodec(IntegerArgument.TYPE.streamCodec(), out, ia);
                return;
            }
            if (sa instanceof LongArgument la) {
                out.writeVarInt(ARG_777_LONG);
                encodeArgCodec(LongArgument.TYPE.streamCodec(), out, la);
                return;
            }
            if (sa instanceof StringArgument.Word) {
                out.writeVarInt(ARG_777_STRING);
                out.writeVarInt(0); // SINGLE_WORD
                return;
            }
            if (sa instanceof StringArgument.Quoted) {
                out.writeVarInt(ARG_777_STRING);
                out.writeVarInt(1); // QUOTABLE_PHRASE
                return;
            }
            if (sa instanceof StringArgument.Greedy) {
                out.writeVarInt(ARG_777_STRING);
                out.writeVarInt(2); // GREEDY_PHRASE
                return;
            }
            if (sa instanceof EntityArgument ea) {
                out.writeVarInt(ARG_777_ENTITY);
                EntityArgument.STREAM_CODEC.encode(out, ea);
                return;
            }
            if (sa instanceof ScoreHolderArgument sha) {
                out.writeVarInt(ARG_777_SCORE_HOLDER);
                encodeArgCodec(ScoreHolderArgument.TYPE.streamCodec(), out, sha);
                return;
            }
            if (sa instanceof TimeArgument ta) {
                out.writeVarInt(ARG_777_TIME);
                // 26.4.1 TimeArgument uses MinMaxBounds.Bounds<Integer>; 26.3 TimeArgument.Info writes a single int min
                ByteBuf tmp = Unpooled.buffer(16);
                try {
                    encodeArgCodec(TimeArgument.TYPE.streamCodec(), tmp, ta);
                    byte flags = tmp.readByte();
                    int min = (flags & 1) != 0 ? tmp.readInt() : 0;
                    out.writeInt(min);
                } finally {
                    tmp.release();
                }
                return;
            }
            if (sa instanceof Vec2Argument) {
                out.writeVarInt(ARG_777_VEC2); // 26.3 Vec2 is a 0-payload singleton (no auto-center bool)
                return;
            }
            if (sa instanceof Vec3Argument) {
                out.writeVarInt(ARG_777_VEC3); // 26.3 Vec3 is a 0-payload singleton (no auto-center bool)
                return;
            }

            // All 40 pure singleton parsers (angle, block_pos, block_state, gamemode, item_stack, uuid, etc.)
            int id779 = BuiltInRegistries.COMMAND_ARGUMENT_TYPE.getId(sa.type());
            int id777 = mapCommandArg(id779);
            if (id777 >= 0 && !SPECIAL_779_CMD_ARGS.contains(id779)) {
                out.writeVarInt(id777);
                return;
            }

            // Safe universal fallback for 26.4-new / complex parsers (pattern, resource, context_*_provider, loot_*, slot_source)
            // Paired with minecraft:ask_server live server tab-completion!
            out.writeVarInt(ARG_777_STRING);
            out.writeVarInt(StringArgumentType.StringType.QUOTABLE_PHRASE.ordinal());
            return;
        }

        // Direct Brigadier primitive fallback (if constructed outside SerializableArgument)
        if (type instanceof BoolArgumentType) {
            out.writeVarInt(ARG_777_BOOL);
        } else if (type instanceof FloatArgumentType f) {
            out.writeVarInt(ARG_777_FLOAT);
            boolean hasMin = f.getMinimum() != -Float.MAX_VALUE;
            boolean hasMax = f.getMaximum() != Float.MAX_VALUE;
            out.writeByte((hasMin ? 1 : 0) | (hasMax ? 2 : 0));
            if (hasMin) {
                out.writeFloat(f.getMinimum());
            }
            if (hasMax) {
                out.writeFloat(f.getMaximum());
            }
        } else if (type instanceof DoubleArgumentType d) {
            out.writeVarInt(ARG_777_DOUBLE);
            boolean hasMin = d.getMinimum() != -Double.MAX_VALUE;
            boolean hasMax = d.getMaximum() != Double.MAX_VALUE;
            out.writeByte((hasMin ? 1 : 0) | (hasMax ? 2 : 0));
            if (hasMin) {
                out.writeDouble(d.getMinimum());
            }
            if (hasMax) {
                out.writeDouble(d.getMaximum());
            }
        } else if (type instanceof IntegerArgumentType i) {
            out.writeVarInt(ARG_777_INTEGER);
            boolean hasMin = i.getMinimum() != Integer.MIN_VALUE;
            boolean hasMax = i.getMaximum() != Integer.MAX_VALUE;
            out.writeByte((hasMin ? 1 : 0) | (hasMax ? 2 : 0));
            if (hasMin) {
                out.writeInt(i.getMinimum());
            }
            if (hasMax) {
                out.writeInt(i.getMaximum());
            }
        } else if (type instanceof LongArgumentType l) {
            out.writeVarInt(ARG_777_LONG);
            boolean hasMin = l.getMinimum() != Long.MIN_VALUE;
            boolean hasMax = l.getMaximum() != Long.MAX_VALUE;
            out.writeByte((hasMin ? 1 : 0) | (hasMax ? 2 : 0));
            if (hasMin) {
                out.writeLong(l.getMinimum());
            }
            if (hasMax) {
                out.writeLong(l.getMaximum());
            }
        } else if (type instanceof StringArgumentType s) {
            out.writeVarInt(ARG_777_STRING);
            out.writeVarInt(s.getType().ordinal());
        } else {
            out.writeVarInt(ARG_777_STRING);
            out.writeVarInt(StringArgumentType.StringType.QUOTABLE_PHRASE.ordinal());
        }
    }

    private static int mapCommandArg(final int id779) {
        return (id779 >= 0 && id779 < Compat777Mappings.COMMAND_ARG_779_TO_777.length)
            ? Compat777Mappings.COMMAND_ARG_779_TO_777[id779]
            : -1;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void encodeArgCodec(final net.minecraft.network.codec.StreamCodec codec, final ByteBuf out, final Object value) {
        codec.encode(out, value);
    }

    private static final class MetaCapturingBuilder extends ArgumentBuilder<Object, MetaCapturingBuilder> {
        private final ArgumentBuilder<Object, ?> delegate;
        private final Map<CommandNode<Object>, ExtractedNodeMeta> metaByNode;
        private final ExtractedNodeMeta meta;

        private MetaCapturingBuilder(
            final ArgumentBuilder<Object, ?> delegate,
            final Map<CommandNode<Object>, ExtractedNodeMeta> metaByNode,
            final ExtractedNodeMeta meta
        ) {
            this.delegate = delegate;
            this.metaByNode = metaByNode;
            this.meta = meta;
        }

        @Override
        protected MetaCapturingBuilder getThis() {
            return this;
        }

        @Override
        public CommandNode<Object> build() {
            CommandNode<Object> built = this.delegate.build();
            this.metaByNode.put(built, this.meta);
            return built;
        }
    }
}
