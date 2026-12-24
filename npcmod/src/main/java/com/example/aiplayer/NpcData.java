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
    private static final String TAG_BUILD_SITE_X = "NpcBuildSiteX";
    private static final String TAG_BUILD_SITE_Y = "NpcBuildSiteY";
    private static final String TAG_BUILD_SITE_Z = "NpcBuildSiteZ";
    private static final String TAG_BED_X = "NpcBedX";
    private static final String TAG_GOAL = "NpcGoal";
    private static final String TAG_BED_Y = "NpcBedY";
    private static final String TAG_AUTONOMOUS = "NpcAutonomous";
    private static final String TAG_SKILLS = "NpcSkills";
    private static final String TAG_BED_Z = "NpcBedZ";
    // Designated activity spots the NPC remembers and travels to (farm plot, tree grove, fishing spot).
    private static final String TAG_SPOT_FARM = "NpcSpotFarm";
    private static final String TAG_SPOT_TREE = "NpcSpotTree";
    private static final String TAG_SPOT_FISH = "NpcSpotFish";
    // The role this NPC agreed to take during the group huddle (e.g. "builder", "farmer").
    private static final String TAG_ROLE = "NpcRole";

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

    // ---- Autonomy (persisted per-NPC so it survives a world reload) ----

    /** Returns whether the NPC has autonomy enabled (persisted across reloads). Defaults to true so freshly spawned NPCs are active without extra commands. */
    public static boolean getAutonomous(final Mannequin npc) {
        return getTag(npc).getBooleanOr(TAG_AUTONOMOUS, true);
    }

    /** Sets whether the NPC has autonomy enabled (persisted across reloads). */
    public static void setAutonomous(final Mannequin npc, final boolean autonomous) {
        final CompoundTag tag = getTag(npc);
        tag.putBoolean(TAG_AUTONOMOUS, autonomous);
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

    // ---- Mood (derived from needs; colors behavior and speech) ----

    /**
     * Computes the NPC's current mood from its needs and health. This is a lightweight emotional state
     * that colors how the NPC acts and talks — it's derived (not stored), so it always reflects the
     * NPC's actual condition. Returns a short mood label plus a description for the agent prompt.
     */
    public static String describeMood(final Mannequin npc) {
        final int hunger = getHunger(npc);
        final int comfort = getComfort(npc);
        final int social = getSocial(npc);
        final float healthRatio = npc.getMaxHealth() > 0 ? npc.getHealth() / npc.getMaxHealth() : 1.0F;

        // Any need critically low, or badly hurt -> distressed.
        if (hunger <= 4 || comfort <= 4 || social <= 4 || healthRatio < 0.35F) {
            if (healthRatio < 0.35F) {
                return "feeling weak and hurt — you're struggling to stay on your feet";
            }
            if (hunger <= 4) {
                return "feeling starving and desperate — your stomach is aching";
            }
            if (comfort <= 4) {
                return "feeling exhausted and worn out — you're desperate for rest";
            }
            return "feeling lonely and down — you could really use some company";
        }

        // Everything is high -> joyful/content.
        if (hunger >= 16 && comfort >= 16 && social >= 16 && healthRatio > 0.85F) {
            return "feeling joyful and content — things are good and you're in a great mood";
        }

        // Mixed: some needs met, one or two lacking -> uneasy.
        if (hunger < 10 || comfort < 10 || social < 10) {
            return "feeling a bit off — something's bothering you (you're a little hungry, tired, or lonely)";
        }

        // Default: steady.
        return "feeling steady and okay — nothing's wrong, you're in a calm mood";
    }

    // ---- Long-term goal (a direction above short-term plans) ----

    /** Returns the NPC's current long-term goal, or null if it hasn't set one. */
    public static String getGoal(final Mannequin npc) {
        final String goal = getTag(npc).getStringOr(TAG_GOAL, "");
        return goal.isEmpty() ? null : goal;
    }

    /** Sets the NPC's long-term goal (e.g. "build a castle", "become the best blacksmith"). */
    public static void setGoal(final Mannequin npc, final String goal) {
        final CompoundTag tag = getTag(npc);
        if (goal == null || goal.isEmpty()) {
            tag.remove(TAG_GOAL);
        } else {
            tag.putString(TAG_GOAL, goal);
        }
        setTag(npc, tag);
    }

    // ---- Skills (proficiency that improves with practice) ----

    /** The skill names the NPC can improve. */
    public static final String SKILL_MINING = "mining";
    public static final String SKILL_BUILDING = "building";
    public static final String SKILL_COMBAT = "combat";
    public static final String SKILL_FISHING = "fishing";
    public static final String SKILL_CRAFTING = "crafting";
    public static final String SKILL_FARMING = "farming";

    /** Returns the NPC's level in the given skill (0 if never practiced). */
    public static int getSkillLevel(final Mannequin npc, final String skill) {
        final ListTag skills = getTag(npc).getListOrEmpty(TAG_SKILLS);
        for (final Tag entry : skills) {
            if (entry instanceof CompoundTag compound && skill.equals(compound.getStringOr("skill", ""))) {
                return compound.getIntOr("level", 0);
            }
        }
        return 0;
    }

    /**
     * Adds experience to the given skill and levels it up when enough experience has accumulated
     * (each level costs a bit more than the last). Returns the new level.
     */
    public static int addSkillXp(final Mannequin npc, final String skill, final int xp) {
        final CompoundTag tag = getTag(npc);
        ListTag skills = tag.getListOrEmpty(TAG_SKILLS);
        CompoundTag entry = null;
        for (final Tag t : skills) {
            if (t instanceof CompoundTag compound && skill.equals(compound.getStringOr("skill", ""))) {
                entry = compound;
                break;
            }
        }
        if (entry == null) {
            entry = new CompoundTag();
            entry.putString("skill", skill);
            entry.putInt("xp", 0);
            entry.putInt("level", 0);
            skills.add(entry);
        }
        int newXp = entry.getIntOr("xp", 0) + xp;
        int level = entry.getIntOr("level", 0);
        // Each level requires 100 + (level * 50) xp.
        while (newXp >= 100 + (level * 50)) {
            newXp -= (100 + (level * 50));
            level++;
        }
        entry.putInt("xp", newXp);
        entry.putInt("level", level);
        tag.put(TAG_SKILLS, skills);
        setTag(npc, tag);
        return level;
    }

    /** Returns a short description of the NPC's skills, for the agent prompt. */
    public static String describeSkills(final Mannequin npc) {
        final StringBuilder sb = new StringBuilder();
        sb.append("mining ").append(getSkillLevel(npc, SKILL_MINING))
            .append(", building ").append(getSkillLevel(npc, SKILL_BUILDING))
            .append(", combat ").append(getSkillLevel(npc, SKILL_COMBAT))
            .append(", fishing ").append(getSkillLevel(npc, SKILL_FISHING))
            .append(", crafting ").append(getSkillLevel(npc, SKILL_CRAFTING));
        return sb.toString();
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

    // ---- Active building site (prevents building a new shelter while one is in progress) ----
    // Once the NPC starts building a shelter, that site becomes its destination. It can't start a
    // NEW shelter unless it abandons the current one — preventing "build here, actually build there"
    // confusion and stray structures.

    /** Returns the NPC's active building-site position, or null if it isn't building anything. */
    public static BlockPos getBuildingSite(final Mannequin npc) {
        final CompoundTag tag = getTag(npc);
        if (tag.contains(TAG_BUILD_SITE_X)) {
            return new BlockPos(tag.getIntOr(TAG_BUILD_SITE_X, 0), tag.getIntOr(TAG_BUILD_SITE_Y, 0),
                tag.getIntOr(TAG_BUILD_SITE_Z, 0));
        }
        return null;
    }

    /** Records (or clears, if pos is null) the NPC's active building site. */
    public static void setBuildingSite(final Mannequin npc, final BlockPos pos) {
        final CompoundTag tag = getTag(npc);
        if (pos == null) {
            tag.remove(TAG_BUILD_SITE_X);
            tag.remove(TAG_BUILD_SITE_Y);
            tag.remove(TAG_BUILD_SITE_Z);
        } else {
            tag.putInt(TAG_BUILD_SITE_X, pos.getX());
            tag.putInt(TAG_BUILD_SITE_Y, pos.getY());
            tag.putInt(TAG_BUILD_SITE_Z, pos.getZ());
        }
        setTag(npc, tag);
    }

    // ---- Designated activity spots (farm plot, tree grove, fishing spot) ----
    // These are remembered per-NPC so the NPC can travel back to a place it designated for a
    // specific activity (farming, tree farming, fishing) instead of doing it wherever it wanders.

    /** Returns the NPC's designated farm-plot position, or null if it hasn't set one. */
    public static BlockPos getSpotFarm(final Mannequin npc) {
        return readSpot(getTag(npc), TAG_SPOT_FARM);
    }

    /** Records (or clears, if pos is null) the NPC's designated farm plot. */
    public static void setSpotFarm(final Mannequin npc, final BlockPos pos) {
        writeSpot(npc, TAG_SPOT_FARM, pos);
    }

    /** Returns the NPC's designated tree-grove position, or null if it hasn't set one. */
    public static BlockPos getSpotTree(final Mannequin npc) {
        return readSpot(getTag(npc), TAG_SPOT_TREE);
    }

    /** Records (or clears, if pos is null) the NPC's designated tree grove. */
    public static void setSpotTree(final Mannequin npc, final BlockPos pos) {
        writeSpot(npc, TAG_SPOT_TREE, pos);
    }

    /** Returns the NPC's designated fishing-spot position, or null if it hasn't set one. */
    public static BlockPos getSpotFish(final Mannequin npc) {
        return readSpot(getTag(npc), TAG_SPOT_FISH);
    }

    /** Records (or clears, if pos is null) the NPC's designated fishing spot. */
    public static void setSpotFish(final Mannequin npc, final BlockPos pos) {
        writeSpot(npc, TAG_SPOT_FISH, pos);
    }

    // ---- Group-huddle role ----
    // The role an NPC agreed to take when the crew planned together at world start (e.g. "builder",
    // "farmer", "gatherer"). It's a soft suggestion the NPC's turns lean toward, not a hard lock.

    /** Returns the NPC's agreed group role, or an empty string if it has none. */
    public static String getRole(final Mannequin npc) {
        return getTag(npc).getStringOr(TAG_ROLE, "");
    }

    /** Sets (or clears, if role is null/empty) the NPC's agreed group role. */
    public static void setRole(final Mannequin npc, final String role) {
        final CompoundTag tag = getTag(npc);
        if (role == null || role.isEmpty()) {
            tag.remove(TAG_ROLE);
        } else {
            tag.putString(TAG_ROLE, role);
        }
        setTag(npc, tag);
    }

    /** Reads an XYZ spot from a tag triple, or null if not present. */
    private static BlockPos readSpot(final CompoundTag tag, final String key) {
        if (tag.contains(key)) {
            return new BlockPos(tag.getIntOr(key + "X", 0), tag.getIntOr(key + "Y", 0), tag.getIntOr(key + "Z", 0));
        }
        return null;
    }

    /** Writes an XYZ spot (or removes it if pos is null) using a key triple. */
    private static void writeSpot(final Mannequin npc, final String key, final BlockPos pos) {
        final CompoundTag tag = getTag(npc);
        if (pos == null) {
            tag.remove(key + "X");
            tag.remove(key + "Y");
            tag.remove(key + "Z");
        } else {
            tag.putInt(key + "X", pos.getX());
            tag.putInt(key + "Y", pos.getY());
            tag.putInt(key + "Z", pos.getZ());
        }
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

    /** Counts the non-empty inventory slots (used by plan verification and the reconciler). */
    public static int countItems(final Mannequin npc) {
        int count = 0;
        for (int slot = 0; slot < INVENTORY_SIZE; slot++) {
            if (!getItem(npc, slot).isEmpty()) {
                count++;
            }
        }
        return count;
    }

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