# Architecture

## Overview

The mod spawns **player-skinned NPCs** and drives their movement each server tick. It is designed
as a foundation for a future LLM-controlled "AI Player", so the behavior layer is intentionally
decoupled from the entity/spawn layer.

## Why Vanilla Mannequin (not a custom EntityType)

The first design attempt registered a custom `EntityType<PlayerNpcEntity>` extending the vanilla
`Mannequin`. This ran into two hard problems in Minecraft 26.4:

1. **Constructor generics.** `Mannequin`'s public constructor takes `EntityType<Mannequin>`
   (invariant), so a subclass with its own `EntityType<PlayerNpcEntity>` cannot call it without an
   unchecked cast. The vanilla pattern (`Chicken`, etc.) uses `EntityType<? extends Subclass>`,
   but `Mannequin` does not follow that pattern.

2. **Rendering dispatch.** `EntityRenderDispatcher.getRenderer()` decides the renderer via
   `instanceof` pattern matching:
   ```java
   case AbstractClientPlayer player -> ... playerRenderers ...
   case ClientMannequin mannequin  -> ... mannequinRenderers ...
   default -> renderers.get(entity.getType());
   ```
   A custom `EntityType` that is not a `ClientMannequin` falls through to the generic renderer map,
   which has no player-model renderer registered for it. Making a custom entity render with the
   player model would require registering a custom `EntityRenderer` and implementing
   `ClientAvatarEntity` — significant extra complexity.

**Decision:** Use the vanilla `Mannequin` entity directly. It already:
- Renders with the full player model (client auto-creates `ClientMannequin`)
- Supports a synced skin profile (`DataComponents.PROFILE`)
- Saves/loads position, skin, pose, and custom name to the world

Behavior is layered on top via an in-memory state map + tick event, which keeps the mod simple and
avoids fighting the rendering pipeline.

## Components

### `AIPlayerMod` (entry point)
- Registers the tick listener and the command tree in its constructor via `FMLJavaModLoadingContext`.

### `NpcManager`
- Holds `STATES: Map<UUID, NpcState>` — per-NPC behavior state.
- `NpcState` fields: `behavior`, `radius`, `jumping`, `anchor` (Vec3), `tick` (counter).
- `spawnNpc(...)` — creates a `Mannequin`, sets profile/name/position, adds it to the level, and
  registers state. Returns `null` if `addFreshEntity` fails.
- `onServerTick(TickEvent.ServerTickEvent.Pre)` — iterates all loaded levels' entities; for each
  `Mannequin` with tracked state, advances `tick` and runs the behavior.
- Behaviors:
  - `tickJumpInCircles` — moves along a circle around `anchor` using trig; faces direction of
    travel; calls `jumpFromGround()` when `jumping` and on ground.
  - `tickWander` — every 40 ticks, with 1/3 chance, picks a random yaw and moves.

### `NpcCommand`
- Registers the `/ai-player` command tree on `RegisterCommandsEvent`.
- Uses 26.4's wrapper argument types (`StringArgument.word()`, `IntegerArgument.integer(...)`) —
  **not** raw brigadier types (`StringArgumentType`), which crash the new `SerializableArgument`
  command system.
- Skin resolution: `server.services().profileResolver().fetchByName(name)` → resolved profile,
  else executing player's profile, else `ResolvableProfile.createUnresolved(name)`.

## Key 26.4 API Notes (verified against decompiled sources)

- `Entity.setComponent(DataComponents.PROFILE, profile)` → calls `applyImplicitComponent`, which
  `Mannequin` overrides to set the synced profile. This is the public way to set an NPC's skin.
- `Entity.discard()` → `remove(DISCARDED)` → `setRemoved` → `levelCallback.onRemove` → frees the
  UUID from `PersistentEntitySectionManager.knownUuids`.
- Each `new Mannequin(...)` gets a fresh random UUID (`Mth.createInsecureUUID`).
- `Level.getEntity(UUID)` returns the entity if loaded, else null.
- `ServerLevel.getAllEntities()` iterates all entities in a level.
- Forge event bus (7.x): use `SomeEvent.BUS.addListener(...)` or `@SubscribeEvent` from
  `net.minecraftforge.eventbus.api.listener.SubscribeEvent`.

## Persistence

Entities are stored in a **separate `entities/` region storage**, not the chunk (blocks) file.
Vanilla removes a discarded entity from memory but does not re-write the entity region file until the
next entity save. To make removals (and spawns) persist immediately, `NpcManager.forceSave(...)` calls
`ServerLevel.save(null, true, false)` with `flush=true`, which triggers `entityManager.saveAll()` and
flushes the entity region files to disk. See [TROUBLESHOOTING.md](./TROUBLESHOOTING.md) for the full
explanation.

## Chunk Loading

Each spawned NPC force-loads a radius of **10 chunks** around its position using a `FORCED` ticket
(`TicketType.FORCED`). This keeps the NPC's chunks loaded and the NPC ticking even when no player is
nearby. The ticket is added on spawn and removed on `/ai-player remove`. The radius is controlled by
`NpcManager.CHUNK_LOADER_RADIUS`.

## Player-like Survival Mechanics

The NPC behaves like a player, driven by `NpcManager.tickSurvival(...)` on each server tick:

- **Hunger** drains over time; regenerates health when well-fed; deals starvation damage when empty.
- **Death & respawn:** on death in non-hardcore worlds, the dead entity is discarded and a fresh NPC
  is spawned at its spawn point (or the world spawn), carrying over hunger and inventory. In
  hardcore worlds the NPC is not respawned.
- **Inventory & hunger & spawn point** are persisted in the entity's `CUSTOM_DATA` component
  (`DataComponents.CUSTOM_DATA`), which Minecraft saves/loads automatically with the entity. See
  `NpcData` for the read/write helpers. Items are serialized with `ItemStack.CODEC` into a `ListTag`.
- **Readable JSON mirror:** `NpcFileStorage` additionally writes each NPC's state to a dedicated,
  human-readable folder inside the world save: `AI-player/<uuid>/data.json` (hunger, spawn point,
  and inventory items as `{id, count, slot}` entries). This is a *mirror* for browsing/editing —
  the `CUSTOM_DATA` on the entity remains the source of truth that the game loads. The JSON is
  written on spawn, on item pickup, on feeding, periodically while ticking, and on respawn; it is
  deleted when the NPC is removed.
- **Item pickup:** `NpcManager.pickUpNearbyItems(...)` runs every 10 ticks and pulls nearby
  `ItemEntity` drops (within ~1 block) into the NPC's inventory via `NpcData.addItem(...)`, which
  merges stacks and fills empty slots. Vanilla item pickup only works for `Player` entities
  (`ItemEntity.playerTouch`), so this is implemented manually for the Mannequin-based NPC.

> Why vanilla Mannequin (not a subclass): a custom `EntityType` subclass does not automatically get
> player-model rendering (the render dispatcher matches `ClientMannequin` by `instanceof`), and the
> `dead` flag on `LivingEntity` cannot be reset from outside the class. Using the vanilla Mannequin
> keeps rendering working out of the box; respawn is implemented by discarding the dead entity and
> spawning a fresh one rather than reviving it in place.

The NPC **behavior state** (behavior type, radius, jumping) is still **not** persisted — it lives in
the in-memory `STATES` map. On world reload, the mannequin and its skin survive, but behavior
resets to idle. Persisting behavior would require a custom `DataComponent`, a Forge capability with
NBT serialization, or a `SavedData` file — deferred for now.

## Known Limitations

1. **Behavior state is not persisted.** It lives in `STATES` (in-memory). On world reload, the
   mannequin entity and its skin survive, but behavior resets. Fixing this requires either a custom
   `DataComponent`, a Forge capability with NBT serialization, or a `SavedData` file — all deferred.

2. **No spawn item/egg.** NPCs can only be created via command currently.

3. **Single behavior at a time.** The state machine supports one behavior per NPC.

## Future: LLM Integration Path

The behavior layer (`NpcManager` tick methods) is the natural seam for LLM control:
- An external LLM service could issue high-level intents (e.g. "walk to player", "dance", "mine
  this block").
- These would map to behavior states or a new command-driven action queue.
- The `NpcState` struct could be extended with a goal/queue field.
- Networking (server → LLM service and back) would be the main new component.

This is intentionally **not implemented yet** — the current focus is the NPC foundation and
debugging.