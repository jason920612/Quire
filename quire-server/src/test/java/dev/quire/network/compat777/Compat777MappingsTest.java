package dev.quire.network.compat777;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

@Tag("Normal")
public class Compat777MappingsTest {

    @Test
    void blockStateLutCoversAll37840StatesWithin777Bounds() {
        assertEquals(37_840, Compat777Mappings.TOTAL_BLOCK_STATES_779);
        assertEquals(35_723, Compat777Mappings.TOTAL_BLOCK_STATES_777);
        assertEquals(37_840, Compat777Mappings.BLOCK_STATE_779_TO_777.length);

        for (int s = 0; s < Compat777Mappings.TOTAL_BLOCK_STATES_779; s++) {
            int mapped = Compat777Mappings.mapBlockState(s);
            assertTrue(mapped >= 0 && mapped < Compat777Mappings.TOTAL_BLOCK_STATES_777,
                "Out-of-bounds mapped blockstate for 779 state " + s + " -> " + mapped);
        }

        // Verify Jukebox 4 states -> 2 states (9044,9045 -> 8633; 9046,9047 -> 8634)
        assertEquals(8633, Compat777Mappings.mapBlockState(9044));
        assertEquals(8633, Compat777Mappings.mapBlockState(9045));
        assertEquals(8634, Compat777Mappings.mapBlockState(9046));
        assertEquals(8634, Compat777Mappings.mapBlockState(9047));
        assertTrue(Compat777Mappings.isJukeboxState(9044));
        assertTrue(Compat777Mappings.isJukeboxState(9047));
        assertFalse(Compat777Mappings.isJukeboxState(9048));

        // Verify Icicle range has exactly 40 states
        assertEquals(40, Compat777Mappings.ICICLE_STATE_MAX_779 - Compat777Mappings.ICICLE_STATE_MIN_779 + 1);
        assertTrue(Compat777Mappings.isIcicleState(Compat777Mappings.ICICLE_STATE_MIN_779));
        assertTrue(Compat777Mappings.isIcicleState(Compat777Mappings.ICICLE_STATE_MAX_779));
    }

    @Test
    void allRegistriesHaveZeroUnmappedRequiredEntries() {
        // Blocks (1311 -> 1286)
        assertEquals(1311, Compat777Mappings.BLOCK_779_TO_777.length);
        for (int i = 0; i < Compat777Mappings.BLOCK_779_TO_777.length; i++) {
            int m = Compat777Mappings.mapBlock(i);
            assertTrue(m >= 0 && m < 1286, "Block " + i + " -> " + m);
        }

        // Items (1686 -> 1658) + 28 added items localized
        assertEquals(1686, Compat777Mappings.ITEM_779_TO_777.length);
        assertEquals(28, Compat777Mappings.allAddedItems().size());
        for (int i = 0; i < Compat777Mappings.ITEM_779_TO_777.length; i++) {
            int m = Compat777Mappings.mapItem(i);
            assertTrue(m >= 0 && m < 1658, "Item " + i + " -> " + m);
        }
        // Reverse item map covers all 1658 26.3 items cleanly
        assertEquals(1658, Compat777Mappings.ITEM_777_TO_779.length);
        for (int i = 0; i < 1658; i++) {
            int rev = Compat777Mappings.mapItemTo779(i);
            assertTrue(rev >= 0 && rev < 1686, "Rev item " + i + " -> " + rev);
            assertEquals(i, Compat777Mappings.mapItem(rev), "Round-trip failed for 777 item " + i);
        }

        // Entities (163 -> 161): Frostbite -> Zombie, IceBall -> Snowball
        assertEquals(163, Compat777Mappings.ENTITY_779_TO_777.length);
        assertEquals(Compat777Mappings.ENTITY_ZOMBIE_777, Compat777Mappings.mapEntityType(Compat777Mappings.ENTITY_FROSTBITE_779));
        assertEquals(Compat777Mappings.ENTITY_SNOWBALL_777, Compat777Mappings.mapEntityType(Compat777Mappings.ENTITY_ICE_BALL_779));
        assertTrue(Compat777Mappings.isZombieLineage(Compat777Mappings.ENTITY_FROSTBITE_779));
        assertTrue(Compat777Mappings.isZombieLineage(Compat777Mappings.ENTITY_ZOMBIE_VILLAGER_779));

        // Menus (26 -> 25): Jukebox (8) -> Generic_9x3 (2), Anvil (9) -> 8
        assertEquals(Compat777Mappings.MENU_GENERIC_9X3_777, Compat777Mappings.mapMenuType(Compat777Mappings.MENU_JUKEBOX_779));
        assertEquals(8, Compat777Mappings.mapMenuType(9));
        assertEquals(24, Compat777Mappings.mapMenuType(25));

        // DataComponents (123 -> 122, dispense_behavior -> -1)
        assertEquals(-1, Compat777Mappings.mapDataComponent(Compat777Mappings.COMPONENT_DISPENSE_BEHAVIOR_779));
        assertEquals(122, Compat777Mappings.DATA_COMPONENT_777_TO_779.length);
        for (int c777 = 0; c777 < 122; c777++) {
            int c779 = Compat777Mappings.mapDataComponentTo779(c777);
            assertTrue(c779 >= 0 && c779 < 123);
            assertEquals(c777, Compat777Mappings.mapDataComponent(c779));
        }

        // Sounds (2049 -> 1991, 59 added)
        assertEquals(2049, Compat777Mappings.SOUND_779_TO_777.length);
        assertEquals(59, Compat777Mappings.allSoundNameFallbacks().size());
        for (int i = 0; i < 2049; i++) {
            int m = Compat777Mappings.mapSound(i);
            assertTrue(m >= 0 && m < 1991, "Sound " + i + " -> " + m);
        }

        // Particles (128 -> 128)
        assertEquals(Compat777Mappings.PARTICLE_SNOWFLAKE_777, Compat777Mappings.mapParticle(Compat777Mappings.PARTICLE_FREEZING_779));

        // MobEffect & Potions
        assertEquals(-1, Compat777Mappings.mapMobEffect(Compat777Mappings.EFFECT_FREEZING_779));
        assertEquals(-1, Compat777Mappings.mapPotion(Compat777Mappings.POTION_FREEZING_779));
        assertEquals(-1, Compat777Mappings.mapPotion(Compat777Mappings.POTION_LONG_FREEZING_779));
    }

    @Test
    void packetIdsAndSpecialRemappersMatchSpecification() {
        // Config CB: commands (0x15 = 21) -> -1, 0..20 identity
        assertEquals(-1, Compat777Mappings.CONFIG_CB_PACKET_779_TO_777[Compat777Mappings.CFG_CB_COMMANDS_779]);
        for (int i = 0; i < 21; i++) {
            assertEquals(i, Compat777Mappings.CONFIG_CB_PACKET_779_TO_777[i]);
        }

        // Play CB: 0,1 unchanged; 2 (add_entity_motion) -> -1; 3..144 shifted -1
        assertEquals(0, Compat777Mappings.PLAY_CB_PACKET_779_TO_777[0]);
        assertEquals(1, Compat777Mappings.PLAY_CB_PACKET_779_TO_777[1]);
        assertEquals(-1, Compat777Mappings.PLAY_CB_PACKET_779_TO_777[2]);
        for (int i = 3; i < Compat777Mappings.PLAY_CB_PACKET_779_TO_777.length; i++) {
            assertEquals(i - 1, Compat777Mappings.PLAY_CB_PACKET_779_TO_777[i]);
        }

        // PlayerAction: SWAP_ITEM_WITH_OFFHAND (7 -> 8), STAB (8 -> 9)
        assertEquals(6, Compat777Mappings.mapPlayerActionOrdinalTo779(6));
        assertEquals(8, Compat777Mappings.mapPlayerActionOrdinalTo779(7));
        assertEquals(9, Compat777Mappings.mapPlayerActionOrdinalTo779(8));
        assertEquals(-1, Compat777Mappings.mapPlayerActionOrdinalTo779(9));

        // LevelEvents
        assertEquals(1045, Compat777Mappings.mapLevelEvent(1055));
        assertEquals(1048, Compat777Mappings.mapLevelEvent(1056));
        assertEquals(1041, Compat777Mappings.mapLevelEvent(1057));
        assertEquals(1041, Compat777Mappings.mapLevelEvent(1058));
    }
}
