# Troubleshooting & Debug Log

A running log of issues encountered and how they were resolved. Useful for future debugging.

## Environment Setup

### "Unable to locate a Java Runtime" when running the Forge installer
**Cause:** Java 25 was installed via Homebrew but is "keg-only" (not linked into the system JVM
directory), so macOS couldn't find it.

**Fix:**
```bash
sudo ln -sfn /opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk /Library/Java/JavaVirtualMachines/openjdk-25.jdk
```

## Build Issues

### Empty jar (no .class files) after `./gradlew build`
**Symptom:** `build/libs/aiplayer-1.0.0.jar` is ~1.5 KB and contains only resources, no classes.

**Cause:** `net.minecraftforge.gradle.merge-source-sets=true` in `gradle.properties` caused the
`jar` task to package from the wrong output directory and delete the compiled classes.

**Fix:** Set `net.minecraftforge.gradle.merge-source-sets=false` in `gradle.properties`, then
`./gradlew clean build`.

**Prevention:** Always run `clean build` (not just `build`) to avoid stale/merged output.

## Runtime Issues

### Crash on world creation: `UnsupportedOperationException: Invalid argument type: string()`
**Cause:** Minecraft 26.4 introduced a new `SerializableArgument` command system. Raw brigadier
argument types (`StringArgumentType.word()`, `IntegerArgumentType.integer()`) are rejected when the
command tree is built for suggestions.

**Fix:** Use the vanilla wrapper types instead:
- `StringArgumentType.word()` → `StringArgument.word()`
- `IntegerArgumentType.integer(min, max)` → `IntegerArgument.integer(min, max)`
- `StringArgumentType.getString(ctx, name)` → `StringArgument.getString(ctx, name)`
- `IntegerArgumentType.getInteger(ctx, name)` → `IntegerArgument.getInteger(ctx, name)`

### Remove → cannot re-add NPC
**Cause:** The mod gave no feedback when `addFreshEntity` failed, and orphaned state could linger.

**Fix:**
- `spawnNpc` now returns `null` on failure and the command reports "Failed to spawn NPC".
- Stale state for a UUID is cleared before re-registering.
- Added `/ai-player list` to inspect active NPC count.

Note: vanilla frees the UUID on `discard()` (via `PersistentEntitySectionManager.knownUuids`), and
each spawn generates a fresh random UUID, so UUID collisions are not the root cause.

### NPCs reappear after removing them and rejoining the world
**Cause:** Entities are stored in a **separate `entities/` region storage** (not the chunk file).
Vanilla removes a discarded entity from *memory* (the `EntitySection`), but the `entities/` region
file is only re-written when `PersistentEntitySectionManager` saves — which happens on world save /
periodic autosave, not immediately on `discard()`. If the world is reloaded before that save runs
(or the save doesn't cover the chunk), the old entity data persists and the NPC reappears.

**Fix:** After `discard()` (and after `spawn`), call `ServerLevel.save(null, true, false)` with
`flush=true`. This triggers `entityManager.saveAll()`, which re-writes the entity region files for
all loaded chunks AND flushes them to disk — persisting the removal (or the new NPC) immediately.

```java
// NpcManager.forceSave(ServerLevel)
level.save(null, true, false); // flush=true -> entityManager.saveAll() + flush to disk
```

**Why `flush=true` matters:** With `flush=false`, `entityManager.autoSave()` only *schedules* the
entity writes (they go into `pendingWrites` and are processed asynchronously). The data may not reach
disk before the world is reloaded. `flush=true` runs `saveAll()`, which loops through all chunks,
calls `permanentStorage.flush(false)` to process pending writes, and finally `permanentStorage.flush(true)`
to guarantee everything is on disk.

**Key 26.4 facts verified:**
- Entities live in a separate region storage at `<world>/entities/r.<x>.<z>.mca`
  (`ServerLevel` constructs `EntityStorage` with `...resolve("entities")`).
- `RemovalReason.DISCARDED` has `shouldSave() == false`, and `onRemove` removes the entity from its
  `EntitySection` — so the in-memory state is correct; only the on-disk entity file is stale.
- `ChunkMap.save` / `SerializableChunkData.write` only writes the `entities` field for `PROTOCHUNK`,
  so the chunk (blocks) file is NOT the entity source — the `entities/` region file is.
- `ServerLevel.save(listener, flush, noSave)` with `flush=false` calls `entityManager.autoSave()`,
  which saves all loaded chunks' entities. `entityManager` is private, so this public `save` is the
  accessible way to trigger an entity save.

### Chunk loader for NPCs
Each spawned NPC force-loads a **radius of 10 chunks** around its position using a `FORCED` ticket
(`TicketType.FORCED`, flags=15: persist+load+simulate+keep-dimension-active, no timeout). This keeps
the NPC's chunks loaded and the NPC ticking even with no player nearby. The ticket is removed when
the NPC is removed.

```java
// NpcManager.loadChunksForNpc / unloadChunksForNpc
ChunkPos chunkPos = ChunkPos.containing(mannequin.blockPosition());
serverLevel.getChunkSource().addTicketWithRadius(TicketType.FORCED, chunkPos, CHUNK_LOADER_RADIUS);
```

## Debug Commands

- `/ai-player list` — count of active tracked NPCs.
- Check `~/Library/Application Support/minecraft/logs/latest.log` for stack traces.
- Check `~/Library/Application Support/minecraft/crash-reports/` for crash dumps.

## Useful Paths

| What | Path |
|---|---|
| Mod source | `npcmod/src/main/java/com/example/aiplayer/` |
| Built jar | `npcmod/build/libs/aiplayer-1.0.0.jar` |
| Installed mod | `~/Library/Application Support/minecraft/mods/` |
| Game logs | `~/Library/Application Support/minecraft/logs/` |
| Screenshots | `~/Library/Application Support/minecraft/screenshots/` |
| Decompiled MC sources | `mcsrc/` |
| Decompiled Forge sources | `forgsrc/` |