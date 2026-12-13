package com.example.aiplayer;

import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.entity.decoration.Mannequin;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;

/**
 * Reads/writes the persistent player-like state of an NPC (hunger, spawn point, inventory)
 * using the entity's CUSTOM_DATA component, which Minecraft saves/loads automatically.
 */
public final class NpcData {
    private static final String TAG_HUNGER = "NpcHunger";
    private static final String TAG_SPAWN_X = "NpcSpawnX";
    private static final String TAG_SPAWN_Y = "NpcSpawnY";
    private static final String TAG_SPAWN_Z = "NpcSpawnZ";
    private static final String TAG_INVENTORY = "NpcInventory";
    private static final String TAG_FOOD_ITEM = "NpcFoodItem";
    private static final String TAG_EXHAUSTION = "NpcExhaustion";
    private static final String TAG_RELATIONSHIPS = "NpcRelationships";
    private static final String TAG_PERSONALITY = "NpcPersonality";
    private static final String TAG_GROW = "NpcGrow";
    private static final String TAG_COMFORT = "NpcComfort";
    private static final String TAG_SOCIAL = "NpcSocial";
    private static final String TAG_HOME_X = "NpcHomeX";
    private static final String TAG_HOME_Y = "NpcHomeY";
    private static final String TAG_HOME_Z = "NpcHomeZ";
    private static final String TAG_BED_X = "NpcBedX";
    private static final String TAG_BED_Y = "NpcBedY";
    private static final String TAG_BED_Z = "NpcBedZ";

    /** Survival-style inventory size (36 slots, like a player). */
    public static final int INVENTORY_SIZE = 36;

    private NpcData() {}

    /** Returns the NPC's CUSTOM_DATA tag, or an empty tag if none is set. */
    public static CompoundTag getTag(final Mannequin npc) {
        final CustomData customData = npc.get(DataComponents.CUSTOM_DATA);
        return customData != null ? customData.copyTag() : new CompoundTag();
    }

    /**
     * Returns true if this Mannequin is a tracked AI Player — i.e. its CUSTOM_DATA carries one of
     * our NPC markers. Used to re-register NPCs after a world reload (when the in-memory state map
     * is empty but the entities were loaded back from disk).
     */
    public static boolean isNpcEntity(final Mannequin npc) {
        final CompoundTag tag = getTag(npc);
        return tag.contains(TAG_HUNGER) || tag.contains(TAG_SPAWN_X) || tag.contains(TAG_INVENTORY);
    }

    /** Writes the given tag back onto the NPC's CUSTOM_DATA component. */
    public static void setTag(final Mannequin npc, final CompoundTag tag) {
        npc.setComponent(DataComponents.CUSTOM_DATA, CustomData.of(tag));
    }

    // ---- Hunger ----

    public static int getHunger(final Mannequin npc) {
        return getTag(npc).getIntOr(TAG_HUNGER, 20);
    }

    public static void setHunger(final Mannequin npc, final int hunger) {
        final CompoundTag tag = getTag(npc);
        tag.putInt(TAG_HUNGER, Math.max(0, Math.min(20, hunger)));
        setTag(npc, tag);
    }

    // ---- Exhaustion (vanilla-style hunger drain accumulator) ----

    /** Returns the NPC's current exhaustion level (vanilla: every 4.0 exhaustion = -1 hunger). */
    public static float getExhaustion(final Mannequin npc) {
        return getTag(npc).getFloatOr(TAG_EXHAUSTION, 0.0F);
    }

    /** Sets the NPC's exhaustion level (clamped 0-40, like vanilla). */
    public static void setExhaustion(final Mannequin npc, final float exhaustion) {
        final CompoundTag tag = getTag(npc);
        tag.putFloat(TAG_EXHAUSTION, Math.max(0.0F, Math.min(40.0F, exhaustion)));
        setTag(npc, tag);
    }

    /**
     * Adds exhaustion to the NPC, converting every full 4.0 into -1 hunger (vanilla FoodData.tick
     * behavior). Returns the resulting hunger level.
     */
    public static int addExhaustion(final Mannequin npc, final float amount) {
        float exhaustion = getExhaustion(npc) + amount;
        int hunger = getHunger(npc);
        while (exhaustion > 4.0F) {
            exhaustion -= 4.0F;
            hunger = Math.max(0, hunger - 1);
        }
        setExhaustion(npc, exhaustion);
        if (hunger != getHunger(npc)) {
            setHunger(npc, hunger);
        }
        return hunger;
    }

    // ---- Relationships (per-player friend/neutral/enemy) ----

    /** Relationship states an NPC can hold toward a player. */
    public static final String RELATION_FRIEND = "friend";
    public static final String RELATION_NEUTRAL = "neutral";
    public static final String RELATION_ENEMY = "enemy";

    /**
     * Returns the NPC's relationship toward the given player name ("friend", "neutral", or "enemy").
     * Defaults to "neutral" if no relationship has been recorded.
     */
    public static String getRelationship(final Mannequin npc, final String playerName) {
        final ListTag relationships = getTag(npc).getListOrEmpty(TAG_RELATIONSHIPS);
        for (final Tag entry : relationships) {
            if (entry instanceof CompoundTag compound
                && playerName.equalsIgnoreCase(compound.getStringOr("player", ""))) {
                return compound.getStringOr("relation", RELATION_NEUTRAL);
            }
        }
        return RELATION_NEUTRAL;
    }

    /** Sets the NPC's relationship toward the given player name. */
    public static void setRelationship(final Mannequin npc, final String playerName, final String relation) {
        final CompoundTag tag = getTag(npc);
        ListTag relationships = tag.getListOrEmpty(TAG_RELATIONSHIPS);
        // Remove any existing entry for this player.
        for (int i = relationships.size() - 1; i >= 0; i--) {
            if (relationships.get(i) instanceof CompoundTag compound
                && playerName.equalsIgnoreCase(compound.getStringOr("player", ""))) {
                relationships.remove(i);
            }
        }
        final CompoundTag entry = new CompoundTag();
        entry.putString("player", playerName);
        entry.putString("relation", relation);
        relationships.add(entry);
        tag.put(TAG_RELATIONSHIPS, relationships);
        setTag(npc, tag);
    }

    // ---- Personality ----

    /** Returns the NPC's personality type (one of the 24), defaulting to true_neutral. */
    public static String getPersonality(final Mannequin npc) {
        final String personality = getTag(npc).getStringOr(TAG_PERSONALITY, "");
        return personality.isEmpty() ? NpcPersonality.TRUE_NEUTRAL : personality;
    }

    /** Sets the NPC's personality type. */
    public static void setPersonality(final Mannequin npc, final String personality) {
        final CompoundTag tag = getTag(npc);
        tag.putString(TAG_PERSONALITY, NpcPersonality.normalize(personality));
        setTag(npc, tag);
    }

    /** Returns whether the NPC's personality is allowed to grow/evolve (default true). */
    public static boolean getGrow(final Mannequin npc) {
        return getTag(npc).getBooleanOr(TAG_GROW, true);
    }

    /** Sets whether the NPC's personality is allowed to grow/evolve. */
    public static void setGrow(final Mannequin npc, final boolean grow) {
        final CompoundTag tag = getTag(npc);
        tag.putBoolean(TAG_GROW, grow);
        setTag(npc, tag);
    }

    // ---- Needs (comfort & social, beyond hunger) ----

    /** Returns the NPC's comfort need (0-20; higher = more comfortable). Decays over time. */
    public static int getComfort(final Mannequin npc) {
        return getTag(npc).getIntOr(TAG_COMFORT, 20);
    }

    /** Sets the NPC's comfort need. */
    public static void setComfort(final Mannequin npc, final int comfort) {
        final CompoundTag tag = getTag(npc);
        tag.putInt(TAG_COMFORT, Math.max(0, Math.min(20, comfort)));
        setTag(npc, tag);
    }

    /** Returns the NPC's social need (0-20; higher = more socially satisfied). Decays over time. */
    public static int getSocial(final Mannequin npc) {
        return getTag(npc).getIntOr(TAG_SOCIAL, 20);
    }

    /** Sets the NPC's social need. */
    public static void setSocial(final Mannequin npc, final int social) {
        final CompoundTag tag = getTag(npc);
        tag.putInt(TAG_SOCIAL, Math.max(0, Math.min(20, social)));
        setTag(npc, tag);
    }

    // ---- Designated food item ----

    /** Returns the registry id of the NPC's designated food item, or null if none is set. */
    public static String getFoodItem(final Mannequin npc) {
        final String food = getTag(npc).getStringOr(TAG_FOOD_ITEM, "");
        return food.isEmpty() ? null : food;
    }

    /** Designates the NPC's food item by registry id (e.g. "minecraft:bread"). Pass null/empty to clear. */
    public static void setFoodItem(final Mannequin npc, final String itemId) {
        final CompoundTag tag = getTag(npc);
        if (itemId == null || itemId.isEmpty()) {
            tag.remove(TAG_FOOD_ITEM);
        } else {
            tag.putString(TAG_FOOD_ITEM, itemId);
        }
        setTag(npc, tag);
    }

    // ---- Spawn point ----

    public static BlockPos getSpawnPoint(final Mannequin npc) {
        final CompoundTag tag = getTag(npc);
        if (tag.contains(TAG_SPAWN_X)) {
            return new BlockPos(tag.getIntOr(TAG_SPAWN_X, 0), tag.getIntOr(TAG_SPAWN_Y, 0), tag.getIntOr(TAG_SPAWN_Z, 0));
        }
        return null;
    }

    public static void setSpawnPoint(final Mannequin npc, final BlockPos pos) {
        final CompoundTag tag = getTag(npc);
        tag.putInt(TAG_SPAWN_X, pos.getX());
        tag.putInt(TAG_SPAWN_Y, pos.getY());
        tag.putInt(TAG_SPAWN_Z, pos.getZ());
        setTag(npc, tag);
    }

    // ---- Home & bed (persistent "where I live" memory) ----

    /** Returns the NPC's remembered home position, or null if it hasn't recorded one. */
    public static BlockPos getHome(final Mannequin npc) {
        final CompoundTag tag = getTag(npc);
        if (tag.contains(TAG_HOME_X)) {
            return new BlockPos(tag.getIntOr(TAG_HOME_X, 0), tag.getIntOr(TAG_HOME_Y, 0), tag.getIntOr(TAG_HOME_Z, 0));
        }
        return null;
    }

    /** Records the NPC's home position (the house it built). */
    public static void setHome(final Mannequin npc, final BlockPos pos) {
        final CompoundTag tag = getTag(npc);
        tag.putInt(TAG_HOME_X, pos.getX());
        tag.putInt(TAG_HOME_Y, pos.getY());
        tag.putInt(TAG_HOME_Z, pos.getZ());
        setTag(npc, tag);
    }

    /** Returns the NPC's remembered bed position, or null if it hasn't recorded one. */
    public static BlockPos getBed(final Mannequin npc) {
        final CompoundTag tag = getTag(npc);
        if (tag.contains(TAG_BED_X)) {
            return new BlockPos(tag.getIntOr(TAG_BED_X, 0), tag.getIntOr(TAG_BED_Y, 0), tag.getIntOr(TAG_BED_Z, 0));
        }
        return null;
    }

    /** Records the NPC's bed position (so it can always find its way back to sleep). */
    public static void setBed(final Mannequin npc, final BlockPos pos) {
        final CompoundTag tag = getTag(npc);
        tag.putInt(TAG_BED_X, pos.getX());
        tag.putInt(TAG_BED_Y, pos.getY());
        tag.putInt(TAG_BED_Z, pos.getZ());
        setTag(npc, tag);
    }

    // ---- Inventory ----

    /** Returns the item in the given inventory slot, or ItemStack.EMPTY. */
    public static ItemStack getItem(final Mannequin npc, final int slot) {
        final ListTag items = getTag(npc).getListOrEmpty(TAG_INVENTORY);
        for (final Tag itemTag : items) {
            if (itemTag instanceof CompoundTag compound && compound.getIntOr("Slot", -1) == slot) {
                return compound.read("Item", ItemStack.CODEC).orElse(ItemStack.EMPTY);
            }
        }
        return ItemStack.EMPTY;
    }

    /**
     * Adds an item stack to the NPC's inventory, merging into existing stacks where possible and
     * filling empty slots. Returns the number of items that did NOT fit (0 = everything fit).
     */
    public static int addItem(final Mannequin npc, final ItemStack stack) {
        ItemStack remaining = stack.copy();
        if (remaining.isEmpty()) {
            return 0;
        }

        // First pass: merge into existing stacks of the same item.
        for (int slot = 0; slot < INVENTORY_SIZE && !remaining.isEmpty(); slot++) {
            final ItemStack existing = getItem(npc, slot);
            if (existing.isEmpty() || !ItemStack.isSameItem(existing, remaining)) {
                continue;
            }
            final int space = existing.getMaxStackSize() - existing.getCount();
            if (space <= 0) {
                continue;
            }
            final int toAdd = Math.min(space, remaining.getCount());
            existing.setCount(existing.getCount() + toAdd);
            remaining.shrink(toAdd);
            setItem(npc, slot, existing);
        }

        // Second pass: fill empty slots.
        for (int slot = 0; slot < INVENTORY_SIZE && !remaining.isEmpty(); slot++) {
            if (getItem(npc, slot).isEmpty()) {
                final int toAdd = Math.min(remaining.getMaxStackSize(), remaining.getCount());
                final ItemStack placed = remaining.copyWithCount(toAdd);
                setItem(npc, slot, placed);
                remaining.shrink(toAdd);
            }
        }

        return remaining.getCount();
    }

    /** Sets the item in the given inventory slot. */
    public static void setItem(final Mannequin npc, final int slot, final ItemStack stack) {
        final CompoundTag tag = getTag(npc);
        ListTag items = tag.getListOrEmpty(TAG_INVENTORY);

        // Remove any existing entry for this slot.
        for (int i = items.size() - 1; i >= 0; i--) {
            if (items.get(i) instanceof CompoundTag compound && compound.getIntOr("Slot", -1) == slot) {
                items.remove(i);
            }
        }

        if (!stack.isEmpty()) {
            final CompoundTag itemTag = new CompoundTag();
            itemTag.putInt("Slot", slot);
            itemTag.store("Item", ItemStack.CODEC, stack);
            items.add(itemTag);
        }

        tag.put(TAG_INVENTORY, items);
        setTag(npc, tag);
    }
}