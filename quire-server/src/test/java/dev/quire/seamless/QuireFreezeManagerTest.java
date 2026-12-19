package dev.quire.seamless;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.bukkit.support.environment.Normal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Normal
public class QuireFreezeManagerTest {

    @BeforeAll
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @AfterEach
    public void cleanup() {
        QuireFreezeManager.clearReservedEntityIds();
    }

    @Test
    public void testSnapshotAtomicWriteReadAndFifoBlockEvents(@TempDir Path tempDir) throws Exception {
        UUID playerUuid = UUID.randomUUID();
        UUID minecartUuid = UUID.randomUUID();
        long[] chunks = new long[] {
            ChunkPos.pack(0, 0),
            ChunkPos.pack(1, 0),
            ChunkPos.pack(-3, 5)
        };
        List<QuireFreezeManager.SavedBlockEvent> events = List.of(
            new QuireFreezeManager.SavedBlockEvent(10, 64, -5, "minecraft:sticky_piston", 0, 2),
            new QuireFreezeManager.SavedBlockEvent(11, 64, -5, "minecraft:piston", 1, 3),
            new QuireFreezeManager.SavedBlockEvent(12, 65, -5, "minecraft:note_block", 0, 0)
        );
        List<QuireFreezeManager.SavedEntityId> entities = List.of(
            new QuireFreezeManager.SavedEntityId(playerUuid, 42),
            new QuireFreezeManager.SavedEntityId(minecartUuid, 137)
        );
        QuireFreezeManager.LevelSnapshot overworld = new QuireFreezeManager.LevelSnapshot(
            "minecraft:overworld",
            987654L,
            events,
            chunks,
            entities
        );
        QuireFreezeManager.FreezeSnapshot original = new QuireFreezeManager.FreezeSnapshot(
            QuireFreezeManager.SCHEMA_VERSION,
            1797660000000L,
            250,
            List.of(overworld)
        );

        Path snapshotFile = tempDir.resolve(QuireFreezeManager.SNAPSHOT_FILE_NAME);
        QuireFreezeManager.writeSnapshotAtomic(snapshotFile, original);
        assertTrue(Files.isRegularFile(snapshotFile));
        assertFalse(Files.exists(tempDir.resolve(QuireFreezeManager.SNAPSHOT_FILE_NAME + ".tmp")));

        Optional<QuireFreezeManager.FreezeSnapshot> readBackOpt = QuireFreezeManager.readSnapshot(snapshotFile);
        assertTrue(readBackOpt.isPresent());
        QuireFreezeManager.FreezeSnapshot readBack = readBackOpt.get();

        assertEquals(original.schemaVersion(), readBack.schemaVersion());
        assertEquals(original.savedAtEpochMs(), readBack.savedAtEpochMs());
        assertEquals(original.nextEntityId(), readBack.nextEntityId());
        assertEquals(1, readBack.levels().size());

        QuireFreezeManager.LevelSnapshot level = readBack.levels().get(0);
        assertEquals("minecraft:overworld", level.dimension());
        assertEquals(987654L, level.gameTime());
        assertEquals(events, level.blockEvents()); // exact FIFO order preserved
        assertArrayEquals(chunks, level.tickingChunks());
        assertEquals(entities, level.entityIds());
    }

    @Test
    public void testRejectsUnknownSchemaVersion() {
        CompoundTag bad = new CompoundTag();
        bad.putInt("schemaVersion", 999);
        assertTrue(QuireFreezeManager.FreezeSnapshot.fromNbt(bad).isEmpty());
    }

    @Test
    public void testReservedEntityIdsConsumeOnceAndRespectTtl() {
        UUID u1 = UUID.randomUUID();
        UUID u2 = UUID.randomUUID();
        QuireFreezeManager.registerReservedEntityIds(Map.of(u1, 501, u2, 502), 60_000L);

        assertEquals(501, QuireFreezeManager.consumeReservedEntityId(u1));
        assertEquals(-1, QuireFreezeManager.consumeReservedEntityId(u1), "Reservation must be consumed once");
        assertEquals(502, QuireFreezeManager.consumeReservedEntityId(u2));
        assertEquals(-1, QuireFreezeManager.consumeReservedEntityId(UUID.randomUUID()));

        // Expired TTL clears reservations
        QuireFreezeManager.registerReservedEntityIds(Map.of(u1, 600), 0L);
        try {
            Thread.sleep(5L);
        } catch (InterruptedException ignored) {
        }
        assertEquals(-1, QuireFreezeManager.consumeReservedEntityId(u1));
    }

    @Test
    public void testEntityCounterAdvancesMonotonically() {
        int before = ServerLevel.quireGetEntityCounter();
        int target = before + 500;
        ServerLevel.quireAdvanceEntityCounter(target);
        assertTrue(ServerLevel.quireGetEntityCounter() >= target);
        // Never regresses backward
        ServerLevel.quireAdvanceEntityCounter(1);
        assertTrue(ServerLevel.quireGetEntityCounter() >= target);
    }
}
