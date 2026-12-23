# AI Player — LLM-Driven Minecraft NPCs

A Minecraft **Forge** mod that spawns player-skinned NPCs and gives them an autonomous "mind":
each NPC is driven by a large language model (via any OpenAI-compatible server such as
**llama.cpp** or **Ollama**), so it can perceive its surroundings, make plans, gather resources,
build, craft, eat, sleep, socialize, and talk to you — in character, with a persistent memory.

Think of it as an AI companion that actually lives in your world: it remembers what it did,
follows multi-step plans, recovers from setbacks, and its speech shows up in **overhead speech
bubbles** (like a villager) instead of spamming chat.

> **Maintenance status (December 2026):** The original maintainer is stepping away, so ongoing
> support and pull-request review are not guaranteed. This repository is public and licensed under
> GPL-3.0; anyone may fork, modify, and redistribute it under the license terms. The latest version
> was tested on Minecraft 26.4 / Forge 67.0.4 / Java 25.
>
> The mod is a foundation the community can extend — the LLM does the "thinking," and the mod gives
> it hands (tools) and a memory.

---

## Features

**Autonomy & mind**
- LLM-driven decision loop (perceive → think → act, with tool use)
- Persistent session memory + long-term REM-style memory with a compaction/"sleep" cycle
- Shared, dimension-aware spatial memory in `AI-player/world-knowledge.json`: resource searches and
  cave exploration record discoveries; NPCs can also record landmarks and waypoints
- Short-term per-NPC 3D lattice from confirmed scans, shared while NPCs are in the same chunk and
  evicted outside an eight-chunk range; this cache is runtime-only
- Plans: set multi-step goals, work through them across turns, replan when reality diverges
- Personality (24 types), mood, needs (hunger, comfort, social), and skills that grow with use
- Relationships: friend / enemy / follow, plus self-protection and cooperation between NPCs

**Perception & fairness**
- Raycast-based vision with line-of-sight checks — the NPC **cannot see through walls**
- `find_resource` scans nearby chunks for materials but only reports what it can actually see
- Observational learning: it notices blocks being broken/placed around it
- Rolling sparse 3D terrain lattice from confirmed 11x11 scans; same-chunk sharing, eight-chunk eviction

**Action (30+ tools)**
- Movement: relative and point-to-point walking, jumping, and small-step adjustments
- Mining & gathering: one block at a time with a gather queue, correct tools, drops collected
- Building: place blocks, blueprint capture + repair (remembers what it built)
- Crafting & smelting (2×2 and 3×3), eating, equipping, trading, fishing, using items
- Shared group projects and named regions
- Social: speech bubbles, emotes (wave, nod, point, shrug…), giving items to players

**Quality of life**
- In-game **config screen** (Mods → AI Player → Config) — no file editing needed
- Admin spectator mode with a context/action HUD, live walk grid, and explored-lattice view
- Auto-detection of the LLM server's real context window (so memory limits are accurate)
- Debug mode that shows each AI cycle's context usage and session size in chat
- `/ai-player sleepall` to put every NPC to sleep and advance the day

---

## Requirements

- **Minecraft** 26.4
- **Forge** 67.0.4
- **Java** 25
- An **OpenAI-compatible LLM server** — e.g. [llama.cpp](https://github.com/ggml-org/llama.cpp)
  (`llama-server`) or [Ollama](https://ollama.com). Any server exposing `/chat/completions` +
  `/models` works.

---

## Installation

1. Install Forge 26.4 (run the Forge installer, choose **Install client**).
2. Download the latest `aiplayer-<version>.jar` from the
   [Releases](../../releases) page.
3. Drop the jar into your Minecraft `mods/` folder:
   - **macOS:** `~/Library/Application Support/minecraft/mods/`
   - **Windows:** `%appdata%\.minecraft\mods\`
   - **Linux:** `~/.minecraft/mods/`
4. Launch Minecraft with the **forge** profile.

---

## Configuration

Open **Mods → AI Player → Config** in-game. Key settings:

| Setting | What it does |
|---|---|
| **Server URL** | Your LLM server base URL (e.g. `http://localhost:8080/v1/`) |
| **API Key** | API key, if your server requires one |
| **Model** | The model id to use |
| **Sleep threshold (%)** | When context usage hits this %, the NPC "sleeps" (compacts memory) |
| **Max tokens / step** | Cap on how many tokens the model generates per step |
| **Request timeout** | Maximum time to wait for one model response (15–600 seconds; default 120) |
| **Parallel LLM** | How many NPC turns can run at once (1–16); this is not a limit on the number of NPCs in the world |
| **Context window** | `0` = auto-detect from the server (recommended); set a number to override |
| **Speech bubbles** | Show speech above heads instead of in chat |
| **Debug ticks** | Announce each AI cycle in chat (for troubleshooting) |
| **Turn pacing** | Delay between an NPC's autonomous turns (10–400 ticks; default 40) |
| **Group huddle** | Let NPCs coordinate roles at world start |
| **Default spawns** | Optionally spawn and configure 0–8 NPCs when a new world is created (default 0) |

The Forge GUI settings are stored in `config/aiplayer-settings.toml`. LLM
connection/runtime settings are also stored in `config/aiplayer/config.json`;
applicable GUI values are synchronized to that runtime configuration.

> **Tip:** use `/ai-player config models` to list the models your server is serving.

---

## Commands

All commands use the `/ai-player` prefix. NPC-targeting commands take an NPC's exact name or UUID;
they do not rely on the crosshair. Commands that change NPC/world state require permission to use
cheats. Spectating also requires that permission.

| Command | Description |
|---|---|
| `/ai-player spawn <name> [personality] [grow]` | Spawn an NPC; optional personality and growth flag |
| `/ai-player list` | List active AI Players with UUIDs and hunger |
| `/ai-player spectate <target>` | Follow an NPC; page through context/actions and the local grid |
| `/ai-player spectate stop` | Return to your original position and close the trace HUD |
| `/ai-player remove <target>` | Remove an NPC |
| `/ai-player enable-autonomy <target>` | Let the NPC think/act on its own |
| `/ai-player disable-autonomy <target>` | Stop the NPC's autonomy |
| `/ai-player config show` / `/ai-player config models` | View settings or list models from the configured server |
| `/ai-player config set <key> <value>` | Change supported LLM settings |
| `/ai-player sleepall` | Put all NPCs to sleep and advance to the next day |
| `/ai-player setfriend <target> <player>` / `setenemy <target> <player>` | Set relationships |
| `/ai-player follow <target> <player>` | Make an NPC follow an online player |
| `/ai-player setbehavior <target> <behavior>` | Set a basic behavior (idle, wander, jump_in_circles) |
| `/ai-player setjump <target> <true/false>` | Toggle jumping for jump_in_circles |
| `/ai-player feed <target>` / `/ai-player inventory <target>` | Feed an NPC or open its editable inventory |
| `/ai-player setfood <target> <item-id>` | Set its automatic food item |

See [docs/COMMANDS.md](docs/COMMANDS.md) for details.

---

## Building from source

```bash
git clone https://github.com/<you>/MC-AI-Player-Mod.git
cd MC-AI-Player-Mod/npcmod
./gradlew clean build -x test
```

From the repository root, the output jar is in `npcmod/build/libs/`.

> **Note:** always use `clean build`. The `merge-source-sets` ForgeGradle option is disabled in
> `gradle.properties` because it caused the jar task to produce empty jars.

Requirements to build: **Java 25** (set `JAVA_HOME`) and internet access (ForgeGradle downloads
Minecraft/Forge on first build).

---

## How it works (short version)

- NPCs are vanilla **Mannequin** entities (the visible "face") paired with an invisible
  **NpcMob** "brain" entity that handles pathfinding/movement, with per-NPC persistent records
  under `<world>/AI-player/<uuid>/`; longer-lived shared world knowledge is saved separately.
- The NPC's mind uses an **A/B/C cognitive architecture**: **A** (conscious) acts each turn,
  **B** (the reconciler) diffs state after each action and flags memorable events, and **C** (the
  consolidator) compresses accumulated memories. See `docs/ABC-ARCHITECTURE-PLAN.md`.
- On each autonomous turn, the mod builds a conversation (system prompt + memory + session
  history + a short "story so far" briefing from B), sends it to your LLM, and executes any
  **tool calls** the model requests (mine, move, say, craft, …). Requests run asynchronously;
  world-changing actions are applied on the server thread.
- Perception is **pull-based**: the NPC gets a compact passive summary each turn and calls the
  `perceive` tool for full detail on demand, rather than being force-fed a grid every turn.
- **Movement is synchronous** (waits for arrival), **`gather`** autonomously chops a whole
  tree/vein in one call, and **`build_shelter`** has tiered templates (starter/house/fancy) with
  automated site preparation.
- A **sleep/compaction** cycle summarizes old history into a continuity summary when the context
  window fills, so long-running NPCs don't blow past their token limit.

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the full design and
[docs/ABC-ARCHITECTURE-PLAN.md](docs/ABC-ARCHITECTURE-PLAN.md) for the A/B/C cognitive design.

---

## Contributing

Community contributions and forks are welcome. The original maintainer is no longer actively
maintaining the project, so pull requests may not be reviewed or merged. Please read
[CONTRIBUTING.md](CONTRIBUTING.md); anyone can continue development in their own fork under the
GPL-3.0 license.

---

## License

This project is licensed under the **GNU General Public License v3.0** — see the
[LICENSE](LICENSE) file. In plain terms: you're free to use, modify, and share it, but any
derivative work you distribute must also be open-sourced under the same license.

---

## Acknowledgements

- The autonomy/compaction design is inspired by the "Daily" reference app's agent engine.
- Built on [Minecraft Forge](https://github.com/MinecraftForge/MinecraftForge) and
  [ForgeGradle](https://github.com/FabricMC/ForgeGradle).