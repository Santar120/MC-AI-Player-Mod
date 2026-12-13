# AI Player — Minecraft Mod

A custom Forge mod for Minecraft 26.4 that spawns player-skinned NPCs and drives their behavior. Built as the foundation for a future "AI Player" project where an LLM may eventually control in-game behavior.

## Current Status

- **Minecraft version:** 26.4 (latest release, as of Dec 2026)
- **Mod loader:** Forge 67.0.4
- **Java:** 25
- **Mod ID:** `aiplayer`
- **Command:** `/ai-player`

## Quick Start

### Install
1. Install Forge 26.4 (run `forge-26.4-67.0.4-installer.jar`, choose "Install client")
2. Copy `npcmod/build/libs/aiplayer-1.0.0.jar` into `~/Library/Application Support/minecraft/mods/`
3. Launch Minecraft with the **forge** profile

### Commands
See [COMMANDS.md](./COMMANDS.md) for the full command reference.

```
/ai-player spawn Steve
/ai-player setbehavior jump_in_circles
/ai-player setjump true
```

## Project Layout

```
AI Player Minecraft/
├── npcmod/                  # The Forge mod (Gradle project)
│   ├── build.gradle         # ForgeGradle build config
│   ├── gradle.properties    # Build settings (Java 25, merge-source-sets=false)
│   ├── src/main/java/com/example/aiplayer/
│   │   ├── AIPlayerMod.java   # Mod entry point
│   │   ├── NpcManager.java    # NPC state + tick-driven behaviors
│   │   └── NpcCommand.java    # /ai-player command tree
│   └── src/main/resources/META-INF/mods.toml
├── docs/                    # This documentation
├── mdk/                     # Forge MDK (reference, downloaded)
├── mcsrc/                   # Decompiled Minecraft 26.4 sources (for API reference)
├── forgsrc/                 # Decompiled Forge 26.4 sources (for API reference)
└── forge-src.zip / mdk.zip  # Downloaded archives
```

## Building

```bash
cd npcmod
export JAVA_HOME=/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home
./gradlew clean build -x test
```

The output jar is at `npcmod/build/libs/aiplayer-1.0.0.jar`.

> **Note:** Always use `clean build`. The `merge-source-sets` ForgeGradle option is disabled in
> `gradle.properties` because it caused the jar task to delete compiled classes (producing empty jars).

## Design Notes

- NPCs are built on the **vanilla Mannequin** entity, which already renders with the full player
  model and supports a synced skin profile. This avoids the complexity of registering a custom
  EntityType + renderer (custom entity types do not automatically get player-model rendering).
- Behavior state (behavior type, circle radius, jumping) is stored in an in-memory map keyed by
  entity UUID, driven by a server tick event.
- Skins are resolved via Mojang's profile service (`ProfileResolver.fetchByName`), falling back to
  the executing player's profile, then to an unresolved name-based profile.

## Roadmap / Future Ideas

- [ ] LLM-driven behavior (the eventual "AI Player" goal)
- [ ] Persist NPC behavior state across world reloads (currently behavior resets on reload)
- [ ] More behaviors: follow player, sit, dance, wave
- [ ] Spawn eggs / items to place NPCs without commands
- [ ] Multi-NPC coordination

See [ARCHITECTURE.md](./ARCHITECTURE.md) for deeper technical details.