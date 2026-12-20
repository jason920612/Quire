package dev.quire.network.compat777;

import java.util.Optional;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.component.TypedDataComponent;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentContents;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;

/**
 * Recursively sanitizes Minecraft {@link Component} trees for protocol 777 (26.3) clients.
 *
 * <p>Prevents client disconnects when vanilla commands (e.g. {@code /give}, {@code /summon},
 * death messages, advancements) embed 26.4-only items or entities inside {@link HoverEvent.ShowItem}
 * or {@link HoverEvent.ShowEntity} NBT payloads.
 */
public final class Compat777ComponentSanitizer {
    private Compat777ComponentSanitizer() {
    }

    public static Component sanitize(final Component input, final Compat777SessionState state) {
        if (input == null) {
            return null;
        }
        ComponentContents origContents = input.getContents();
        ComponentContents newContents = origContents;
        boolean changed = false;

        if (origContents instanceof TranslatableContents tc) {
            Object[] args = tc.getArgs();
            Object[] newArgs = null;
            for (int i = 0; i < args.length; i++) {
                if (args[i] instanceof Component argComp) {
                    Component fixedArg = sanitize(argComp, state);
                    if (fixedArg != argComp) {
                        if (newArgs == null) {
                            newArgs = args.clone();
                        }
                        newArgs[i] = fixedArg;
                    }
                }
            }
            if (newArgs != null) {
                newContents = new TranslatableContents(tc.getKey(), tc.getFallback(), newArgs);
                changed = true;
            }
        }

        Style origStyle = input.getStyle();
        Style newStyle = sanitizeStyle(origStyle, state);
        if (newStyle != origStyle) {
            changed = true;
        }

        var origSiblings = input.getSiblings();
        java.util.List<Component> newSiblings = null;
        for (int i = 0; i < origSiblings.size(); i++) {
            Component sib = origSiblings.get(i);
            Component fixedSib = sanitize(sib, state);
            if (fixedSib != sib) {
                if (newSiblings == null) {
                    newSiblings = new java.util.ArrayList<>(origSiblings);
                }
                newSiblings.set(i, fixedSib);
            }
        }
        if (newSiblings != null) {
            changed = true;
        }

        if (!changed) {
            return input;
        }

        MutableComponent copy = MutableComponent.create(newContents).withStyle(newStyle);
        java.util.List<Component> sibList = newSiblings != null ? newSiblings : origSiblings;
        for (Component sib : sibList) {
            copy.append(sib);
        }
        return copy;
    }

    private static Style sanitizeStyle(final Style style, final Compat777SessionState state) {
        if (style == null) {
            return null;
        }
        HoverEvent hover = style.getHoverEvent();
        if (hover == null) {
            return style;
        }
        HoverEvent fixed = sanitizeHoverEvent(hover, state);
        return fixed == hover ? style : style.withHoverEvent(fixed);
    }

    private static HoverEvent sanitizeHoverEvent(final HoverEvent hover, final Compat777SessionState state) {
        if (hover instanceof HoverEvent.ShowText showText) {
            Component fixed = sanitize(showText.value(), state);
            return fixed == showText.value() ? hover : new HoverEvent.ShowText(fixed);
        }
        if (hover instanceof HoverEvent.ShowItem showItem) {
            ItemStackTemplate orig = showItem.item();
            ItemStackTemplate projected = sanitizeItemStackTemplateForNbt(orig, state);
            return projected == orig ? hover : new HoverEvent.ShowItem(projected);
        }
        if (hover instanceof HoverEvent.ShowEntity showEntity) {
            HoverEvent.EntityTooltipInfo info = showEntity.entity();
            int typeId779 = BuiltInRegistries.ENTITY_TYPE.getId(info.type);
            EntityType<?> mappedType = info.type;
            if (typeId779 == Compat777Mappings.ENTITY_FROSTBITE_779) {
                mappedType = EntityTypes.ZOMBIE;
            } else if (typeId779 == Compat777Mappings.ENTITY_ICE_BALL_779) {
                mappedType = EntityTypes.SNOWBALL;
            }
            Optional<Component> mappedName = info.name.map(n -> sanitize(n, state));
            boolean nameChanged = info.name.isPresent() && mappedName.isPresent() && mappedName.get() != info.name.get();
            if (mappedType == info.type && !nameChanged) {
                return hover;
            }
            return new HoverEvent.ShowEntity(new HoverEvent.EntityTooltipInfo(mappedType, info.uuid, mappedName));
        }
        return hover;
    }

    /**
     * Projects an {@link ItemStackTemplate} into a 100% 26.3-NBT-decodable {@link ItemStackTemplate}
     * for {@link HoverEvent.ShowItem} (which serializes via Codec/NBT rather than StreamCodec).
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ItemStackTemplate sanitizeItemStackTemplateForNbt(
        final ItemStackTemplate orig,
        final Compat777SessionState state
    ) {
        int itemId779 = BuiltInRegistries.ITEM.getId(orig.item().value());
        Compat777Mappings.AddedItemInfo addedInfo = Compat777Mappings.addedItemInfo(itemId779);
        DataComponentPatch origPatch = orig.components();

        boolean needsPatchCleanup = addedInfo != null || hasNbtUnsafeComponent(origPatch);
        if (!needsPatchCleanup) {
            return orig;
        }

        ItemStack projectedStack = Compat777ItemProjector.projectItemStackFor777(orig.create(), state);
        DataComponentPatch projectedPatch = projectedStack.getComponentsPatch();

        // Strip components whose 26.4 NBT Codec differs from 26.3 NBT Codec (TooltipDisplay split_lines,
        // Consumable/Equippable optional sounds, dispense_behavior) so 26.3 client NBT decode never fails!
        DataComponentPatch.Builder clean = DataComponentPatch.builder();
        DataComponentPatch.SplitResult split = projectedPatch.split();
        for (TypedDataComponent<?> entry : split.added()) {
            DataComponentType type = entry.type();
            if (isNbtUnsafeFor777(type)) {
                continue;
            }
            clean.set(type, entry.value());
        }
        for (DataComponentType<?> rem : split.removed()) {
            if (isNbtUnsafeFor777(rem)) {
                continue;
            }
            clean.remove(rem);
        }

        Holder<Item> fallbackHolder = projectedStack.typeHolder();
        return new ItemStackTemplate(fallbackHolder, Math.max(1, projectedStack.getCount()), clean.build());
    }

    private static boolean hasNbtUnsafeComponent(final DataComponentPatch patch) {
        if (patch == null || patch.isEmpty()) {
            return false;
        }
        for (DataComponentType<?> t : patch.map.keySet()) {
            if (isNbtUnsafeFor777(t) || t == DataComponents.POTION_CONTENTS || t == DataComponents.ENTITY_DATA) {
                return true;
            }
        }
        return false;
    }

    private static boolean isNbtUnsafeFor777(final DataComponentType<?> type) {
        return type == DataComponents.DISPENSE_BEHAVIOR
            || type == DataComponents.TOOLTIP_DISPLAY
            || type == DataComponents.CONSUMABLE
            || type == DataComponents.EQUIPPABLE;
    }
}
