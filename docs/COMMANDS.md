# Command Reference

All commands use the `/ai-player` prefix. Most commands operate on **the NPC you are looking at**
(crosshair must be on the NPC), except `spawn`, `list`, and `spectate`.

## spawn

```
/ai-player spawn <name>
```

Spawns a player-skinned NPC in front of you.

- `<name>` is used to look up a real player's skin via Mojang's profile service.
- If the name resolves to a real player, the NPC gets **that player's skin**.
- Otherwise it falls back to **your** skin (if run by a player), or an unresolved name-based profile.
- The NPC is given the custom name `<name>` and a visible nametag.

**Examples:**
```
/ai-player spawn Steve
/ai-player spawn Notch
```

## setbehavior

```
/ai-player setbehavior <behavior>
```

Sets the behavior of the NPC you are looking at.

| Behavior | Description |
|---|---|
| `idle` | Stand still (default) |
| `jump_in_circles` | Walk in a circle around a fixed anchor point; optionally jump |
| `wander` | Randomly wander around |

**Examples:**
```
/ai-player setbehavior jump_in_circles
/ai-player setbehavior wander
/ai-player setbehavior idle
```

## setradius

```
/ai-player setradius <radius>
```

Sets the circle radius (in blocks) for `jump_in_circles`. Range: 1–64. Default: 5.

```
/ai-player setradius 10
```

## setjump

```
/ai-player setjump <true|false>
```

Toggles jumping while the NPC is in `jump_in_circles` mode. Accepts `true`/`yes`/`1` or anything else for false.

```
/ai-player setjump true
```

## skin

```
/ai-player skin <name>
```

Changes the skin of the NPC you are looking at to `<name>`'s skin (resolved via Mojang's profile
service; falls back to an unresolved name-based profile).

```
/ai-player skin Dream
```

## feed

```
/ai-player feed
```

Feeds the NPC you are looking at, restoring its hunger to full (20).

## inventory

```
/ai-player inventory
```

Opens the NPC you are looking at's inventory (36 slots, survival-style) as a container UI.

> Note: the inventory UI is currently read-only for persistence — items you move in/out are not
> written back to the NPC's saved inventory yet. This is a known limitation being addressed.

## remove

```
/ai-player remove
```

Removes the NPC you are looking at (deletes it from the world and clears its state).

## list

```
/ai-player list
```

Reports the number of currently active (tracked) NPCs.

## spectate

```
/ai-player spectate <npc>
/ai-player spectate stop
```

Follow a named AI Player or its UUID with the camera. The left panel shows the latest turn task,
goals, and state. Use the arrow keys to switch the right panel between latest perception and
timestamped actions, the live color-coded 11x11 walk grid, and the cached explored-lattice coordinates.
Live state/perception snapshots refresh only
when changed, at most every five seconds; action events appear as they happen. It reports observable
activity, not private model reasoning. The grid labels common local block materials with a dynamic
symbol palette (up to 32 active) and shows each symbol's block name and tags. Its X/Z cells report
the nearest visible walkable surface within 11 blocks above or below the NPC, not every block in a
full 3D volume. The explored-lattice page shows cached exact coordinates from confirmed 11x11 scans;
it is runtime-only, shared only by NPCs in the same chunk, and trimmed beyond an eight-chunk radius.
This command requires permission to use cheats.

Use `/ai-player spectate stop` to return to the position and dimension you were in before spectating.

---

## Typical Session

```
/ai-player spawn Steve          # spawn an NPC with Steve's skin
/ai-player setbehavior jump_in_circles
/ai-player setjump true
/ai-player setradius 8
# ...watch it hop in circles...
/ai-player feed                 # feed it when hungry
/ai-player inventory            # open its inventory
/ai-player remove               # clean up
```

## Player-like Survival Mechanics

The NPC behaves like a player in several ways:

- **Hunger:** drains slowly over time. When well-fed (hunger >= 18) it regenerates health; when
  empty it takes starvation damage. Use `/ai-player feed` to restore hunger.
- **Death & respawn:** the NPC can die like a player. In **non-hardcore** worlds it respawns at its
  spawn point (the location where it was spawned, or the world spawn), carrying over its inventory
  and hunger. In **hardcore** worlds, once it dies it is gone for good.
- **Inventory:** each NPC has its own 36-slot inventory that persists with the entity (stored in the
  entity's `CUSTOM_DATA`, which Minecraft saves/loads automatically).
- **Readable data folder:** each NPC's state is also mirrored to a readable JSON file at
  `<world>/AI-player/<uuid>/data.json` (hunger, spawn point, inventory). The entity's `CUSTOM_DATA`
  remains the source of truth; the JSON folder is for browsing/editing.
- **Item pickup:** the NPC automatically picks up nearby dropped items into its inventory (within
  about 1 block), merging stacks and filling empty slots. Items that don't fit stay on the ground.
- **Chunk loading:** each NPC force-loads a radius of 10 chunks around itself so it stays active.

## Notes & Limitations

- **Behavior does not persist** across world reloads. The NPC entity (and its skin, hunger,
  inventory, and spawn point) is saved, but the behavior state (jump in circles, etc.) lives in
  memory and resets. Re-apply `setbehavior` after reloading.
- **Inventory UI is read-only for now** — items moved in/out of the `/ai-player inventory` UI are
  not yet written back to the NPC's saved inventory.
- Skin lookup requires an internet connection and works for real (non-pirated) player names.
- Commands that target "the NPC you are looking at" require your crosshair to be on the NPC.