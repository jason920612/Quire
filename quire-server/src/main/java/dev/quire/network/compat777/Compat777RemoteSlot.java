package dev.quire.network.compat777;

import net.minecraft.network.HashedPatchMap;
import net.minecraft.world.inventory.RemoteSlot;
import net.minecraft.world.item.ItemStack;

/**
 * Protocol 777 (Minecraft 26.3) {@link RemoteSlot} that compares incoming {@code HashedStack}
 * click confirmations against the 777-projected view of each server-side {@link ItemStack}
 * without mutating the canonical 26.4.1 inventory stack.
 *
 * <p>Prevents unnecessary Survival-mode inventory resync flicker when 26.3 players move or
 * click any of the 28 new 26.4 items or Freezing potions.
 */
public final class Compat777RemoteSlot extends RemoteSlot.Synchronized {
    private final Compat777SessionState state;

    public Compat777RemoteSlot(final HashedPatchMap.HashGenerator hasher, final Compat777SessionState state) {
        super(hasher);
        this.state = state;
    }

    @Override
    public void force(final ItemStack outgoing) {
        super.force(Compat777ItemProjector.projectItemStackFor777(outgoing, this.state));
    }

    @Override
    public boolean matches(final ItemStack local) {
        return super.matches(Compat777ItemProjector.projectItemStackFor777(local, this.state));
    }
}
