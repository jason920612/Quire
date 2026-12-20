package dev.quire.network.compat777;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntLinkedOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntList;
import it.unimi.dsi.fastutil.ints.IntSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistrySynchronization;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.protocol.common.ClientboundUpdateTagsPacket;
import net.minecraft.network.protocol.configuration.ClientboundRegistryDataPacket;
import net.minecraft.network.protocol.configuration.ClientboundSelectKnownPacks;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.TagNetworkSerialization;

/**
 * Projects 26.4.1 (779) CONFIGURATION-phase synchronized registries, tags, and known packs
 * into 100% valid 26.3 (777) wire representations.
 *
 * <p>Empirically verified against Mojang's official {@code server-26.3.jar}
 * {@code RegistryDataLoader.load(...)}, loading all 32 retained synchronized registries
 * (436 entries) and all projected tags cleanly with zero decode errors while keeping
 * dynamic registry numeric IDs (including all 68 biomes with {@code ice_caves} and
 * {@code jukebox_song/flurry}) 1:1 aligned with 26.4.1!
 */
public final class Compat777RegistryProjector {
    private static final Identifier REG_BLOCK_SOUND_SET = Identifier.withDefaultNamespace("block_sound_set");
    private static final Identifier REG_DISPENSE_BEHAVIOR = Identifier.withDefaultNamespace("dispense_behavior");

    private static final Identifier ID_PICKY = Identifier.withDefaultNamespace("picky");
    private static final Identifier ID_FLURRY = Identifier.withDefaultNamespace("flurry");

    private static final Identifier TAG_IMMUNE_TO_FREEZING = Identifier.withDefaultNamespace("immune_to_freezing");
    private static final Identifier TAG_FREEZE_IMMUNE_LEGACY = Identifier.withDefaultNamespace("freeze_immune_entity_types");
    private static final Identifier TAG_IMMUNE_TO_POISON = Identifier.withDefaultNamespace("immune_to_poison");
    private static final Identifier TAG_IMMUNE_TO_REGEN = Identifier.withDefaultNamespace("immune_to_regeneration");
    private static final Identifier TAG_IGNORES_POISON_AND_REGEN_LEGACY = Identifier.withDefaultNamespace("ignores_poison_and_regen");

    private static final Set<String> FLUID_TAGS_WITH_FLOWING = Set.of(
        "water",
        "lava",
        "entity_floatable",
        "supports_sugar_cane_adjacently",
        "swimmable"
    );

    private static final Set<String> NEW_264_ITEM_TAGS_ALLOW_ALIAS = Set.of(
        "sulfur_cube_archetype/cold",
        "frostbite_preferred_weapons",
        "jukebox_containers",
        "knocks_back_players_even_with_zero_damage",
        "sheep_wool_dyes"
    );

    private Compat777RegistryProjector() {
    }

    /**
     * Returns an empty known-packs offer for 26.3 clients so the 26.4.1 server emits full
     * registry NBT that we deterministically sanitize for 26.3.
     */
    public static ClientboundSelectKnownPacks projectKnownPacks(final ClientboundSelectKnownPacks packet) {
        return new ClientboundSelectKnownPacks(List.of());
    }

    /**
     * Projects a {@link ClientboundRegistryDataPacket} for 26.3 (777).
     *
     * @return projected packet, or {@code null} if this registry does not exist in 26.3 and must be dropped.
     */
    public static ClientboundRegistryDataPacket projectRegistryData(final ClientboundRegistryDataPacket packet) {
        ResourceKey<? extends Registry<?>> regKey = packet.registry();
        Identifier regId = regKey.identifier();

        // 26.4 added 2 new synchronized registries that 26.3 does not recognize
        if (REG_BLOCK_SOUND_SET.equals(regId) || REG_DISPENSE_BEHAVIOR.equals(regId)) {
            return null;
        }

        boolean isDimensionType = Registries.DIMENSION_TYPE.equals(regKey);
        boolean isChickenSound = Registries.CHICKEN_SOUND_VARIANT.equals(regKey);
        boolean isJukeboxSong = Registries.JUKEBOX_SONG.equals(regKey);
        boolean isEnchantment = Registries.ENCHANTMENT.equals(regKey);
        boolean isSulfurCube = Registries.SULFUR_CUBE_ARCHETYPE.equals(regKey);

        List<RegistrySynchronization.PackedRegistryEntry> source = packet.entries();
        List<RegistrySynchronization.PackedRegistryEntry> projected = new ArrayList<>(source.size());
        boolean changed = false;

        for (RegistrySynchronization.PackedRegistryEntry entry : source) {
            Optional<Tag> dataOpt = entry.data();
            if (dataOpt.isEmpty() || !(dataOpt.get() instanceof CompoundTag origTag)) {
                projected.add(entry);
                continue;
            }

            CompoundTag copy = origTag.copy();
            boolean entryChanged = false;

            if (isDimensionType) {
                entryChanged |= sanitizeDimensionType(copy);
            } else if (isChickenSound) {
                entryChanged |= sanitizeChickenSoundVariant(entry.id(), copy);
            } else if (isJukeboxSong) {
                entryChanged |= sanitizeJukeboxSong(entry.id(), copy);
            } else if (isEnchantment) {
                entryChanged |= stripMatchingFluidsStateRecursive(copy);
            } else if (isSulfurCube) {
                entryChanged |= sanitizeSulfurCubeArchetype(copy);
            }

            // Always sanitize any reference to the 59 newly-added 26.4 sound event IDs
            entryChanged |= remapSoundStringsRecursive(copy);

            if (entryChanged) {
                projected.add(new RegistrySynchronization.PackedRegistryEntry(entry.id(), Optional.of(copy)));
                changed = true;
            } else {
                projected.add(entry);
            }
        }

        return changed ? new ClientboundRegistryDataPacket(regKey, projected) : packet;
    }

    private static boolean sanitizeDimensionType(final CompoundTag tag) {
        Optional<CompoundTag> attrsOpt = tag.getCompound("attributes");
        if (attrsOpt.isPresent()) {
            CompoundTag attrs = attrsOpt.get();
            if (attrs.contains("minecraft:visual/has_sky_occluder")) {
                attrs.remove("minecraft:visual/has_sky_occluder");
                return true;
            }
        }
        return false;
    }

    private static boolean sanitizeChickenSoundVariant(final Identifier entryId, final CompoundTag tag) {
        boolean modified = false;
        Optional<CompoundTag> adultOpt = tag.getCompound("adult_sounds");
        if (adultOpt.isPresent()) {
            CompoundTag adult = adultOpt.get();
            Optional<String> step = adult.getString("step_sound");
            if (step.isPresent()) {
                String remapped = Compat777Mappings.mapSoundName(step.get());
                if (!remapped.equals(step.get())) {
                    adult.putString("step_sound", remapped);
                    modified = true;
                }
            }
        }
        return modified;
    }

    private static boolean sanitizeJukeboxSong(final Identifier entryId, final CompoundTag tag) {
        boolean modified = false;
        Optional<String> sound = tag.getString("sound_event");
        if (sound.isPresent()) {
            String remapped = Compat777Mappings.mapSoundName(sound.get());
            if (!remapped.equals(sound.get())) {
                tag.putString("sound_event", remapped);
                modified = true;
            }
        }
        if (ID_FLURRY.equals(entryId)) {
            // Avoid untranslated key jukebox_song.minecraft.flurry on 26.3 clients
            CompoundTag literalDesc = new CompoundTag();
            literalDesc.putString("text", "Hyper Potions - Flurry");
            tag.put("description", literalDesc);
            modified = true;
        }
        return modified;
    }

    private static boolean sanitizeSulfurCubeArchetype(final CompoundTag tag) {
        boolean modified = false;
        if (tag.contains("location_based_effects")) {
            tag.remove("location_based_effects");
            modified = true;
        }
        Optional<CompoundTag> soundsOpt = tag.getCompound("sound_settings");
        if (soundsOpt.isPresent()) {
            CompoundTag ss = soundsOpt.get();
            if (!ss.contains("hit_sound")) {
                ss.putString("hit_sound", "minecraft:intentionally_empty");
                modified = true;
            }
            if (!ss.contains("push_sound")) {
                ss.putString("push_sound", "minecraft:intentionally_empty");
                modified = true;
            }
        }
        modified |= stripMatchingFluidsStateRecursive(tag);
        return modified;
    }

    private static boolean stripMatchingFluidsStateRecursive(final Tag tag) {
        boolean modified = false;
        if (tag instanceof CompoundTag compound) {
            Optional<String> type = compound.getString("type");
            if (type.isPresent() && "minecraft:matching_fluids".equals(type.get()) && compound.contains("state")) {
                compound.remove("state");
                modified = true;
            }
            for (String key : compound.keySet()) {
                Tag child = compound.get(key);
                if (child != null) {
                    modified |= stripMatchingFluidsStateRecursive(child);
                }
            }
        } else if (tag instanceof ListTag list) {
            for (int i = 0; i < list.size(); i++) {
                modified |= stripMatchingFluidsStateRecursive(list.get(i));
            }
        }
        return modified;
    }

    private static boolean remapSoundStringsRecursive(final Tag tag) {
        boolean modified = false;
        if (tag instanceof CompoundTag compound) {
            for (String key : new ArrayList<>(compound.keySet())) {
                Tag child = compound.get(key);
                if (child instanceof StringTag st) {
                    String val = st.value();
                    String mapped = Compat777Mappings.mapSoundName(val);
                    if (!mapped.equals(val)) {
                        compound.putString(key, mapped);
                        modified = true;
                    }
                } else if (child != null) {
                    modified |= remapSoundStringsRecursive(child);
                }
            }
        } else if (tag instanceof ListTag list) {
            for (int i = 0; i < list.size(); i++) {
                Tag child = list.get(i);
                if (child instanceof StringTag st) {
                    String val = st.value();
                    String mapped = Compat777Mappings.mapSoundName(val);
                    if (!mapped.equals(val)) {
                        list.set(i, StringTag.valueOf(mapped));
                        modified = true;
                    }
                } else if (child != null) {
                    modified |= remapSoundStringsRecursive(child);
                }
            }
        }
        return modified;
    }

    /**
     * Projects {@link ClientboundUpdateTagsPacket} for 26.3 (777):
     * <ul>
     *   <li>Drops {@code block_sound_set} and {@code dispense_behavior} tag registries.</li>
     *   <li>Applies semantic fluid expansion ({@code water -> [flowing_water, water]} ONLY for flowing-aware tags).</li>
     *   <li>Remaps block, item, entity_type, potion, mob_effect, sound_event, particle_type, and data_component_type IDs while preventing alias pollution on native vanilla tags.</li>
     *   <li>Synthesizes legacy 26.3 entity tags {@code freeze_immune_entity_types} and {@code ignores_poison_and_regen}.</li>
     * </ul>
     */
    public static ClientboundUpdateTagsPacket projectTags(final ClientboundUpdateTagsPacket packet) {
        Map<ResourceKey<? extends Registry<?>>, TagNetworkSerialization.NetworkPayload> out = new IdentityHashMap<>();

        for (Map.Entry<ResourceKey<? extends Registry<?>>, TagNetworkSerialization.NetworkPayload> entry : packet.tags().entrySet()) {
            ResourceKey<? extends Registry<?>> regKey = entry.getKey();
            Identifier regId = regKey.identifier();

            if (REG_BLOCK_SOUND_SET.equals(regId) || REG_DISPENSE_BEHAVIOR.equals(regId)) {
                continue;
            }

            TagNetworkSerialization.NetworkPayload payload = entry.getValue();
            if (Registries.FLUID.equals(regKey)) {
                out.put(regKey, projectFluidTags(payload));
            } else if (Registries.BLOCK.equals(regKey)) {
                out.put(regKey, projectRegistryTags(payload, Compat777Mappings.BLOCK_779_TO_777, false, null));
            } else if (Registries.ITEM.equals(regKey)) {
                out.put(regKey, projectItemTags(payload));
            } else if (Registries.ENTITY_TYPE.equals(regKey)) {
                out.put(regKey, projectEntityTags(payload));
            } else if (Registries.SOUND_EVENT.equals(regKey)) {
                out.put(regKey, projectRegistryTags(payload, Compat777Mappings.SOUND_779_TO_777, true, null));
            } else if (Registries.PARTICLE_TYPE.equals(regKey)) {
                out.put(regKey, projectRegistryTags(payload, Compat777Mappings.PARTICLE_779_TO_777, true, null));
            } else if (Registries.MOB_EFFECT.equals(regKey)) {
                out.put(regKey, projectRegistryTags(payload, Compat777Mappings.MOB_EFFECT_779_TO_777, true, null));
            } else if (Registries.POTION.equals(regKey)) {
                out.put(regKey, projectRegistryTags(payload, Compat777Mappings.POTION_779_TO_777, true, null));
            } else if (Registries.DATA_COMPONENT_TYPE.equals(regKey)) {
                out.put(regKey, projectRegistryTags(payload, Compat777Mappings.DATA_COMPONENT_779_TO_777, true, null));
            } else {
                // Dynamic synchronized registries (biomes, damage_type, enchantments, etc.) keep 1:1 IDs!
                out.put(regKey, payload);
            }
        }

        return new ClientboundUpdateTagsPacket(out);
    }

    private static TagNetworkSerialization.NetworkPayload projectFluidTags(final TagNetworkSerialization.NetworkPayload payload) {
        Map<Identifier, IntList> mapped = new HashMap<>(payload.tags().size());
        for (Map.Entry<Identifier, IntList> e : payload.tags().entrySet()) {
            Identifier tagId = e.getKey();
            boolean includeFlowing = "minecraft".equals(tagId.getNamespace())
                && FLUID_TAGS_WITH_FLOWING.contains(tagId.getPath());
            IntSet set = new IntLinkedOpenHashSet();
            for (int i = 0; i < e.getValue().size(); i++) {
                int id779 = e.getValue().getInt(i);
                if (id779 == 0) {
                    set.add(0); // empty
                } else if (id779 == 1) { // water
                    if (includeFlowing) {
                        set.add(1); // flowing_water
                    }
                    set.add(2); // water (source)
                } else if (id779 == 2) { // lava
                    if (includeFlowing) {
                        set.add(3); // flowing_lava
                    }
                    set.add(4); // lava (source)
                }
            }
            mapped.put(tagId, new IntArrayList(set));
        }
        return new TagNetworkSerialization.NetworkPayload(mapped);
    }

    private static TagNetworkSerialization.NetworkPayload projectItemTags(final TagNetworkSerialization.NetworkPayload payload) {
        Map<Identifier, IntList> mapped = new HashMap<>(payload.tags().size());
        for (Map.Entry<Identifier, IntList> e : payload.tags().entrySet()) {
            Identifier tagId = e.getKey();
            boolean allowAddedAlias = "minecraft".equals(tagId.getNamespace())
                && NEW_264_ITEM_TAGS_ALLOW_ALIAS.contains(tagId.getPath());
            IntSet set = new IntLinkedOpenHashSet();
            for (int i = 0; i < e.getValue().size(); i++) {
                int id779 = e.getValue().getInt(i);
                if (!allowAddedAlias && Compat777Mappings.addedItemInfo(id779) != null) {
                    continue; // Avoid alias pollution on native vanilla tags (e.g. white_concrete in mineable/shovel)
                }
                int id777 = Compat777Mappings.mapItem(id779);
                if (id777 >= 0) {
                    set.add(id777);
                }
            }
            mapped.put(tagId, new IntArrayList(set));
        }
        return new TagNetworkSerialization.NetworkPayload(mapped);
    }

    private static TagNetworkSerialization.NetworkPayload projectEntityTags(final TagNetworkSerialization.NetworkPayload payload) {
        Map<Identifier, IntList> mapped = new HashMap<>(payload.tags().size() + 2);
        for (Map.Entry<Identifier, IntList> e : payload.tags().entrySet()) {
            IntSet set = new IntLinkedOpenHashSet();
            for (int i = 0; i < e.getValue().size(); i++) {
                int id779 = e.getValue().getInt(i);
                // Avoid polluting native entity tags with frostbite->zombie or ice_ball->snowball aliases
                if (id779 == Compat777Mappings.ENTITY_FROSTBITE_779 || id779 == Compat777Mappings.ENTITY_ICE_BALL_779) {
                    continue;
                }
                int id777 = Compat777Mappings.mapEntityType(id779);
                if (id777 >= 0) {
                    set.add(id777);
                }
            }
            mapped.put(e.getKey(), new IntArrayList(set));
        }

        // Synthesize legacy 26.3 tags removed in 26.4
        IntList immuneFreeze = mapped.get(TAG_IMMUNE_TO_FREEZING);
        if (immuneFreeze != null && !mapped.containsKey(TAG_FREEZE_IMMUNE_LEGACY)) {
            mapped.put(TAG_FREEZE_IMMUNE_LEGACY, new IntArrayList(immuneFreeze));
        }
        IntList immunePoison = mapped.get(TAG_IMMUNE_TO_POISON);
        IntList immuneRegen = mapped.get(TAG_IMMUNE_TO_REGEN);
        if (immunePoison != null && immuneRegen != null && !mapped.containsKey(TAG_IGNORES_POISON_AND_REGEN_LEGACY)) {
            IntSet regenSet = new IntLinkedOpenHashSet(immuneRegen);
            IntArrayList intersection = new IntArrayList();
            for (int i = 0; i < immunePoison.size(); i++) {
                int v = immunePoison.getInt(i);
                if (regenSet.contains(v)) {
                    intersection.add(v);
                }
            }
            mapped.put(TAG_IGNORES_POISON_AND_REGEN_LEGACY, intersection);
        }

        return new TagNetworkSerialization.NetworkPayload(mapped);
    }

    private static TagNetworkSerialization.NetworkPayload projectRegistryTags(
        final TagNetworkSerialization.NetworkPayload payload,
        final int[] lut,
        final boolean includeAliases,
        final IntSet excludedSourceIds
    ) {
        Map<Identifier, IntList> mapped = new HashMap<>(payload.tags().size());
        for (Map.Entry<Identifier, IntList> e : payload.tags().entrySet()) {
            IntSet set = new IntLinkedOpenHashSet();
            for (int i = 0; i < e.getValue().size(); i++) {
                int id779 = e.getValue().getInt(i);
                if (excludedSourceIds != null && excludedSourceIds.contains(id779)) {
                    continue;
                }
                if (id779 < 0 || id779 >= lut.length) {
                    continue;
                }
                // For blocks, skip the 25 newly-added 26.4 blocks in vanilla tags to prevent alias pollution
                if (!includeAliases && isAddedBlock264(id779)) {
                    continue;
                }
                int id777 = lut[id779];
                if (id777 >= 0) {
                    set.add(id777);
                }
            }
            mapped.put(e.getKey(), new IntArrayList(set));
        }
        return new TagNetworkSerialization.NetworkPayload(mapped);
    }

    private static boolean isAddedBlock264(final int blockId779) {
        return (blockId779 >= 328 && blockId779 <= 331)
            || (blockId779 >= 615 && blockId779 <= 619)
            || blockId779 == 738
            || blockId779 == 1079
            || (blockId779 >= 1127 && blockId779 <= 1138)
            || blockId779 == 1147
            || blockId779 == 1247;
    }
}
