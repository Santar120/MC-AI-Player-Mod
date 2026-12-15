# AI Player — LLM-Driven Minecraft NPCs

A Minecraft **Forge** mod that spawns player-skinned NPCs and gives them an autonomous "mind":
each NPC is driven by a large language model (via any OpenAI-compatible server such as
**llama.cpp** or **Ollama**), so it can perceive its surroundings, make plans, gather resources,
build, craft, eat, sleep, socialize, and talk to you — in character, with a persistent memory.

Think of it as an AI companion that actually lives in your world: it remembers what it did,
follows multi-step plans, recovers from setbacks, and its speech shows up in **overhead speech
bubbles** (like a villager) instead of spamming chat.

> **Status:** actively developed, tested on Minecraft 26.4 / Forge 67.0.4 / Java 25.
> The mod is a foundation you can extend — the LLM does the "thinking," and the mod gives it
> hands (tools) and a memory.

---

## Features

**Autonomy & mind**
- LLM-driven decision loop (perceive → think → act, with tool use)
- Persistent session memory + long-term REM-style memory with a compaction/"sleep" cycle
- Shared, dimension-aware spatial memory in `AI-player/world-knowledge.json`: resource searches and
  cave exploration record discoveries; NPCs can also record landmarks and waypoints
- Plans: set multi-step goals, work through them across turns, replan when reality diverges
- Personality (24 types), mood, needs (hunger, comfort, social), and skills that grow with use
- Relationships: friend / enemy / follow, plus self-protection and cooperation between NPCs

**Perception & fairness**
- Raycast-based vision with line-of-sight checks — the NPC **cannot see through walls**
- `find_resource` scans nearby chunks for materials but only reports what it can actually see
- Observational learning: it notices blocks being broken/placed around it
- Rolling sparse 3D terrain lattice from confirmed 11x11 scans; same-chunk sharing, eight-chunk eviction

**Action (30+ tools)**
- Movement: relative and point-to-point walking, jumping, smooth multi-block movement
- Mining & gathering: one block at a time with a gather queue, correct tools, drops collected
- Building: place blocks, blueprint capture + repair (remembers what it built)
- Crafting & smelting (2×2 and 3×3), eating, equipping, trading, fishing, using items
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
| **Parallel LLM** | How many NPCs can think at once (the context window is split among them) |
| **Context window** | `0` = auto-detect from the server (recommended); set a number to override |
| **Speech bubbles** | Show speech above heads instead of in chat |
| **Debug ticks** | Announce each AI cycle in chat (for troubleshooting) |

Settings are stored in `config/aiplayer-settings.toml` (the GUI) and synced to
`config/aiplayer/config.json` (what the mod actually uses at runtime).

> **Tip:** use `/ai-player config models` to list the models your server is serving.

---

## Commands

All commands use the `/ai-player` prefix. Most operate on **the NPC you are looking at**,
except `spawn`, `list`, and `spectate`.

| Command | Description |
|---|---|
| `/ai-player spawn <name>` | Spawn an NPC (uses `<name>`'s skin if it's a real player) |
| `/ai-player list` | List all AI Players |
| `/ai-player spectate <npc>` | Follow an NPC; use arrow keys to page through context/actions and the local grid |
| `/ai-player spectate stop` | Return to your original position and close the trace HUD |
| `/ai-player remove` | Remove the NPC you're looking at |
| `/ai-player enable-autonomy` | Let the NPC think/act on its own |
| `/ai-player disable-autonomy` | Stop the NPC's autonomy |
| `/ai-player config` | Open/manage config (e.g. `config models`, `config set <key> <value>`) |
| `/ai-player sleepall` | Put all NPCs to sleep and advance to the next day |
| `/ai-player setfriend <name>` / `setenemy <name>` | Set relationships |
| `/ai-player follow <name>` | Make an NPC follow another |
| `/ai-player setbehavior <behavior>` | Set a basic behavior (idle, wander, jump_in_circles) |
| `/ai-player setjump <true/false>` | Toggle jumping for jump_in_circles |

See [docs/COMMANDS.md](docs/COMMANDS.md) for details.

---

## Building from source

```bash
git clone https://github.com/<you>/MC-AI-Player-Mod.git
cd MC-AI-Player-Mod/npcmod
./gradlew clean build -x test
```

The output jar is at `npcmod/build/libs/`.

> **Note:** always use `clean build`. The `merge-source-sets` ForgeGradle option is disabled in
> `gradle.properties` because it caused the jar task to produce empty jars.

Requirements to build: **Java 25** (set `JAVA_HOME`) and internet access (ForgeGradle downloads
Minecraft/Forge on first build).

---

## How it works (short version)

- NPCs are vanilla **Mannequin** entities extended with custom data (personality, memory, plans,
  needs, relationships) persisted per-NPC as JSON under `<world>/AI-player/<uuid>/`.
- On each autonomous tick, the mod builds a conversation (system prompt + memory + session
  history), sends it to your LLM, and executes any **tool calls** the model requests (mine, move,
  say, craft, …). This runs off the main thread so it never lags the game.
- A **sleep/compaction** cycle summarizes old history into a continuity summary when the context
  window fills, so long-running NPCs don't blow past their token limit.

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the full design.

---

## Contributing

Contributions are welcome! Please read [CONTRIBUTING.md](CONTRIBUTING.md) — in short: fork,
branch, make your change, and open a pull request. All merges are reviewed by the maintainer.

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