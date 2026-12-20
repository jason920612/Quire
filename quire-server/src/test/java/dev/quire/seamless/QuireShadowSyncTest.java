package dev.quire.seamless;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;
import org.bukkit.support.environment.Normal;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Normal
public class QuireShadowSyncTest {

    @BeforeAll
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static QuireShadowSync.TickDeltaFrame buildHeavyRedstoneFrame(final byte frameType, final long tick) {
        List<QuireShadowSync.BlockDelta> blocks = new ArrayList<>(500);
        BlockState[] states = new BlockState[] {
            Blocks.SLIME_BLOCK.defaultBlockState(),
            Blocks.STICKY_PISTON.defaultBlockState(),
            Blocks.OBSERVER.defaultBlockState(),
            Blocks.REDSTONE_WIRE.defaultBlockState(),
            Blocks.REPEATER.defaultBlockState()
        };
        for (int i = 0; i < 500; i++) {
            blocks.add(QuireShadowSync.BlockDelta.from(
                (byte) 0, new BlockPos(i, 64, (int) (tick % 16)), states[i % states.length]
            ));
        }

        List<QuireShadowSync.BlockEventDelta> events = new ArrayList<>(50);
        for (int i = 0; i < 50; i++) {
            events.add(QuireShadowSync.BlockEventDelta.from(
                (byte) 0, new BlockEventData(new BlockPos(10 + i, 64, 0), Blocks.STICKY_PISTON, i & 1, 2)
            ));
        }

        List<QuireShadowSync.ScheduledTickDelta> sched = new ArrayList<>(200);
        for (int i = 0; i < 200; i++) {
            sched.add(QuireShadowSync.ScheduledTickDelta.fromBlockTick(
                (byte) 0,
                new ScheduledTick<>(Blocks.REPEATER, new BlockPos(i, 65, 3), tick + 2, TickPriority.HIGH, 1000L + i)
            ));
        }

        List<QuireShadowSync.BlockEntityDelta> bes = new ArrayList<>(20);
        byte[] samplePistonNbt = "{\"id\":\"minecraft:piston\",\"progress\":0.5,\"extending\":1}".getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < 20; i++) {
            bes.add(new QuireShadowSync.BlockEntityDelta((byte) 0, 10 + i, 64, 1, samplePistonNbt));
        }

        List<QuireShadowSync.EntityKinematicDelta> ents = new ArrayList<>(100);
        for (int i = 0; i < 100; i++) {
            ents.add(new QuireShadowSync.EntityKinematicDelta(
                (byte) 0,
                new UUID(1000L + i, 2000L + i),
                500 + i,
                123.456 + i,
                80.25,
                -42.75,
                1.45,
                -0.08,
                0.92,
                135.5f,
                -12.25f,
                false,
                3.5
            ));
        }

        return new QuireShadowSync.TickDeltaFrame(
            frameType,
            tick,
            100_000L + tick,
            System.nanoTime(),
            9000 + (int) tick,
            blocks,
            events,
            sched,
            bes,
            ents
        );
    }

    @Test
    public void testShmSub20MsCutoverWithHeavyRedstoneAndHighSpeedEntities() throws Exception {
        Path shmDir = Files.isDirectory(Path.of("/dev/shm")) ? Path.of("/dev/shm") : Files.createTempDirectory("quire-shm");
        Path shmFile = shmDir.resolve("quire-shadow-test-" + UUID.randomUUID() + ".bin");
        int slotBytes = 512 * 1024; // 512 KiB per slot

        try (QuireShadowSync.ShmRingChannel primary = QuireShadowSync.ShmRingChannel.createPrimary(shmFile, slotBytes);
             QuireShadowSync.ShmRingChannel shadow = QuireShadowSync.ShmRingChannel.attachShadow(shmFile, slotBytes)) {

            AtomicReference<QuireShadowSync.TickDeltaFrame> commitReceived = new AtomicReference<>();
            AtomicReference<Throwable> shadowErr = new AtomicReference<>();
            CountDownLatch commitDone = new CountDownLatch(1);

            Thread shadowPoller = Thread.ofPlatform().name("shadow-poller").start(() -> {
                long lastSeq = 0L;
                try {
                    while (true) {
                        var polled = shadow.pollNext(lastSeq);
                        if (polled.isEmpty()) {
                            Thread.onSpinWait();
                            continue;
                        }
                        QuireShadowSync.ReceivedFrame rf = polled.get();
                        lastSeq = rf.sequence();
                        shadow.acknowledgeShadow(lastSeq);
                        if (rf.frame().frameType() == QuireShadowSync.FRAME_CUTOVER_COMMIT) {
                            commitReceived.set(rf.frame());
                            commitDone.countDown();
                            return;
                        }
                    }
                } catch (Throwable t) {
                    shadowErr.set(t);
                    commitDone.countDown();
                }
            });

            // Stream 9 warm-up ticks (T=1..9), verifying each delta is acknowledged
            for (long tick = 1; tick <= 9; tick++) {
                long seq = primary.publish(buildHeavyRedstoneFrame(QuireShadowSync.FRAME_DELTA, tick));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (primary.getShadowAckSeq() < seq && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
                assertEquals(seq, primary.getShadowAckSeq());
            }

            // Measure exact T=10 CUTOVER_COMMIT round-trip (Primary encode+SHM publish -> Shadow detect+CRC32+decode+Ack)
            QuireShadowSync.TickDeltaFrame commitFrame = buildHeavyRedstoneFrame(QuireShadowSync.FRAME_CUTOVER_COMMIT, 10L);
            long t0 = System.nanoTime();
            long commitSeq = primary.publish(commitFrame);
            assertTrue(commitDone.await(2, TimeUnit.SECONDS), "Shadow must consume CUTOVER_COMMIT");
            while (primary.getShadowAckSeq() < commitSeq) {
                Thread.onSpinWait();
            }
            double cutoverRttMs = (System.nanoTime() - t0) / 1_000_000.0;
            shadowPoller.join(2000);

            if (shadowErr.get() != null) {
                throw new AssertionError("Shadow poller failed", shadowErr.get());
            }
            assertEquals(commitSeq, primary.getCutoverCommitSeq());

            QuireShadowSync.TickDeltaFrame received = commitReceived.get();
            assertEquals(500, received.blockDeltas().size());
            assertEquals(50, received.blockEvents().size());
            assertEquals(200, received.scheduledTicks().size());
            assertEquals(20, received.blockEntities().size());
            assertEquals(100, received.entities().size());

            // Verify real Minecraft BlockState, BlockEventData, ScheduledTick fidelity
            assertEquals(Blocks.SLIME_BLOCK.defaultBlockState(), received.blockDeltas().get(0).resolveState());
            assertEquals(Blocks.STICKY_PISTON, received.blockEvents().get(0).toBlockEventData().block());
            ScheduledTick<Block> restoredTick = received.scheduledTicks().get(0).toBlockScheduledTick();
            assertEquals(Blocks.REPEATER, restoredTick.type());
            assertEquals(TickPriority.HIGH, restoredTick.priority());
            assertEquals(1000L, restoredTick.subTickOrder());
            assertArrayEquals(commitFrame.blockEntities().get(0).nbtBytes(), received.blockEntities().get(0).nbtBytes());
            assertEquals(1.45, received.entities().get(0).vx(), 1e-9);

            System.out.printf(
                "[BENCHMARK] QuireShadowSync /dev/shm CUTOVER_COMMIT (500 blocks + 50 piston events + 200 scheduled ticks + 20 BEs + 100 entities): %.3f ms%n",
                cutoverRttMs
            );
            assertTrue(cutoverRttMs < 20.0, "Expected SHM cutover RTT < 20ms (well under 50ms tick budget), got " + cutoverRttMs + "ms");
        } finally {
            Files.deleteIfExists(shmFile);
        }
    }

    @Test
    public void testDetectsCorruptedCrc32Payload() throws Exception {
        Path tmp = Files.createTempFile("quire-shm-crc-", ".bin");
        int slotBytes = 64 * 1024;
        try (QuireShadowSync.ShmRingChannel primary = QuireShadowSync.ShmRingChannel.createPrimary(tmp, slotBytes);
             QuireShadowSync.ShmRingChannel shadow = QuireShadowSync.ShmRingChannel.attachShadow(tmp, slotBytes)) {
            long seq = primary.publish(new QuireShadowSync.TickDeltaFrame(
                QuireShadowSync.FRAME_DELTA, 1L, 1L, System.nanoTime(), 10,
                List.of(), List.of(), List.of(), List.of(), List.of()
            ));
            primary.corruptPayloadByteForTest(seq);
            assertThrows(IOException.class, () -> shadow.pollNext(0L));
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Test
    public void testPhaseDPlayerNbtAndFluidScheduledTickRoundTrip() throws Exception {
        Path tmp = Files.createTempFile("quire-shm-phased-", ".bin");
        int slotBytes = 128 * 1024;
        UUID playerUuid = UUID.nameUUIDFromBytes("OfflinePlayer:ShadowRunner".getBytes(StandardCharsets.UTF_8));
        byte[] samplePlayerNbt = new byte[] { 10, 0, 0, 3, 0, 7, 'X', 'p', 'L', 'e', 'v', 'e', 'l', 0, 0, 0, 30, 0 };
        try (QuireShadowSync.ShmRingChannel primary = QuireShadowSync.ShmRingChannel.createPrimary(tmp, slotBytes);
             QuireShadowSync.ShmRingChannel shadow = QuireShadowSync.ShmRingChannel.attachShadow(tmp, slotBytes)) {
            QuireShadowSync.ScheduledTickDelta fluidTick = QuireShadowSync.ScheduledTickDelta.fromFluidTick(
                (byte) 0,
                new ScheduledTick<>(net.minecraft.world.level.material.Fluids.WATER, new BlockPos(4, 64, 5), 42L, TickPriority.NORMAL, 77L)
            );
            QuireShadowSync.PlayerStateDelta playerDelta = new QuireShadowSync.PlayerStateDelta(
                (byte) 0,
                playerUuid,
                1,
                (byte) 0,
                samplePlayerNbt
            );
            long seq = primary.publish(new QuireShadowSync.TickDeltaFrame(
                QuireShadowSync.FRAME_CUTOVER_COMMIT,
                100L,
                2000L,
                System.nanoTime(),
                1024,
                List.of(),
                List.of(),
                List.of(fluidTick),
                List.of(),
                List.of(),
                List.of(playerDelta)
            ));
            var polled = shadow.pollNext(0L);
            assertTrue(polled.isPresent());
            assertEquals(seq, polled.get().sequence());
            QuireShadowSync.TickDeltaFrame frame = polled.get().frame();
            assertEquals(1, frame.scheduledTicks().size());
            assertTrue(frame.scheduledTicks().get(0).fluid());
            assertEquals(net.minecraft.world.level.material.Fluids.WATER, frame.scheduledTicks().get(0).toFluidScheduledTick().type());
            assertEquals(1, frame.players().size());
            assertEquals(playerUuid, frame.players().get(0).uuid());
            assertEquals(1, frame.players().get(0).entityId());
            assertEquals(0, frame.players().get(0).gameModeId());
            assertArrayEquals(samplePlayerNbt, frame.players().get(0).nbtBytes());
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Test
    public void testDynamicSoftMaxHeapResizeSafeHandling() {
        assertEquals(false, QuireShadowRuntime.trySetSoftMaxHeapSize(0L));
        assertEquals(false, QuireShadowRuntime.trySetSoftMaxHeapSize(-1L));
        // Updating SoftMaxHeapSize to current maxMemory is valid on JDK 25 HotSpot (G1GC & ZGC)
        long currentMax = Runtime.getRuntime().maxMemory();
        assertTrue(QuireShadowRuntime.trySetSoftMaxHeapSize(currentMax), "Expected HotSpotDiagnosticMXBean SoftMaxHeapSize resize to succeed on JDK 25");
    }
}
