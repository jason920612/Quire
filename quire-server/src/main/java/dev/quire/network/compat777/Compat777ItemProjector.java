package dev.quire.network.compat777;

import io.netty.buffer.ByteBuf;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.DecoderException;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedSet;
import net.minecraft.ChatFormatting;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.component.DataComponentExactPredicate;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.core.component.TypedDataComponent;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.ItemUseAnimation;
import net.minecraft.world.item.alchemy.Potion;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.component.BundleContents;
import net.minecraft.world.item.component.ChargedProjectiles;
import net.minecraft.world.item.component.Consumable;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.component.TooltipDisplay;
import net.minecraft.world.item.component.TypedEntityData;
import net.minecraft.world.item.consume_effects.ConsumeEffect;
import net.minecraft.world.item.equipment.EquipmentAsset;
import net.minecraft.world.item.equipment.EquipmentAssets;
import net.minecraft.world.item.equipment.Equippable;

/**
 * Projects {@link ItemStack} and {@link DataComponentPatch} wire encodings between
 * Minecraft 26.4.1 (779) and Minecraft 26.3 (777).
 *
 * <p>Handles:
 * <ul>
 *   <li>Stripping 26.4-only {@code DataComponents.DISPENSE_BEHAVIOR}.</li>
 *   <li>Wire-format translation of {@link TooltipDisplay} (no {@code splitLines} in 777),
 *       {@link Consumable} (mandatory sound in 777), and {@link Equippable} (mandatory
 *       {@code equipSound} &amp; {@code shearingSound} in 777).</li>
 *   <li>Sanitizing {@code freezing} / {@code long_freezing} {@link PotionContents} into
 *       ice-blue ({@code 0x9EEEEE}) custom-colored potions with localized display names.</li>
 *   <li>Rewriting {@code frostbite_spawn_egg} {@code ENTITY_DATA} to {@code minecraft:zombie}.</li>
 *   <li>Applying localized names &amp; {@code Minecraft 26.4} lore for all 28 newly-added items
 *       without ever mutating the canonical server-side {@link ItemStack}.</li>
 * </ul>
 */
public final class Compat777ItemProjector {
    private static final int FREEZING_POTION_COLOR = 0x9EEEEE;
    private static final String CREATIVE_TOKEN_KEY = "quire_compat777_token";

    private Compat777ItemProjector() {
    }

    public static void encodeOptionalItemStack777(
        final RegistryFriendlyByteBuf out,
        final ItemStack stack,
        final Compat777SessionState state
    ) {
        if (stack == null || stack.isEmpty()) {
            out.writeVarInt(0);
            return;
        }
        encodeItemStack777(out, stack, state);
    }

    public static void encodeItemStack777(
        final RegistryFriendlyByteBuf out,
        final ItemStack stack,
        final Compat777SessionState state
    ) {
        if (stack == null || stack.isEmpty()) {
            out.writeVarInt(0);
            return;
        }

        int itemId779 = BuiltInRegistries.ITEM.getId(stack.getItem());
        Compat777Mappings.AddedItemInfo addedInfo = Compat777Mappings.addedItemInfo(itemId779);
        String lang = state != null ? state.clientLanguage() : "en_us";

        out.writeVarInt(stack.getCount());
        // Item.STREAM_CODEC uses out.ids() -> Compat777IdMapProvider automatically writes the 777 Item ID!
        Item.STREAM_CODEC.encode(out, stack.typeHolder());

        DataComponentPatch patch = buildProjectedPatch(stack.getComponentsPatch(), addedInfo, lang, stack, state);
        encodeDataComponentPatch777(out, patch, state);
    }

    /**
     * Encodes an {@link ItemStackTemplate} (used in Advancements {@code DisplayInfo} and
     * RecipeBook {@code SlotDisplay.ItemStackSlotDisplay}) in Minecraft 26.3 (777) wire format.
     */
    public static void encodeItemStackTemplate777(
        final RegistryFriendlyByteBuf out,
        final ItemStackTemplate template,
        final Compat777SessionState state
    ) {
        int itemId779 = BuiltInRegistries.ITEM.getId(template.item().value());
        Compat777Mappings.AddedItemInfo addedInfo = Compat777Mappings.addedItemInfo(itemId779);
        String lang = state != null ? state.clientLanguage() : "en_us";

        Item.STREAM_CODEC.encode(out, template.item());
        out.writeVarInt(template.count());
        DataComponentPatch patch = buildProjectedPatch(template.components(), addedInfo, lang, null, null);
        encodeDataComponentPatch777(out, patch, state);
    }

    /**
     * Encodes a {@link DataComponentExactPredicate} (used in {@code ItemCost} for Merchant offers)
     * in Minecraft 26.3 (777) wire format, dropping 26.4-only components and translating
     * {@link TooltipDisplay}/{@link Consumable}/{@link Equippable}.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void encodeDataComponentExactPredicate777(
        final RegistryFriendlyByteBuf out,
        final DataComponentExactPredicate predicate,
        final Compat777SessionState state
    ) {
        if (predicate == null || predicate.isEmpty()) {
            out.writeVarInt(0);
            return;
        }
        DataComponentPatch projected = buildProjectedPatch(predicate.asPatch(), null, state != null ? state.clientLanguage() : "en_us");
        List<TypedDataComponent<?>> valid = new ArrayList<>();
        for (TypedDataComponent<?> entry : projected.split().added()) {
            int typeId779 = BuiltInRegistries.DATA_COMPONENT_TYPE.getId(entry.type());
            if (Compat777Mappings.mapDataComponent(typeId779) >= 0) {
                valid.add(entry);
            }
        }
        out.writeVarInt(valid.size());
        for (TypedDataComponent<?> entry : valid) {
            DataComponentType type = entry.type();
            DataComponentType.STREAM_CODEC.encode(out, type);
            encodeComponentValue777(out, type, entry.value(), state);
        }
    }

    /**
     * Produces a non-mutating 777-projected {@link ItemStack} view (with fallback item and
     * projected patch) for {@link Compat777RemoteSlot} {@code HashedStack} comparison.
     */
    public static ItemStack projectItemStackFor777(
        final ItemStack canonical,
        final Compat777SessionState state
    ) {
        if (canonical == null || canonical.isEmpty()) {
            return ItemStack.EMPTY;
        }
        int itemId779 = BuiltInRegistries.ITEM.getId(canonical.getItem());
        Compat777Mappings.AddedItemInfo addedInfo = Compat777Mappings.addedItemInfo(itemId779);
        DataComponentPatch orig = canonical.getComponentsPatch();
        if (addedInfo == null && !hasSpecialComponent(orig)) {
            return canonical;
        }
        String lang = state != null ? state.clientLanguage() : "en_us";
        int mapped777 = Compat777Mappings.mapItem(itemId779);
        int fallback779 = (mapped777 >= 0 && mapped777 < Compat777Mappings.ITEM_777_TO_779.length)
            ? Compat777Mappings.ITEM_777_TO_779[mapped777]
            : -1;
        Item fallbackItem = fallback779 >= 0 ? BuiltInRegistries.ITEM.byId(fallback779) : canonical.getItem();
        if (fallbackItem == null) {
            fallbackItem = canonical.getItem();
        }
        DataComponentPatch projectedPatch = buildProjectedPatch(orig, addedInfo, lang, canonical, state);
        return new ItemStack(fallbackItem.builtInRegistryHolder(), canonical.getCount(), projectedPatch);
    }

    public static DataComponentPatch buildProjectedPatch(
        final DataComponentPatch orig,
        final Compat777Mappings.AddedItemInfo addedInfo,
        final String lang
    ) {
        return buildProjectedPatch(orig, addedInfo, lang, null, null);
    }

    private static DataComponentPatch buildProjectedPatch(
        final DataComponentPatch orig,
        final Compat777Mappings.AddedItemInfo addedInfo,
        final String lang,
        final ItemStack canonicalForCreative,
        final Compat777SessionState state
    ) {
        boolean needsRewrite = addedInfo != null || hasSpecialComponent(orig);
        if (!needsRewrite) {
            return orig;
        }

        DataComponentPatch.Builder builder = DataComponentPatch.builder();
        boolean hasCustomName = false;
        boolean hasItemName = false;
        ItemLore existingLore = null;
        CustomData existingCustomData = null;
        TooltipDisplay existingTooltipDisplay = null;
        boolean hasFreezingPotion = false;
        boolean isLongFreezingPotion = false;

        DataComponentPatch.SplitResult split = orig.split();
        for (DataComponentType<?> removedType : split.removed()) {
            if (removedType == DataComponents.DISPENSE_BEHAVIOR) {
                continue; // 26.4-only component, strip for 777
            }
            builder.remove(removedType);
        }
        for (TypedDataComponent<?> entry : split.added()) {
            DataComponentType<?> type = entry.type();
            if (type == DataComponents.DISPENSE_BEHAVIOR) {
                continue; // 26.4-only component, strip for 777
            }
            Object val = entry.value();
            if (type == DataComponents.CUSTOM_NAME) {
                hasCustomName = true;
            } else if (type == DataComponents.ITEM_NAME) {
                hasItemName = true;
            } else if (type == DataComponents.LORE && val instanceof ItemLore lore) {
                existingLore = lore;
                continue; // re-added below with appended 26.4 badge if needed
            } else if (type == DataComponents.CUSTOM_DATA && val instanceof CustomData cd) {
                existingCustomData = cd;
                continue; // re-added below with deterministic creative projection token if needed
            } else if (type == DataComponents.TOOLTIP_DISPLAY && val instanceof TooltipDisplay td) {
                existingTooltipDisplay = td;
                continue; // re-added below if we also need to hide fallback tooltip lines
            } else if (type == DataComponents.POTION_CONTENTS && val instanceof PotionContents pc) {
                PotionProjectionResult res = projectPotionContents(pc);
                hasFreezingPotion = res.wasFreezing;
                isLongFreezingPotion = res.wasLongFreezing;
                builder.set(DataComponents.POTION_CONTENTS, res.projected);
                continue;
            } else if (type == DataComponents.ENTITY_DATA && val instanceof TypedEntityData<?> ted) {
                TypedEntityData<?> fixed = projectEntityData(ted);
                putTyped(builder, DataComponents.ENTITY_DATA, fixed);
                continue;
            }
            putTyped(builder, type, val);
        }

        // Attach deterministic creative-mode restoration token for projected 26.4 items/potions
        // (keeps both Survival HashedStack and Creative SetCreativeModeSlot 100% consistent!)
        if (state != null && canonicalForCreative != null && !canonicalForCreative.isEmpty()
            && (addedInfo != null || hasFreezingPotion)) {
            int itemId779 = BuiltInRegistries.ITEM.getId(canonicalForCreative.getItem());
            String token = Integer.toHexString(itemId779) + ":" + Integer.toHexString(orig.hashCode());
            state.rememberCreativeProjection(token, canonicalForCreative);
            CompoundTag tag = existingCustomData != null ? existingCustomData.copyTag() : new CompoundTag();
            tag.putString(CREATIVE_TOKEN_KEY, token);
            builder.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        } else if (existingCustomData != null) {
            builder.set(DataComponents.CUSTOM_DATA, existingCustomData);
        }

        // Inject clean localized display name + lore for the 28 new 26.4 items (never overwriting anvil CUSTOM_NAME)
        DataComponentType<?> extraHiddenTooltipComponent = null;
        if (addedInfo != null) {
            String displayName = addedInfo.localizedName(lang);
            if (!hasCustomName && !hasItemName) {
                builder.set(DataComponents.ITEM_NAME, Component.literal(displayName));
            }
            List<Component> lines = existingLore != null ? new ArrayList<>(existingLore.lines()) : new ArrayList<>();
            if ("minecraft:music_disc_flurry".equals(addedInfo.canonicalKey())) {
                extraHiddenTooltipComponent = DataComponents.JUKEBOX_PLAYABLE;
                lines.add(Component.literal("Hyper Potions - Flurry").withStyle(style -> style.withColor(ChatFormatting.GRAY).withItalic(false)));
            }
            if (hasCustomName) {
                String origPrefix = isZhTw(lang) ? "原始物品：" : (isZh(lang) ? "原始物品：" : "Item: ");
                lines.add(Component.literal(origPrefix + displayName).withStyle(style -> style.withColor(ChatFormatting.GRAY).withItalic(false)));
            }
            lines.add(Component.literal("Minecraft 26.4").withStyle(style -> style.withColor(ChatFormatting.DARK_GRAY).withItalic(false)));
            builder.set(DataComponents.LORE, new ItemLore(lines));
        } else if (hasFreezingPotion) {
            extraHiddenTooltipComponent = DataComponents.POTION_CONTENTS;
            if (!hasCustomName && !hasItemName) {
                String title = isZhTw(lang)
                    ? (isLongFreezingPotion ? "冰凍藥水（延長）" : "冰凍藥水")
                    : (isZh(lang)
                        ? (isLongFreezingPotion ? "冰冻药水（延长）" : "冰冻药水")
                        : (isLongFreezingPotion ? "Potion of Freezing (1:30)" : "Potion of Freezing (0:45)"));
                // PotionItem.getName() ignores ITEM_NAME when PotionContents is present -> use non-italic CUSTOM_NAME
                // so 26.3 never renders "Uncraftable Potion" / "無法合成的藥水"!
                builder.set(DataComponents.CUSTOM_NAME, Component.literal(title).withStyle(style -> style.withItalic(false)));
            }
            List<Component> lines = existingLore != null ? new ArrayList<>(existingLore.lines()) : new ArrayList<>();
            String durLine = isZh(lang)
                ? (isLongFreezingPotion ? "冰凍（1:30）" : "冰凍（0:45）")
                : (isLongFreezingPotion ? "Freezing (1:30)" : "Freezing (0:45)");
            lines.add(Component.literal(durLine).withStyle(style -> style.withColor(ChatFormatting.AQUA).withItalic(false)));
            lines.add(Component.literal("Minecraft 26.4").withStyle(style -> style.withColor(ChatFormatting.DARK_GRAY).withItalic(false)));
            builder.set(DataComponents.LORE, new ItemLore(lines));
        } else if (existingLore != null) {
            builder.set(DataComponents.LORE, existingLore);
        }

        if (extraHiddenTooltipComponent != null) {
            TooltipDisplay base = existingTooltipDisplay != null ? existingTooltipDisplay : TooltipDisplay.DEFAULT;
            builder.set(DataComponents.TOOLTIP_DISPLAY, base.withHidden(extraHiddenTooltipComponent, true));
        } else if (existingTooltipDisplay != null) {
            builder.set(DataComponents.TOOLTIP_DISPLAY, existingTooltipDisplay);
        }

        return builder.build();
    }

    private static boolean hasSpecialComponent(final DataComponentPatch patch) {
        if (patch.isEmpty()) {
            return false;
        }
        for (DataComponentType<?> t : patch.map.keySet()) {
            if (t == DataComponents.DISPENSE_BEHAVIOR
                || t == DataComponents.POTION_CONTENTS
                || t == DataComponents.ENTITY_DATA) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void putTyped(final DataComponentPatch.Builder builder, final DataComponentType type, final Object val) {
        builder.set(type, val);
    }

    private record PotionProjectionResult(PotionContents projected, boolean wasFreezing, boolean wasLongFreezing) {
    }

    private static PotionProjectionResult projectPotionContents(final PotionContents pc) {
        boolean wasFreezing = false;
        boolean wasLong = false;
        Optional<Holder<Potion>> potOpt = pc.potion();
        if (potOpt.isPresent()) {
            int potId = BuiltInRegistries.POTION.getId(potOpt.get().value());
            if (potId == Compat777Mappings.POTION_FREEZING_779) {
                wasFreezing = true;
                potOpt = Optional.empty();
            } else if (potId == Compat777Mappings.POTION_LONG_FREEZING_779) {
                wasFreezing = true;
                wasLong = true;
                potOpt = Optional.empty();
            }
        }

        List<MobEffectInstance> filtered = new ArrayList<>(pc.customEffects().size());
        for (MobEffectInstance inst : pc.customEffects()) {
            int effId = BuiltInRegistries.MOB_EFFECT.getId(inst.getEffect().value());
            if (effId == Compat777Mappings.EFFECT_FREEZING_779) {
                wasFreezing = true;
                continue;
            }
            filtered.add(inst);
        }

        if (!wasFreezing) {
            return new PotionProjectionResult(pc, false, false);
        }
        Optional<Integer> color = pc.customColor().isPresent() ? pc.customColor() : Optional.of(FREEZING_POTION_COLOR);
        return new PotionProjectionResult(new PotionContents(potOpt, color, filtered, pc.customName()), true, wasLong);
    }

    @SuppressWarnings("unchecked")
    private static TypedEntityData<?> projectEntityData(final TypedEntityData<?> ted) {
        if (ted.type() instanceof EntityType<?> et) {
            int id779 = BuiltInRegistries.ENTITY_TYPE.getId(et);
            if (id779 == Compat777Mappings.ENTITY_FROSTBITE_779) {
                CompoundTag tag = ted.copyTagWithoutId();
                return TypedEntityData.of(EntityTypes.ZOMBIE, tag);
            }
        }
        return ted;
    }

    /**
     * Encodes a {@link DataComponentPatch} using Minecraft 26.3 (777) wire format for
     * {@link TooltipDisplay}, {@link Consumable}, {@link Equippable}, and nested containers.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void encodeDataComponentPatch777(
        final RegistryFriendlyByteBuf out,
        final DataComponentPatch patch,
        final Compat777SessionState state
    ) {
        if (patch.isEmpty()) {
            out.writeVarInt(0);
            out.writeVarInt(0);
            return;
        }

        Map<DataComponentType<?>, Object> added = new LinkedHashMap<>();
        List<DataComponentType<?>> removed = new ArrayList<>();

        DataComponentPatch.SplitResult split = patch.split();
        for (TypedDataComponent<?> entry : split.added()) {
            DataComponentType<?> type = entry.type();
            int typeId779 = BuiltInRegistries.DATA_COMPONENT_TYPE.getId(type);
            if (Compat777Mappings.mapDataComponent(typeId779) < 0) {
                continue; // Drop unsupported 26.4 components (e.g. dispense_behavior)
            }
            added.put(type, entry.value());
        }
        for (DataComponentType<?> type : split.removed()) {
            int typeId779 = BuiltInRegistries.DATA_COMPONENT_TYPE.getId(type);
            if (Compat777Mappings.mapDataComponent(typeId779) < 0) {
                continue; // Drop unsupported 26.4 components (e.g. dispense_behavior)
            }
            removed.add(type);
        }

        out.writeVarInt(added.size());
        out.writeVarInt(removed.size());

        for (Map.Entry<DataComponentType<?>, Object> e : added.entrySet()) {
            DataComponentType type = e.getKey();
            Object val = e.getValue();
            DataComponentType.STREAM_CODEC.encode(out, type);
            encodeComponentValue777(out, type, val, state);
        }

        for (DataComponentType<?> type : removed) {
            DataComponentType.STREAM_CODEC.encode(out, type);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void encodeComponentValue777(
        final RegistryFriendlyByteBuf out,
        final DataComponentType type,
        final Object value,
        final Compat777SessionState state
    ) {
        if (type == DataComponents.TOOLTIP_DISPLAY && value instanceof TooltipDisplay td) {
            // 26.3 omits boolean splitLines!
            out.writeBoolean(td.hideTooltip());
            List<DataComponentType<?>> filtered = new ArrayList<>(td.hiddenComponents().size());
            for (DataComponentType<?> hidden : td.hiddenComponents()) {
                if (Compat777Mappings.mapDataComponent(BuiltInRegistries.DATA_COMPONENT_TYPE.getId(hidden)) >= 0) {
                    filtered.add(hidden);
                }
            }
            out.writeVarInt(filtered.size());
            for (DataComponentType<?> hidden : filtered) {
                DataComponentType.STREAM_CODEC.encode(out, hidden);
            }
            return;
        }

        if (type == DataComponents.CONSUMABLE && value instanceof Consumable c) {
            // 26.3 has mandatory Holder<SoundEvent> sound (not Optional)
            out.writeFloat(c.consumeSeconds());
            ItemUseAnimation.STREAM_CODEC.encode(out, c.animation());
            encodeMandatorySoundHolder777(out, c.sound());
            out.writeBoolean(c.hasConsumeParticles());
            ConsumeEffect.STREAM_CODEC.apply(ByteBufCodecs.list()).encode(out, c.onConsumeEffects());
            return;
        }

        if (type == DataComponents.EQUIPPABLE && value instanceof Equippable eq) {
            // 26.3 has mandatory equipSound and mandatory shearingSound
            EquipmentSlot.STREAM_CODEC.encode(out, eq.slot());
            encodeMandatorySoundHolder777(out, eq.equipSound());
            ResourceKey.streamCodec(EquipmentAssets.ROOT_ID).apply(ByteBufCodecs::optional).encode(out, eq.assetId());
            Identifier.STREAM_CODEC.apply(ByteBufCodecs::optional).encode(out, eq.cameraOverlay());
            ByteBufCodecs.holderSet(Registries.ENTITY_TYPE).apply(ByteBufCodecs::optional).encode(out, eq.allowedEntities());
            out.writeBoolean(eq.dispensable());
            out.writeBoolean(eq.swappable());
            out.writeBoolean(eq.damageOnHurt());
            out.writeBoolean(eq.equipOnInteract());
            out.writeBoolean(eq.canBeSheared());
            encodeMandatorySoundHolder777(out, eq.shearingSound());
            return;
        }

        // Default: delegate directly to Mojang's StreamCodec (uses Compat777IdMapProvider for all nested registry IDs!)
        StreamCodec<? super RegistryFriendlyByteBuf, Object> codec = type.streamCodec();
        codec.encode(out, value);
    }

    /**
     * Encodes a mandatory 26.3 {@code Holder<SoundEvent>} where {@code Optional.empty()} maps to
     * 26.3's {@code minecraft:intentionally_empty} (ID 1119 -> wire VarInt {@code 1119 + 1 = 1120}).
     */
    public static void encodeMandatorySoundHolder777(
        final RegistryFriendlyByteBuf out,
        final Optional<Holder<SoundEvent>> soundOpt
    ) {
        if (soundOpt.isPresent()) {
            SoundEvent.STREAM_CODEC.encode(out, soundOpt.get());
        } else {
            // Holder wire format: VarInt(registryId + 1) when kind == REFERENCE
            out.writeVarInt(Compat777Mappings.SOUND_INTENTIONALLY_EMPTY_777 + 1);
        }
    }

    /**
     * Decodes a 26.3 (777) {@link ItemStack} sent C2S with standard (non-delimited) patches.
     */
    public static ItemStack decodeOptionalItemStack777(
        final RegistryFriendlyByteBuf in,
        final Compat777SessionState state
    ) {
        return decodeOptionalItemStack777(in, state, false);
    }

    /**
     * Decodes a 26.3 (777) untrusted {@link ItemStack} sent C2S (e.g.
     * {@code ServerboundSetCreativeModeSlotPacket}), which uses
     * {@link DataComponentPatch#DELIMITED_STREAM_CODEC} (VarInt byte-length prefix before
     * every added component value).
     */
    public static ItemStack decodeOptionalUntrustedItemStack777(
        final RegistryFriendlyByteBuf in,
        final Compat777SessionState state
    ) {
        return decodeOptionalItemStack777(in, state, true);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ItemStack decodeOptionalItemStack777(
        final RegistryFriendlyByteBuf in,
        final Compat777SessionState state,
        final boolean delimited
    ) {
        int count = in.readVarInt();
        if (count <= 0) {
            return ItemStack.EMPTY;
        }
        Holder<Item> itemHolder = Item.STREAM_CODEC.decode(in);
        DataComponentPatch patch = decodeDataComponentPatch777(in, delimited);
        ItemStack decoded = new ItemStack(itemHolder, count, patch);

        // If Creative mode echoed back a projected 26.4 item token, restore canonical 779 stack!
        if (state != null) {
            CustomData customData = decoded.get(DataComponents.CUSTOM_DATA);
            if (customData != null) {
                Optional<String> token = customData.copyTag().getString(CREATIVE_TOKEN_KEY);
                if (token.isPresent()) {
                    ItemStack canonical = state.resolveCreativeProjection(token.get());
                    if (canonical != null) {
                        canonical.setCount(count);
                        return canonical;
                    }
                }
            }
        }
        return decoded;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static DataComponentPatch decodeDataComponentPatch777(
        final RegistryFriendlyByteBuf in,
        final boolean delimited
    ) {
        int addedCount = in.readVarInt();
        int removedCount = in.readVarInt();
        if (addedCount == 0 && removedCount == 0) {
            return DataComponentPatch.EMPTY;
        }
        DataComponentPatch.Builder builder = DataComponentPatch.builder();
        for (int i = 0; i < addedCount; i++) {
            DataComponentType type = DataComponentType.STREAM_CODEC.decode(in);
            Object val;
            if (delimited) {
                int compLen = in.readVarInt();
                if (compLen < 0 || compLen > in.readableBytes()) {
                    throw new DecoderException(
                        "[Compat777] Invalid delimited component length " + compLen
                            + " for " + type + " (readable=" + in.readableBytes() + ")"
                    );
                }
                ByteBuf slice = in.readSlice(compLen);
                RegistryFriendlyByteBuf subBuf = new RegistryFriendlyByteBuf(slice, in);
                val = decodeComponentValue777(subBuf, type);
                if (slice.readableBytes() > 0) {
                    throw new DecoderException(
                        "[Compat777] Delimited component " + type + " left " + slice.readableBytes() + " trailing bytes"
                    );
                }
            } else {
                val = decodeComponentValue777(in, type);
            }
            builder.set(type, val);
        }
        for (int i = 0; i < removedCount; i++) {
            DataComponentType<?> type = DataComponentType.STREAM_CODEC.decode(in);
            builder.remove(type);
        }
        return builder.build();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object decodeComponentValue777(final RegistryFriendlyByteBuf in, final DataComponentType type) {
        if (type == DataComponents.TOOLTIP_DISPLAY) {
            boolean hideTooltip = in.readBoolean();
            int len = in.readVarInt();
            SequencedSet<DataComponentType<?>> hidden = new ReferenceLinkedOpenHashSet<>(len);
            for (int i = 0; i < len; i++) {
                hidden.add(DataComponentType.STREAM_CODEC.decode(in));
            }
            return new TooltipDisplay(true, hideTooltip, hidden);
        }
        if (type == DataComponents.CONSUMABLE) {
            float seconds = in.readFloat();
            ItemUseAnimation anim = ItemUseAnimation.STREAM_CODEC.decode(in);
            Optional<Holder<SoundEvent>> sound = decodeMandatorySoundHolder777(in);
            boolean particles = in.readBoolean();
            List<ConsumeEffect> effects = ConsumeEffect.STREAM_CODEC.apply(ByteBufCodecs.list()).decode(in);
            return new Consumable(seconds, anim, sound, particles, effects);
        }
        if (type == DataComponents.EQUIPPABLE) {
            EquipmentSlot slot = EquipmentSlot.STREAM_CODEC.decode(in);
            Optional<Holder<SoundEvent>> equipSound = decodeMandatorySoundHolder777(in);
            Optional<ResourceKey<EquipmentAsset>> assetId = ResourceKey.streamCodec(EquipmentAssets.ROOT_ID).apply(ByteBufCodecs::optional).decode(in);
            Optional<Identifier> overlay = Identifier.STREAM_CODEC.apply(ByteBufCodecs::optional).decode(in);
            Optional<HolderSet<EntityType<?>>> allowed = ByteBufCodecs.holderSet(Registries.ENTITY_TYPE).apply(ByteBufCodecs::optional).decode(in);
            boolean dispensable = in.readBoolean();
            boolean swappable = in.readBoolean();
            boolean damageOnHurt = in.readBoolean();
            boolean equipOnInteract = in.readBoolean();
            boolean canBeSheared = in.readBoolean();
            Optional<Holder<SoundEvent>> shearSound = decodeMandatorySoundHolder777(in);
            return new Equippable(slot, equipSound, assetId, overlay, allowed, dispensable, swappable, damageOnHurt, equipOnInteract, canBeSheared, shearSound);
        }
        StreamCodec<? super RegistryFriendlyByteBuf, Object> codec = type.streamCodec();
        return codec.decode(in);
    }

    private static Optional<Holder<SoundEvent>> decodeMandatorySoundHolder777(final RegistryFriendlyByteBuf in) {
        int peekIndex = in.readerIndex();
        int raw = in.readVarInt();
        if (raw == Compat777Mappings.SOUND_INTENTIONALLY_EMPTY_777 + 1) {
            return Optional.empty();
        }
        in.readerIndex(peekIndex);
        return Optional.of(SoundEvent.STREAM_CODEC.decode(in));
    }

    private static boolean isZhTw(final String lang) {
        if (lang == null) {
            return false;
        }
        String l = lang.toLowerCase(java.util.Locale.ROOT);
        return l.startsWith("zh_tw") || l.startsWith("zh_hk") || l.startsWith("zh_mo");
    }

    private static boolean isZh(final String lang) {
        return lang != null && lang.toLowerCase(java.util.Locale.ROOT).startsWith("zh_");
    }
}
