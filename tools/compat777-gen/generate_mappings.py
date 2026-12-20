#!/usr/bin/env python3
"""
Deterministic build-time protocol mapping generator for Quire Minecraft 26.3 (777) -> 26.4.1 (779).

Reads official Mojang data-generator reports (packets.json, registries.json, blocks.json)
for both 26.3 (777) and 26.4.1 (779), applies the verified visual/collision/gameplay fallback
policies from DESIGN_26_3_COMPAT_SPEC.md, asserts 100% zero-omission coverage, and emits:
  - quire-server/src/main/java/dev/quire/network/compat777/Compat777Mappings.java

Zero external dependencies (Python 3 stdlib only).
"""

import argparse
import hashlib
import json
import os
import sys
from pathlib import Path

# ---------------------------------------------------------------------------
# Verified Fallback Policies (26.4.1 -> 26.3)
# Every block fallback was verified against both official Mojang JARs for
# exact collision shape, outline shape, friction (packed_ice_bricks = 0.6!),
# speedFactor, jumpFactor, and property preservation.
# ---------------------------------------------------------------------------

BLOCK_FALLBACKS = {
    "minecraft:snow_bricks": ("minecraft:white_concrete", {}),
    "minecraft:snow_brick_slab": ("minecraft:white_concrete_slab", {}),
    "minecraft:snow_brick_stairs": ("minecraft:white_concrete_stairs", {}),
    "minecraft:snow_brick_wall": ("minecraft:sandstone_wall", {}),
    "minecraft:packed_ice_bricks": ("minecraft:light_blue_concrete", {}),
    "minecraft:packed_ice_brick_slab": ("minecraft:light_blue_concrete_slab", {}),
    "minecraft:packed_ice_brick_stairs": ("minecraft:light_blue_concrete_stairs", {}),
    "minecraft:packed_ice_brick_wall": ("minecraft:prismarine_wall", {}),
    "minecraft:chiseled_packed_ice": ("minecraft:light_blue_glazed_terracotta", {"facing": "north"}),
    "minecraft:calcite_pillar": ("minecraft:quartz_pillar", {}),
    "minecraft:calcite_slab": ("minecraft:diorite_slab", {}),
    "minecraft:calcite_stairs": ("minecraft:diorite_stairs", {}),
    "minecraft:calcite_wall": ("minecraft:diorite_wall", {}),
    "minecraft:polished_calcite": ("minecraft:polished_diorite", {}),
    "minecraft:polished_calcite_slab": ("minecraft:polished_diorite_slab", {}),
    "minecraft:polished_calcite_stairs": ("minecraft:polished_diorite_stairs", {}),
    "minecraft:polished_calcite_wall": ("minecraft:andesite_wall", {}),
    "minecraft:polished_calcite_bricks": ("minecraft:quartz_bricks", {}),
    "minecraft:polished_calcite_brick_slab": ("minecraft:quartz_slab", {}),
    "minecraft:polished_calcite_brick_stairs": ("minecraft:quartz_stairs", {}),
    "minecraft:polished_calcite_brick_wall": ("minecraft:end_stone_brick_wall", {}),
    "minecraft:brittle_ice": ("minecraft:frosted_ice", {}),
    "minecraft:ice_crystal": ("minecraft:amethyst_cluster", {}),
    "minecraft:icicle": ("minecraft:pointed_dripstone", {}),  # strips 'attached'
    "minecraft:chiseled_soulshale": ("minecraft:chiseled_deepslate", {}),
}

ITEM_FALLBACKS = {
    "minecraft:snow_bricks": "minecraft:white_concrete",
    "minecraft:snow_brick_slab": "minecraft:white_concrete_slab",
    "minecraft:snow_brick_stairs": "minecraft:white_concrete_stairs",
    "minecraft:snow_brick_wall": "minecraft:sandstone_wall",
    "minecraft:packed_ice_bricks": "minecraft:light_blue_concrete",
    "minecraft:packed_ice_brick_slab": "minecraft:light_blue_concrete_slab",
    "minecraft:packed_ice_brick_stairs": "minecraft:light_blue_concrete_stairs",
    "minecraft:packed_ice_brick_wall": "minecraft:prismarine_wall",
    "minecraft:chiseled_packed_ice": "minecraft:light_blue_glazed_terracotta",
    "minecraft:calcite_pillar": "minecraft:quartz_pillar",
    "minecraft:calcite_slab": "minecraft:diorite_slab",
    "minecraft:calcite_stairs": "minecraft:diorite_stairs",
    "minecraft:calcite_wall": "minecraft:diorite_wall",
    "minecraft:polished_calcite": "minecraft:polished_diorite",
    "minecraft:polished_calcite_slab": "minecraft:polished_diorite_slab",
    "minecraft:polished_calcite_stairs": "minecraft:polished_diorite_stairs",
    "minecraft:polished_calcite_wall": "minecraft:andesite_wall",
    "minecraft:polished_calcite_bricks": "minecraft:quartz_bricks",
    "minecraft:polished_calcite_brick_slab": "minecraft:quartz_slab",
    "minecraft:polished_calcite_brick_stairs": "minecraft:quartz_stairs",
    "minecraft:polished_calcite_brick_wall": "minecraft:end_stone_brick_wall",
    "minecraft:brittle_ice": "minecraft:ice",  # frosted_ice has no item in 26.3
    "minecraft:ice_crystal": "minecraft:amethyst_cluster",
    "minecraft:icicle": "minecraft:pointed_dripstone",
    "minecraft:chiseled_soulshale": "minecraft:chiseled_deepslate",
    "minecraft:ice_ball": "minecraft:snowball",
    "minecraft:frostbite_spawn_egg": "minecraft:zombie_spawn_egg",
    "minecraft:music_disc_flurry": "minecraft:music_disc_stal",
}

# Localized display names for the 28 added 26.4 items: (zh_tw, zh_cn, en_us)
ITEM_LABELS = {
    "minecraft:snow_bricks": ("雪磚", "雪砖", "Snow Bricks"),
    "minecraft:snow_brick_slab": ("雪磚半磚", "雪砖台阶", "Snow Brick Slab"),
    "minecraft:snow_brick_stairs": ("雪磚階梯", "雪砖楼梯", "Snow Brick Stairs"),
    "minecraft:snow_brick_wall": ("雪磚牆", "雪砖墙", "Snow Brick Wall"),
    "minecraft:packed_ice_bricks": ("冰磚", "冰砖", "Packed Ice Bricks"),
    "minecraft:packed_ice_brick_slab": ("冰磚半磚", "冰砖台阶", "Packed Ice Brick Slab"),
    "minecraft:packed_ice_brick_stairs": ("冰磚階梯", "冰砖楼梯", "Packed Ice Brick Stairs"),
    "minecraft:packed_ice_brick_wall": ("冰磚牆", "冰砖墙", "Packed Ice Brick Wall"),
    "minecraft:chiseled_packed_ice": ("浮雕冰磚", "雕纹冰砖", "Chiseled Packed Ice"),
    "minecraft:calcite_pillar": ("方解石柱", "方解石柱", "Calcite Pillar"),
    "minecraft:calcite_slab": ("方解石半磚", "方解石台阶", "Calcite Slab"),
    "minecraft:calcite_stairs": ("方解石階梯", "方解石楼梯", "Calcite Stairs"),
    "minecraft:calcite_wall": ("方解石牆", "方解石墙", "Calcite Wall"),
    "minecraft:polished_calcite": ("拋光方解石", "磨制方解石", "Polished Calcite"),
    "minecraft:polished_calcite_slab": ("拋光方解石半磚", "磨制方解石台阶", "Polished Calcite Slab"),
    "minecraft:polished_calcite_stairs": ("拋光方解石階梯", "磨制方解石楼梯", "Polished Calcite Stairs"),
    "minecraft:polished_calcite_wall": ("拋光方解石牆", "磨制方解石墙", "Polished Calcite Wall"),
    "minecraft:polished_calcite_bricks": ("拋光方解石磚", "磨制方解石砖", "Polished Calcite Bricks"),
    "minecraft:polished_calcite_brick_slab": ("拋光方解石磚半磚", "磨制方解石砖台阶", "Polished Calcite Brick Slab"),
    "minecraft:polished_calcite_brick_stairs": ("拋光方解石磚階梯", "磨制方解石砖楼梯", "Polished Calcite Brick Stairs"),
    "minecraft:polished_calcite_brick_wall": ("拋光方解石磚牆", "磨制方解石砖墙", "Polished Calcite Brick Wall"),
    "minecraft:brittle_ice": ("脆冰", "脆冰", "Brittle Ice"),
    "minecraft:ice_crystal": ("冰晶", "冰晶", "Ice Crystal"),
    "minecraft:icicle": ("冰柱", "冰柱", "Icicle"),
    "minecraft:chiseled_soulshale": ("浮雕靈魂頁岩", "雕纹灵魂页岩", "Chiseled Soulshale"),
    "minecraft:ice_ball": ("冰球", "冰球", "Ice Ball"),
    "minecraft:frostbite_spawn_egg": ("霜噬殭屍 生怪蛋", "霜噬僵尸刷怪蛋", "Frostbite Spawn Egg"),
    "minecraft:music_disc_flurry": ("音樂唱片 — Flurry", "音乐唱片 — Flurry", "Music Disc - Flurry"),
}

ENTITY_FALLBACKS = {
    "minecraft:frostbite": "minecraft:zombie",
    "minecraft:ice_ball": "minecraft:snowball",
}

MENU_FALLBACKS = {
    "minecraft:jukebox": "minecraft:generic_9x3",
}

PARTICLE_FALLBACKS = {
    "minecraft:freezing": "minecraft:snowflake",
}

SOUND_FALLBACKS = {
    "minecraft:entity.chicken_picky.step": "minecraft:entity.chicken.step",
    "minecraft:entity.drowned.converted_to_zombie": "minecraft:entity.husk.converted_to_zombie",
    "minecraft:music_disc.flurry": "minecraft:music_disc.stal",
    "minecraft:entity.parrot.imitate.frostbite": "minecraft:entity.parrot.imitate.zombie",
    "minecraft:entity.zombie_nautilus.riding": "minecraft:entity.nautilus.riding",
    "minecraft:block.ice.ambient": "minecraft:block.amethyst_block.chime",
    "minecraft:entity.frostbite.ambient": "minecraft:entity.zombie.ambient",
    "minecraft:entity.frostbite.death": "minecraft:entity.zombie.death",
    "minecraft:entity.frostbite.hurt": "minecraft:entity.zombie.hurt",
    "minecraft:entity.frostbite.step": "minecraft:entity.zombie.step",
    "minecraft:entity.frostbite.throw": "minecraft:entity.snowball.throw",
    "minecraft:block.ice_crystal.ambient": "minecraft:block.amethyst_block.chime",
    "minecraft:block.icicle.land": "minecraft:block.pointed_dripstone.land",
    "minecraft:entity.ice_ball.break": "minecraft:block.glass.break",
    "minecraft:entity.ice_ball.throw": "minecraft:entity.snowball.throw",
    "minecraft:block.brittle_ice.crack": "minecraft:block.glass.hit",
    "minecraft:entity.zombie.converted_to_frostbite": "minecraft:entity.skeleton.converted_to_stray",
    "minecraft:entity.frostbite.converted_to_zombie": "minecraft:entity.husk.converted_to_zombie",
    "minecraft:event.mob_effect.freezing": "minecraft:entity.player.hurt_freeze",
}

BLOCK_SOUND_GROUPS = {
    "ice": "glass",
    "blue_ice": "glass",
    "brittle_ice": "glass",
    "frosted_ice": "glass",
    "packed_ice": "glass",
    "icicle": "pointed_dripstone",
    "ice_crystal": "amethyst_cluster",
    "chiseled_soulshale": "deepslate_bricks",
}
for src_prefix, dst_prefix in BLOCK_SOUND_GROUPS.items():
    for suffix in ("break", "step", "place", "hit", "fall"):
        SOUND_FALLBACKS[f"minecraft:block.{src_prefix}.{suffix}"] = f"minecraft:block.{dst_prefix}.{suffix}"

COMMAND_ARG_FALLBACKS = {
    "minecraft:bool": "brigadier:bool",
    "minecraft:float": "brigadier:float",
    "minecraft:double": "brigadier:double",
    "minecraft:integer": "brigadier:integer",
    "minecraft:long": "brigadier:long",
    "minecraft:word": "brigadier:string",
    "minecraft:quoted_string": "brigadier:string",
    "minecraft:greedy_string": "brigadier:string",
    "minecraft:pattern": "brigadier:string",
}

FLUID_FALLBACKS = {
    "minecraft:empty": "minecraft:empty",
    "minecraft:water": "minecraft:water",
    "minecraft:lava": "minecraft:lava",
}


def load_json(path: Path):
    with path.open("r", encoding="utf-8") as f:
        return json.load(f)


def build_registry_lut(reg263: dict, reg264: dict, reg_name: str, fallbacks: dict, allow_drop: set | None = None):
    allow_drop = allow_drop or set()
    e3 = {k: v["protocol_id"] for k, v in reg263[reg_name]["entries"].items()}
    e4 = {k: v["protocol_id"] for k, v in reg264[reg_name]["entries"].items()}
    size4 = max(e4.values()) + 1
    lut = [-1] * size4
    for name, id4 in e4.items():
        if name in e3:
            lut[id4] = e3[name]
        elif name in fallbacks:
            target = fallbacks[name]
            if target not in e3:
                raise RuntimeError(f"[{reg_name}] fallback {target} for {name} missing in 26.3!")
            lut[id4] = e3[target]
        elif name in allow_drop:
            lut[id4] = -1
        else:
            raise RuntimeError(f"[{reg_name}] UNMAPPED 26.4.1 entry: {name} (id={id4})")
    return lut, e3, e4


def build_block_state_lut(blocks263: dict, blocks264: dict):
    # Index 26.3 states by (block_name, frozenset(properties))
    idx3 = {}
    max3 = -1
    for bname, bdata in blocks263.items():
        for st in bdata["states"]:
            props = frozenset(st.get("properties", {}).items())
            idx3[(bname, props)] = st["id"]
            if st["id"] > max3:
                max3 = st["id"]

    max4 = max(st["id"] for bdata in blocks264.values() for st in bdata["states"])
    lut = [-1] * (max4 + 1)

    for bname, bdata in blocks264.items():
        if bname in blocks263:
            target_block = bname
            fixed_props = {}
            target_prop_keys = set(blocks263[bname].get("properties", {}).keys())
        elif bname in BLOCK_FALLBACKS:
            target_block, fixed_props = BLOCK_FALLBACKS[bname]
            target_prop_keys = set(blocks263[target_block].get("properties", {}).keys())
        else:
            raise RuntimeError(f"UNMAPPED 26.4.1 block: {bname}")

        for st in bdata["states"]:
            src_props = dict(st.get("properties", {}))
            dst_props = {k: v for k, v in src_props.items() if k in target_prop_keys}
            dst_props.update(fixed_props)
            key = (target_block, frozenset(dst_props.items()))
            if key not in idx3:
                raise RuntimeError(
                    f"Missing 26.3 blockstate for {bname}{src_props} -> {target_block}{dst_props}"
                )
            lut[st["id"]] = idx3[key]

    if any(v < 0 or v > max3 for v in lut):
        raise RuntimeError("BlockState LUT contains invalid entries!")
    return lut, max3 + 1, max4 + 1


def compress_to_segments(lut: list[int]) -> list[tuple[int, int, int]]:
    """Compress an integer LUT into contiguous (srcStart, srcEndInclusive, dstStart) slope=+1 runs."""
    segs = []
    n = len(lut)
    i = 0
    while i < n:
        start = i
        dst_start = lut[i]
        j = i + 1
        while j < n and lut[j] == dst_start + (j - start) and (dst_start != -1 or lut[j] == -1):
            if dst_start == -1:
                break
            j += 1
        segs.append((start, j - 1, dst_start))
        i = j
    return segs


def build_packet_lut(pkts263: dict, pkts264: dict, phase: str, direction: str, allow_drop: set | None = None):
    allow_drop = allow_drop or set()
    m3 = {k: v["protocol_id"] for k, v in pkts263[phase][direction].items()}
    m4 = {k: v["protocol_id"] for k, v in pkts264[phase][direction].items()}
    size4 = max(m4.values()) + 1
    lut = [-1] * size4
    for name, id4 in m4.items():
        if name in m3:
            lut[id4] = m3[name]
        elif name in allow_drop:
            lut[id4] = -1
        else:
            raise RuntimeError(f"[{phase}.{direction}] UNMAPPED packet: {name} (id={id4})")
    return lut, m3, m4


def format_segments_java(name: str, segs: list[tuple[int, int, int]]) -> str:
    lines = [f"    private static final int[][] {name} = {{"]
    for i in range(0, len(segs), 4):
        chunk = ", ".join(f"{{{a}, {b}, {c}}}" for a, b, c in segs[i:i+4])
        lines.append(f"        {chunk},")
    lines.append("    };")
    return "\n".join(lines)


def format_int_array_java(name: str, arr: list[int]) -> str:
    lines = [f"    public static final int[] {name} = {{"]
    for i in range(0, len(arr), 16):
        chunk = ", ".join(str(x) for x in arr[i:i+16])
        lines.append(f"        {chunk},")
    lines.append("    };")
    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--reports-263", required=True, type=Path)
    parser.add_argument("--reports-264", required=True, type=Path)
    parser.add_argument("--out-java", required=True, type=Path)
    args = parser.parse_args()

    reg3 = load_json(args.reports_263 / "registries.json")
    reg4 = load_json(args.reports_264 / "registries.json")
    blk3 = load_json(args.reports_263 / "blocks.json")
    blk4 = load_json(args.reports_264 / "blocks.json")
    pkt3 = load_json(args.reports_263 / "packets.json")
    pkt4 = load_json(args.reports_264 / "packets.json")

    # 1. BlockStates (37,840 -> 35,723)
    bs_lut, total_bs3, total_bs4 = build_block_state_lut(blk3, blk4)
    bs_segs = compress_to_segments(bs_lut)

    # 2. Registries
    block_lut, block3, block4 = build_registry_lut(reg3, reg4, "minecraft:block", {k: v[0] for k, v in BLOCK_FALLBACKS.items()})
    item_lut, item3, item4 = build_registry_lut(reg3, reg4, "minecraft:item", ITEM_FALLBACKS)
    entity_lut, ent3, ent4 = build_registry_lut(reg3, reg4, "minecraft:entity_type", ENTITY_FALLBACKS)
    menu_lut, menu3, menu4 = build_registry_lut(reg3, reg4, "minecraft:menu", MENU_FALLBACKS)
    comp_lut, comp3, comp4 = build_registry_lut(reg3, reg4, "minecraft:data_component_type", {}, {"minecraft:dispense_behavior"})
    effect_lut, eff3, eff4 = build_registry_lut(reg3, reg4, "minecraft:mob_effect", {}, {"minecraft:freezing"})
    potion_lut, pot3, pot4 = build_registry_lut(reg3, reg4, "minecraft:potion", {}, {"minecraft:freezing", "minecraft:long_freezing"})
    particle_lut, part3, part4 = build_registry_lut(reg3, reg4, "minecraft:particle_type", PARTICLE_FALLBACKS)
    sound_lut, snd3, snd4 = build_registry_lut(reg3, reg4, "minecraft:sound_event", SOUND_FALLBACKS)
    cmd_arg_lut, arg3, arg4 = build_registry_lut(reg3, reg4, "minecraft:command_argument_type", COMMAND_ARG_FALLBACKS)
    fluid_lut, fl3, fl4 = build_registry_lut(reg3, reg4, "minecraft:fluid", FLUID_FALLBACKS)

    # Reverse LUTs (777 -> 779, exact name-matched so aliases never collide on C2S decode!)
    def build_rev_lut(e3, e4):
        rev = [-1] * (max(e3.values()) + 1)
        for k, id3 in e3.items():
            if k in e4:
                rev[id3] = e4[k]
        return rev

    block_rev = build_rev_lut(block3, block4)
    item_rev = build_rev_lut(item3, item4)
    entity_rev = build_rev_lut(ent3, ent4)
    menu_rev = build_rev_lut(menu3, menu4)
    comp_rev = build_rev_lut(comp3, comp4)
    effect_rev = build_rev_lut(eff3, eff4)
    potion_rev = build_rev_lut(pot3, pot4)
    particle_rev = build_rev_lut(part3, part4)
    sound_rev = build_rev_lut(snd3, snd4)

    # 3. Packet ID LUTs
    cfg_cb_lut, _, _ = build_packet_lut(pkt3, pkt4, "configuration", "clientbound", {"minecraft:commands"})
    cfg_sb_lut, _, _ = build_packet_lut(pkt3, pkt4, "configuration", "serverbound")
    play_cb_lut, _, _ = build_packet_lut(pkt3, pkt4, "play", "clientbound", {"minecraft:add_entity_motion"})
    play_sb_lut, _, _ = build_packet_lut(pkt3, pkt4, "play", "serverbound")

    # Verify reverse serverbound LUTs are identity
    assert cfg_sb_lut == list(range(len(cfg_sb_lut))), "Unexpected configuration.serverbound shift!"
    assert play_sb_lut == list(range(len(play_sb_lut))), "Unexpected play.serverbound shift!"

    # Special ranges/IDs
    icicle_states = [st["id"] for st in blk4["minecraft:icicle"]["states"]]
    icicle_min, icicle_max = min(icicle_states), max(icicle_states)
    assert icicle_max - icicle_min + 1 == len(icicle_states)
    jukebox_states = [st["id"] for st in blk4["minecraft:jukebox"]["states"]]
    jukebox_min, jukebox_max = min(jukebox_states), max(jukebox_states)

    zombie_lineage_ids = sorted(
        ent4[k] for k in (
            "minecraft:zombie", "minecraft:husk", "minecraft:drowned",
            "minecraft:zombified_piglin", "minecraft:zombie_villager", "minecraft:frostbite"
        )
    )

    # Manifest fingerprint (deterministic SHA-256 over all generated tables)
    h = hashlib.sha256()
    for arr in (bs_lut, block_lut, item_lut, entity_lut, menu_lut, comp_lut, effect_lut, potion_lut, particle_lut, sound_lut, cmd_arg_lut, fluid_lut, cfg_cb_lut, play_cb_lut):
        h.update(json.dumps(arr).encode())
    fingerprint = h.hexdigest()[:16]

    # Emit Java class
    added_item_entries = []
    for key in sorted(ITEM_FALLBACKS.keys(), key=lambda k: item4[k]):
        id4 = item4[key]
        zh_tw, zh_cn, en_us = ITEM_LABELS[key]
        added_item_entries.append(
            f'        items.put({id4}, new AddedItemInfo({id4}, "{key}", "{ITEM_FALLBACKS[key]}", "{zh_tw}", "{zh_cn}", "{en_us}"));'
        )

    sound_name_entries = []
    for src_s, dst_s in sorted(SOUND_FALLBACKS.items()):
        sound_name_entries.append(f'        sounds.put("{src_s}", "{dst_s}");')

    java_src = f"""// AUTO-GENERATED by tools/compat777-gen/generate_mappings.py — DO NOT EDIT BY HAND.
// Fingerprint: {fingerprint} | 26.3 (777) <-> 26.4.1 (779)
package dev.quire.network.compat777;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Deterministic, O(1) lookup tables mapping Minecraft 26.4.1 (protocol 779) IDs to
 * Minecraft 26.3 (protocol 777) IDs and vice versa.
 *
 * <p>Generated directly from official Mojang {{@code net.minecraft.data.Main --reports}} outputs
 * for both 26.3 (777) and 26.4.1 (779). Zero runtime JSON parsing, zero allocations on lookup.
 */
public final class Compat777Mappings {{
    public static final int PROTOCOL_26_3 = 777;
    public static final int PROTOCOL_26_4 = 778;
    public static final int PROTOCOL_26_4_1 = 779;

    public static final String FINGERPRINT = "{fingerprint}";
    public static final int TOTAL_BLOCK_STATES_777 = {total_bs3};
    public static final int TOTAL_BLOCK_STATES_779 = {total_bs4};

    // Key single IDs in 26.4.1 (779)
    public static final int ENTITY_FROSTBITE_779 = {ent4["minecraft:frostbite"]};
    public static final int ENTITY_ICE_BALL_779 = {ent4["minecraft:ice_ball"]};
    public static final int ENTITY_ZOMBIE_VILLAGER_779 = {ent4["minecraft:zombie_villager"]};
    public static final int ENTITY_ZOMBIE_777 = {ent3["minecraft:zombie"]};
    public static final int ENTITY_SNOWBALL_777 = {ent3["minecraft:snowball"]};

    public static final int MENU_JUKEBOX_779 = {menu4["minecraft:jukebox"]};
    public static final int MENU_GENERIC_9X3_777 = {menu3["minecraft:generic_9x3"]};

    public static final int COMPONENT_DISPENSE_BEHAVIOR_779 = {comp4["minecraft:dispense_behavior"]};
    public static final int EFFECT_FREEZING_779 = {eff4["minecraft:freezing"]};
    public static final int POTION_FREEZING_779 = {pot4["minecraft:freezing"]};
    public static final int POTION_LONG_FREEZING_779 = {pot4["minecraft:long_freezing"]};

    public static final int PARTICLE_FREEZING_779 = {part4["minecraft:freezing"]};
    public static final int PARTICLE_SNOWFLAKE_777 = {part3["minecraft:snowflake"]};
    public static final int PARTICLE_CURRENT_DOWN_779 = {part4["minecraft:current_down"]};
    public static final int PARTICLE_BUBBLE_COLUMN_UP_779 = {part4["minecraft:bubble_column_up"]};
    public static final int PARTICLE_CURRENT_DOWN_777 = {part3["minecraft:current_down"]};
    public static final int PARTICLE_BUBBLE_COLUMN_UP_777 = {part3["minecraft:bubble_column_up"]};

    public static final int SOUND_INTENTIONALLY_EMPTY_777 = {snd3["minecraft:intentionally_empty"]};
    public static final int SOUND_MUSIC_DISC_STAL_777 = {snd3["minecraft:music_disc.stal"]};

    public static final int ICICLE_STATE_MIN_779 = {icicle_min};
    public static final int ICICLE_STATE_MAX_779 = {icicle_max};
    public static final int JUKEBOX_STATE_MIN_779 = {jukebox_min};
    public static final int JUKEBOX_STATE_MAX_779 = {jukebox_max};

    // Special packet IDs in 26.4.1 (779) and 26.3 (777)
    public static final int CFG_CB_COMMANDS_779 = {pkt4["configuration"]["clientbound"]["minecraft:commands"]["protocol_id"]};
    public static final int CFG_CB_REGISTRY_DATA_777 = {pkt3["configuration"]["clientbound"]["minecraft:registry_data"]["protocol_id"]};
    public static final int CFG_CB_UPDATE_TAGS_777 = {pkt3["configuration"]["clientbound"]["minecraft:update_tags"]["protocol_id"]};
    public static final int CFG_CB_SELECT_KNOWN_PACKS_777 = {pkt3["configuration"]["clientbound"]["minecraft:select_known_packs"]["protocol_id"]};
    public static final int CFG_CB_TRANSFER_777 = {pkt3["configuration"]["clientbound"]["minecraft:transfer"]["protocol_id"]};

    public static final int PLAY_CB_ADD_ENTITY_777 = {pkt3["play"]["clientbound"]["minecraft:add_entity"]["protocol_id"]};
    public static final int PLAY_CB_ADD_ENTITY_MOTION_779 = {pkt4["play"]["clientbound"]["minecraft:add_entity_motion"]["protocol_id"]};
    public static final int PLAY_CB_BLOCK_EVENT_777 = {pkt3["play"]["clientbound"]["minecraft:block_event"]["protocol_id"]};
    public static final int PLAY_CB_BLOCK_UPDATE_777 = {pkt3["play"]["clientbound"]["minecraft:block_update"]["protocol_id"]};
    public static final int PLAY_CB_COMMANDS_777 = {pkt3["play"]["clientbound"]["minecraft:commands"]["protocol_id"]};
    public static final int PLAY_CB_CONTAINER_SET_CONTENT_777 = {pkt3["play"]["clientbound"]["minecraft:container_set_content"]["protocol_id"]};
    public static final int PLAY_CB_CONTAINER_SET_SLOT_777 = {pkt3["play"]["clientbound"]["minecraft:container_set_slot"]["protocol_id"]};
    public static final int PLAY_CB_ENTITY_POSITION_SYNC_777 = {pkt3["play"]["clientbound"]["minecraft:entity_position_sync"]["protocol_id"]};
    public static final int PLAY_CB_EXPLODE_777 = {pkt3["play"]["clientbound"]["minecraft:explode"]["protocol_id"]};
    public static final int PLAY_CB_LEVEL_CHUNK_WITH_LIGHT_777 = {pkt3["play"]["clientbound"]["minecraft:level_chunk_with_light"]["protocol_id"]};
    public static final int PLAY_CB_LEVEL_EVENT_777 = {pkt3["play"]["clientbound"]["minecraft:level_event"]["protocol_id"]};
    public static final int PLAY_CB_LEVEL_PARTICLES_777 = {pkt3["play"]["clientbound"]["minecraft:level_particles"]["protocol_id"]};
    public static final int PLAY_CB_LOGIN_777 = {pkt3["play"]["clientbound"]["minecraft:login"]["protocol_id"]};
    public static final int PLAY_CB_MOVE_ENTITY_POS_777 = {pkt3["play"]["clientbound"]["minecraft:move_entity_pos"]["protocol_id"]};
    public static final int PLAY_CB_MOVE_ENTITY_POS_ROT_777 = {pkt3["play"]["clientbound"]["minecraft:move_entity_pos_rot"]["protocol_id"]};
    public static final int PLAY_CB_OPEN_SCREEN_777 = {pkt3["play"]["clientbound"]["minecraft:open_screen"]["protocol_id"]};
    public static final int PLAY_CB_MERCHANT_OFFERS_777 = {pkt3["play"]["clientbound"]["minecraft:merchant_offers"]["protocol_id"]};
    public static final int PLAY_CB_PLACE_GHOST_RECIPE_777 = {pkt3["play"]["clientbound"]["minecraft:place_ghost_recipe"]["protocol_id"]};
    public static final int PLAY_CB_RECIPE_BOOK_ADD_777 = {pkt3["play"]["clientbound"]["minecraft:recipe_book_add"]["protocol_id"]};
    public static final int PLAY_CB_RESPAWN_777 = {pkt3["play"]["clientbound"]["minecraft:respawn"]["protocol_id"]};
    public static final int PLAY_CB_ROTATE_HEAD_777 = {pkt3["play"]["clientbound"]["minecraft:rotate_head"]["protocol_id"]};
    public static final int PLAY_CB_SECTION_BLOCKS_UPDATE_777 = {pkt3["play"]["clientbound"]["minecraft:section_blocks_update"]["protocol_id"]};
    public static final int PLAY_CB_SET_CURSOR_ITEM_777 = {pkt3["play"]["clientbound"]["minecraft:set_cursor_item"]["protocol_id"]};
    public static final int PLAY_CB_SET_ENTITY_DATA_777 = {pkt3["play"]["clientbound"]["minecraft:set_entity_data"]["protocol_id"]};
    public static final int PLAY_CB_SET_EQUIPMENT_777 = {pkt3["play"]["clientbound"]["minecraft:set_equipment"]["protocol_id"]};
    public static final int PLAY_CB_SET_PLAYER_INVENTORY_777 = {pkt3["play"]["clientbound"]["minecraft:set_player_inventory"]["protocol_id"]};
    public static final int PLAY_CB_STOP_SOUND_777 = {pkt3["play"]["clientbound"]["minecraft:stop_sound"]["protocol_id"]};
    public static final int PLAY_CB_TRANSFER_777 = {pkt3["play"]["clientbound"]["minecraft:transfer"]["protocol_id"]};
    public static final int PLAY_CB_UPDATE_ADVANCEMENTS_777 = {pkt3["play"]["clientbound"]["minecraft:update_advancements"]["protocol_id"]};
    public static final int PLAY_CB_UPDATE_RECIPES_777 = {pkt3["play"]["clientbound"]["minecraft:update_recipes"]["protocol_id"]};
    public static final int PLAY_CB_UPDATE_TAGS_777 = {pkt3["play"]["clientbound"]["minecraft:update_tags"]["protocol_id"]};

    public static final int PLAY_SB_PLAYER_ACTION_777 = {pkt3["play"]["serverbound"]["minecraft:player_action"]["protocol_id"]};
    public static final int PLAY_SB_SET_CREATIVE_MODE_SLOT_777 = {pkt3["play"]["serverbound"]["minecraft:set_creative_mode_slot"]["protocol_id"]};
    public static final int PLAY_SB_SET_GAME_RULE_777 = {pkt3["play"]["serverbound"]["minecraft:set_game_rule"]["protocol_id"]};

    // LevelEvent IDs (779 -> 777)
    public static final int LEVEL_EVENT_ICICLE_LAND_779 = 1055;
    public static final int LEVEL_EVENT_ZOMBIE_TO_FROSTBITE_779 = 1056;
    public static final int LEVEL_EVENT_FROSTBITE_TO_ZOMBIE_779 = 1057;
    public static final int LEVEL_EVENT_DROWNED_TO_ZOMBIE_779 = 1058;

    public record AddedItemInfo(
        int itemId779,
        String canonicalKey,
        String fallbackKey777,
        String nameZhTw,
        String nameZhCn,
        String nameEnUs
    ) {{
        public String localizedName(final String language) {{
            if (language == null) {{
                return this.nameEnUs;
            }}
            String lower = language.toLowerCase(java.util.Locale.ROOT);
            if (lower.startsWith("zh_tw") || lower.startsWith("zh_hk") || lower.startsWith("zh_mo")) {{
                return this.nameZhTw;
            }}
            if (lower.startsWith("zh_")) {{
                return this.nameZhCn;
            }}
            return this.nameEnUs;
        }}
    }}

{format_int_array_java("CONFIG_CB_PACKET_779_TO_777", cfg_cb_lut)}

{format_int_array_java("PLAY_CB_PACKET_779_TO_777", play_cb_lut)}

{format_segments_java("BLOCK_STATE_SEGMENTS", bs_segs)}

{format_segments_java("BLOCK_ID_SEGMENTS", compress_to_segments(block_lut))}

{format_segments_java("BLOCK_ID_REV_SEGMENTS", compress_to_segments(block_rev))}

{format_segments_java("ITEM_ID_SEGMENTS", compress_to_segments(item_lut))}

{format_segments_java("ITEM_ID_REV_SEGMENTS", compress_to_segments(item_rev))}

{format_segments_java("ENTITY_ID_SEGMENTS", compress_to_segments(entity_lut))}

{format_segments_java("ENTITY_ID_REV_SEGMENTS", compress_to_segments(entity_rev))}

{format_int_array_java("MENU_779_TO_777", menu_lut)}

{format_int_array_java("MENU_777_TO_779", menu_rev)}

{format_int_array_java("DATA_COMPONENT_779_TO_777", comp_lut)}

{format_int_array_java("DATA_COMPONENT_777_TO_779", comp_rev)}

{format_int_array_java("MOB_EFFECT_779_TO_777", effect_lut)}

{format_int_array_java("MOB_EFFECT_777_TO_779", effect_rev)}

{format_int_array_java("POTION_779_TO_777", potion_lut)}

{format_int_array_java("POTION_777_TO_779", potion_rev)}

{format_int_array_java("PARTICLE_779_TO_777", particle_lut)}

{format_int_array_java("PARTICLE_777_TO_779", particle_rev)}

{format_segments_java("SOUND_ID_SEGMENTS", compress_to_segments(sound_lut))}

{format_segments_java("SOUND_ID_REV_SEGMENTS", compress_to_segments(sound_rev))}

{format_int_array_java("COMMAND_ARG_779_TO_777", cmd_arg_lut)}

{format_int_array_java("FLUID_779_TO_777", fluid_lut)}

    public static final int[] BLOCK_STATE_779_TO_777 = expand(BLOCK_STATE_SEGMENTS, {len(bs_lut)});
    public static final int[] BLOCK_779_TO_777 = expand(BLOCK_ID_SEGMENTS, {len(block_lut)});
    public static final int[] BLOCK_777_TO_779 = expand(BLOCK_ID_REV_SEGMENTS, {len(block_rev)});
    public static final int[] ITEM_779_TO_777 = expand(ITEM_ID_SEGMENTS, {len(item_lut)});
    public static final int[] ITEM_777_TO_779 = expand(ITEM_ID_REV_SEGMENTS, {len(item_rev)});
    public static final int[] ENTITY_779_TO_777 = expand(ENTITY_ID_SEGMENTS, {len(entity_lut)});
    public static final int[] ENTITY_777_TO_779 = expand(ENTITY_ID_REV_SEGMENTS, {len(entity_rev)});
    public static final int[] SOUND_779_TO_777 = expand(SOUND_ID_SEGMENTS, {len(sound_lut)});
    public static final int[] SOUND_777_TO_779 = expand(SOUND_ID_REV_SEGMENTS, {len(sound_rev)});

    private static final boolean[] ZOMBIE_LINEAGE_779 = new boolean[{len(entity_lut)}];
    private static final Map<Integer, AddedItemInfo> ADDED_ITEMS;
    private static final Map<String, String> SOUND_NAME_FALLBACKS;

    static {{
        for (int id : new int[] {{{", ".join(str(x) for x in zombie_lineage_ids)}}}) {{
            ZOMBIE_LINEAGE_779[id] = true;
        }}
        Map<Integer, AddedItemInfo> items = new HashMap<>(64);
{chr(10).join(added_item_entries)}
        ADDED_ITEMS = Collections.unmodifiableMap(items);

        Map<String, String> sounds = new HashMap<>(128);
{chr(10).join(sound_name_entries)}
        SOUND_NAME_FALLBACKS = Collections.unmodifiableMap(sounds);
    }}

    private Compat777Mappings() {{
    }}

    private static int[] expand(final int[][] segments, final int size) {{
        int[] out = new int[size];
        java.util.Arrays.fill(out, -1);
        for (int[] seg : segments) {{
            int srcStart = seg[0];
            int srcEnd = seg[1];
            int dstStart = seg[2];
            for (int i = srcStart; i <= srcEnd; i++) {{
                out[i] = dstStart == -1 ? -1 : dstStart + (i - srcStart);
            }}
        }}
        return out;
    }}

    public static int mapBlockState(final int state779) {{
        if (state779 < 0 || state779 >= BLOCK_STATE_779_TO_777.length) {{
            return 0;
        }}
        return BLOCK_STATE_779_TO_777[state779];
    }}

    public static int mapBlock(final int block779) {{
        if (block779 < 0 || block779 >= BLOCK_779_TO_777.length) {{
            return 0;
        }}
        return BLOCK_779_TO_777[block779];
    }}

    public static int mapItem(final int item779) {{
        if (item779 < 0 || item779 >= ITEM_779_TO_777.length) {{
            return 0;
        }}
        return ITEM_779_TO_777[item779];
    }}

    public static int mapItemTo779(final int item777) {{
        if (item777 < 0 || item777 >= ITEM_777_TO_779.length) {{
            return 0;
        }}
        return ITEM_777_TO_779[item777];
    }}

    public static int mapEntityType(final int entity779) {{
        if (entity779 < 0 || entity779 >= ENTITY_779_TO_777.length) {{
            return ENTITY_ZOMBIE_777;
        }}
        return ENTITY_779_TO_777[entity779];
    }}

    public static int mapMenuType(final int menu779) {{
        if (menu779 < 0 || menu779 >= MENU_779_TO_777.length) {{
            return MENU_GENERIC_9X3_777;
        }}
        return MENU_779_TO_777[menu779];
    }}

    public static int mapDataComponent(final int comp779) {{
        if (comp779 < 0 || comp779 >= DATA_COMPONENT_779_TO_777.length) {{
            return -1;
        }}
        return DATA_COMPONENT_779_TO_777[comp779];
    }}

    public static int mapDataComponentTo779(final int comp777) {{
        if (comp777 < 0 || comp777 >= DATA_COMPONENT_777_TO_779.length) {{
            return -1;
        }}
        return DATA_COMPONENT_777_TO_779[comp777];
    }}

    public static int mapSound(final int sound779) {{
        if (sound779 < 0 || sound779 >= SOUND_779_TO_777.length) {{
            return SOUND_INTENTIONALLY_EMPTY_777;
        }}
        return SOUND_779_TO_777[sound779];
    }}

    public static String mapSoundName(final String soundName779) {{
        return SOUND_NAME_FALLBACKS.getOrDefault(soundName779, soundName779);
    }}

    public static int mapParticle(final int particle779) {{
        if (particle779 < 0 || particle779 >= PARTICLE_779_TO_777.length) {{
            return PARTICLE_SNOWFLAKE_777;
        }}
        return PARTICLE_779_TO_777[particle779];
    }}

    public static int mapMobEffect(final int effect779) {{
        if (effect779 < 0 || effect779 >= MOB_EFFECT_779_TO_777.length) {{
            return -1;
        }}
        return MOB_EFFECT_779_TO_777[effect779];
    }}

    public static int mapPotion(final int potion779) {{
        if (potion779 < 0 || potion779 >= POTION_779_TO_777.length) {{
            return -1;
        }}
        return POTION_779_TO_777[potion779];
    }}

    public static int mapFluid(final int fluid779) {{
        if (fluid779 < 0 || fluid779 >= FLUID_779_TO_777.length) {{
            return 0;
        }}
        return FLUID_779_TO_777[fluid779];
    }}

    public static int mapLevelEvent(final int event779) {{
        return switch (event779) {{
            case LEVEL_EVENT_ICICLE_LAND_779 -> 1045;          // SOUND_POINTED_DRIPSTONE_LAND
            case LEVEL_EVENT_ZOMBIE_TO_FROSTBITE_779 -> 1048;  // SOUND_SKELETON_TO_STRAY
            case LEVEL_EVENT_FROSTBITE_TO_ZOMBIE_779 -> 1041;  // SOUND_HUSK_TO_ZOMBIE
            case LEVEL_EVENT_DROWNED_TO_ZOMBIE_779 -> 1041;    // SOUND_HUSK_TO_ZOMBIE
            default -> event779;
        }};
    }}

    /**
     * Remaps 26.3 (777) {{@code ServerboundPlayerActionPacket.Action}} enum ordinal to 26.4.1 (779).
     * 26.4.1 inserted {{@code CANCEL_USE_ITEM}} at ordinal 7, shifting {{@code SWAP_ITEM_WITH_OFFHAND}}
     * (7 -> 8) and {{@code STAB}} (8 -> 9).
     */
    public static int mapPlayerActionOrdinalTo779(final int ordinal777) {{
        return switch (ordinal777) {{
            case 0, 1, 2, 3, 4, 5, 6 -> ordinal777;
            case 7 -> 8; // SWAP_ITEM_WITH_OFFHAND
            case 8 -> 9; // STAB
            default -> -1;
        }};
    }}

    public static boolean isZombieLineage(final int entityType779) {{
        return entityType779 >= 0 && entityType779 < ZOMBIE_LINEAGE_779.length && ZOMBIE_LINEAGE_779[entityType779];
    }}

    public static boolean isIcicleState(final int state779) {{
        return state779 >= ICICLE_STATE_MIN_779 && state779 <= ICICLE_STATE_MAX_779;
    }}

    public static boolean isJukeboxState(final int state779) {{
        return state779 >= JUKEBOX_STATE_MIN_779 && state779 <= JUKEBOX_STATE_MAX_779;
    }}

    public static AddedItemInfo addedItemInfo(final int item779) {{
        return ADDED_ITEMS.get(item779);
    }}

    public static Map<Integer, AddedItemInfo> allAddedItems() {{
        return ADDED_ITEMS;
    }}

    public static Map<String, String> allSoundNameFallbacks() {{
        return SOUND_NAME_FALLBACKS;
    }}
}}
"""

    args.out_java.parent.mkdir(parents=True, exist_ok=True)
    args.out_java.write_text(java_src, encoding="utf-8")
    print(f"Generated {args.out_java} (fingerprint={fingerprint})")
    print(f"  BlockStates: {len(bs_lut)} -> {total_bs3} ({len(bs_segs)} compressed runs)")
    print(f"  Blocks:      {len(block_lut)} ({len(compress_to_segments(block_lut))} runs)")
    print(f"  Items:       {len(item_lut)} ({len(compress_to_segments(item_lut))} runs, {len(ITEM_FALLBACKS)} added)")
    print(f"  Entities:    {len(entity_lut)} ({len(ENTITY_FALLBACKS)} added)")
    print(f"  Menus:       {len(menu_lut)} (jukebox={menu4['minecraft:jukebox']} -> generic_9x3={menu3['minecraft:generic_9x3']})")
    print(f"  Components:  {len(comp_lut)} (dispense_behavior={comp4['minecraft:dispense_behavior']} -> -1)")
    print(f"  Sounds:      {len(sound_lut)} ({len(SOUND_FALLBACKS)} added)")
    print(f"  Particles:   {len(particle_lut)} (freezing={part4['minecraft:freezing']} -> snowflake={part3['minecraft:snowflake']})")
    print(f"  Play CB:     {len(play_cb_lut)} packets (add_entity_motion={pkt4['play']['clientbound']['minecraft:add_entity_motion']['protocol_id']} -> -1)")
    print(f"  Config CB:   {len(cfg_cb_lut)} packets (commands={pkt4['configuration']['clientbound']['minecraft:commands']['protocol_id']} -> -1)")


if __name__ == "__main__":
    main()
