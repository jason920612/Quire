package dev.quire.network.compat777;

import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.IdMapProvider;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import org.jspecify.annotations.Nullable;

/**
 * Protocol 777 (Minecraft 26.3) {@link IdMapProvider} adapter.
 *
 * <p>Passed into {@code new RegistryFriendlyByteBuf(buf, registryAccess, compat777Ids)} on
 * protocol 777 connections ONLY, transparently translating built-in registry numeric IDs
 * between 26.4.1 (779) and 26.3 (777) at EVERY nesting depth across all Mojang
 * {@code StreamCodec<RegistryFriendlyByteBuf, ?>} encoders and decoders (Items, Blocks,
 * Entities, Menus, DataComponents, MobEffects, Potions, Particles, SoundEvents, Fluids)
 * with zero mutation of global {@code BuiltInRegistries} and zero overhead on 778/779!
 */
public final class Compat777IdMapProvider implements IdMapProvider {
    private static final Map<ResourceKey<? extends Registry<?>>, RegistryLut> REMAP_TABLES = new IdentityHashMap<>();

    static {
        REMAP_TABLES.put(Registries.BLOCK, new RegistryLut(
            Compat777Mappings.BLOCK_779_TO_777,
            Compat777Mappings.BLOCK_777_TO_779,
            0
        ));
        REMAP_TABLES.put(Registries.ITEM, new RegistryLut(
            Compat777Mappings.ITEM_779_TO_777,
            Compat777Mappings.ITEM_777_TO_779,
            0
        ));
        REMAP_TABLES.put(Registries.ENTITY_TYPE, new RegistryLut(
            Compat777Mappings.ENTITY_779_TO_777,
            Compat777Mappings.ENTITY_777_TO_779,
            Compat777Mappings.ENTITY_ZOMBIE_777
        ));
        REMAP_TABLES.put(Registries.MENU, new RegistryLut(
            Compat777Mappings.MENU_779_TO_777,
            Compat777Mappings.MENU_777_TO_779,
            Compat777Mappings.MENU_GENERIC_9X3_777
        ));
        REMAP_TABLES.put(Registries.DATA_COMPONENT_TYPE, new RegistryLut(
            Compat777Mappings.DATA_COMPONENT_779_TO_777,
            Compat777Mappings.DATA_COMPONENT_777_TO_779,
            -1
        ));
        REMAP_TABLES.put(Registries.MOB_EFFECT, new RegistryLut(
            Compat777Mappings.MOB_EFFECT_779_TO_777,
            Compat777Mappings.MOB_EFFECT_777_TO_779,
            -1
        ));
        REMAP_TABLES.put(Registries.POTION, new RegistryLut(
            Compat777Mappings.POTION_779_TO_777,
            Compat777Mappings.POTION_777_TO_779,
            0
        ));
        REMAP_TABLES.put(Registries.PARTICLE_TYPE, new RegistryLut(
            Compat777Mappings.PARTICLE_779_TO_777,
            Compat777Mappings.PARTICLE_777_TO_779,
            Compat777Mappings.PARTICLE_SNOWFLAKE_777
        ));
        REMAP_TABLES.put(Registries.SOUND_EVENT, new RegistryLut(
            Compat777Mappings.SOUND_779_TO_777,
            Compat777Mappings.SOUND_777_TO_779,
            Compat777Mappings.SOUND_INTENTIONALLY_EMPTY_777
        ));
        REMAP_TABLES.put(Registries.FLUID, new RegistryLut(
            Compat777Mappings.FLUID_779_TO_777,
            new int[] {0, 1, 1, 2, 2}, // empty->empty, flowing_water/water->water, flowing_lava/lava->lava
            0
        ));
    }

    private final IdMapProvider delegate;
    private final Map<ResourceKey<? extends Registry<?>>, IdMap<?>> valueCache = new IdentityHashMap<>();
    private final Map<ResourceKey<? extends Registry<?>>, IdMap<?>> holderCache = new IdentityHashMap<>();

    public Compat777IdMapProvider(final IdMapProvider delegate) {
        this.delegate = delegate;
    }

    private record RegistryLut(int[] to777, int[] to779, int fallback777) {
        int mapTo777(final int id779) {
            if (id779 < 0 || id779 >= this.to777.length) {
                return this.fallback777;
            }
            int mapped = this.to777[id779];
            return mapped >= 0 ? mapped : this.fallback777;
        }

        int mapTo779(final int id777) {
            if (id777 < 0 || id777 >= this.to779.length) {
                return -1;
            }
            return this.to779[id777];
        }
    }

    private static int[] invert(final int[] forward, final int size777) {
        int[] rev = new int[size777];
        java.util.Arrays.fill(rev, -1);
        for (int id779 = 0; id779 < forward.length; id779++) {
            int id777 = forward[id779];
            if (id777 >= 0 && id777 < size777 && rev[id777] == -1) {
                rev[id777] = id779;
            }
        }
        return rev;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> IdMap<T> idMapOrThrow(final ResourceKey<? extends Registry<T>> registryKey) {
        RegistryLut lut = REMAP_TABLES.get(registryKey);
        if (lut == null) {
            return this.delegate.idMapOrThrow(registryKey);
        }
        synchronized (this.valueCache) {
            IdMap<?> cached = this.valueCache.get(registryKey);
            if (cached != null) {
                return (IdMap<T>) cached;
            }
            IdMap<T> remapped = new RemappingIdMap<>(this.delegate.idMapOrThrow(registryKey), lut);
            this.valueCache.put(registryKey, remapped);
            return remapped;
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> IdMap<Holder<T>> idHolderMapOrThrow(final ResourceKey<? extends Registry<T>> registryKey) {
        RegistryLut lut = REMAP_TABLES.get(registryKey);
        if (lut == null) {
            return this.delegate.idHolderMapOrThrow(registryKey);
        }
        synchronized (this.holderCache) {
            IdMap<?> cached = this.holderCache.get(registryKey);
            if (cached != null) {
                return (IdMap<Holder<T>>) cached;
            }
            IdMap<Holder<T>> remapped = new RemappingIdMap<>(this.delegate.idHolderMapOrThrow(registryKey), lut);
            this.holderCache.put(registryKey, remapped);
            return remapped;
        }
    }

    private static final class RemappingIdMap<E> implements IdMap<E> {
        private final IdMap<E> delegate;
        private final RegistryLut lut;

        RemappingIdMap(final IdMap<E> delegate, final RegistryLut lut) {
            this.delegate = delegate;
            this.lut = lut;
        }

        @Override
        public int getId(final E value) {
            int id779 = this.delegate.getId(value);
            if (id779 == DEFAULT) {
                return DEFAULT;
            }
            return this.lut.mapTo777(id779);
        }

        @Override
        public @Nullable E byId(final int id777) {
            int id779 = this.lut.mapTo779(id777);
            if (id779 < 0) {
                return null;
            }
            return this.delegate.byId(id779);
        }

        @Override
        public int size() {
            return this.lut.to779.length;
        }

        @Override
        public Iterator<E> iterator() {
            return this.delegate.iterator();
        }
    }
}
