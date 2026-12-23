# Architecture

This document describes the current implementation of the AI Player mod. See
[COMMANDS.md](COMMANDS.md) for player-facing commands and configuration.

## Runtime components

- `AIPlayerMod` registers the mod, Forge configuration, client screens, networking,
  and server lifecycle hooks.
- `NpcManager` owns server-side NPC state and ticks. It coordinates survival
  (including hunger and auto-eating), autonomous behavior, navigation, chunk
  loading, and NPC creation/removal.
- `NpcAgent` manages an NPC's model conversation and tool loop. Model requests
  run asynchronously; world-changing tool actions are applied on the server
  thread. The agent has bounded per-response tool execution and a repeated-action
  guard.
- `NpcToolRegistry` defines the tools exposed to the model: perception and
  memory, movement, survival, resource gathering, crafting, building, social
  interactions, plans, shared projects, and world knowledge.
- `NpcData` and `NpcFileStorage` handle NPC profile and persistent data;
  `NpcSession`, `NpcMemory`, `NpcPlan`, `NpcBlueprint`, `GroupProject`,
  `Region`, and `WorldKnowledge` manage their corresponding records.

The Forge client configuration screen edits gameplay and agent settings. LLM
connection and conversation settings are loaded by `NpcConfig` and can also be
managed through supported configuration commands and the config file. See the
command reference for which settings each interface supports.

## The A/B/C cognitive architecture

The NPC's mind is split into three tiers (see `ABC-ARCHITECTURE-PLAN.md` for the
full design rationale):

- **A — Conscious (`NpcAgent`):** the actor. Each turn it receives a compact
  situation summary plus a short "story so far" briefing from B, picks tools, and
  acts. It does not manage memory; it only uses what B hands it.
- **B — Reconciler (`NpcReconciler`):** the subconscious. After every A action it
  diffs the world state (position, inventory, health, hunger), flags anything
  memorable (landmarks, resources, hazards, lessons), and persists those flags as
  memories. B's default is silence — routine actions produce no output. It also
  builds the short briefing A receives next turn.
- **C — Consolidator (`NpcConsolidator`):** the dreamer. When the action book gets
  girthy (or on "sleep"), it compresses accumulated memories into a thin distilled
  summary and archives the raw material.

**Sleep/compaction (`NpcCompaction`):** when A's context window fills past a
threshold, the NPC "sleeps" — the session is compacted into a continuity summary,
memories are tidied (duplicates merged, stale ones archived), a dream pass runs,
and C consolidates the action book.

### Autonomy and tools

Autonomy can be enabled or disabled for each NPC. When enabled, the agent sends
the current situation and relevant remembered context to the configured model,
then executes the model's tool calls. Tool results are returned to the model
for subsequent decisions. The agent loop is bounded; it is not an unlimited
sequence of actions in one server tick.

Perception is **pull-based**: rather than force-feeding a full grid every turn, A
gets a compact passive summary (position, water/air, ground, fire, light, nearby
notable blocks in view) plus B's briefing, and calls the `perceive` tool only when
it needs full detail.

The tool registry includes:

- **Perception:** `perceive` (detailed local view, called on demand), `look_around`,
  and a passive nearby-view glance injected each turn.
- **Movement and survival:** point-to-point movement (synchronous — waits for
  arrival), jumping, eating, sleeping, and interactions with the world.
- **Work:** `mine_block` (one targeted block), `gather` (autonomous bulk resource
  gathering — walks to each block, mines, collects, locks onto one tree/vein at a
  time), placing, crafting, smelting, farming, repairing, and related actions.
- **Building:** `build_shelter` with tiered templates (tier 1 starter dirt/cobble
  5x5, tier 2 wood/stone 5x5, tier 3 fancy brick/chiseled 7x7), with automated site
  preparation (flattens/clears the footprint) and material auto-fallback.
- **Memory and planning:** per-NPC semantic memory, goals, multi-step plans (with
  mechanical step verification via `NpcPlanVerifier`), and plan progression.
- **Cooperation and world context:** group projects, named regions, shared world
  knowledge, and resource discovery (`find_resource`, `cave_explore`).
- **Social actions:** speech, emotes, trading, and other supported entity
  interactions.

Tool actions are validated and executed by the mod; the language model does not
directly modify Minecraft state.

## Perception and spatial memory

Perception is **pull-based**. Each turn the NPC receives a compact passive summary
(position, dimension, water/air state, ground/fire/light, nearby players/NPCs,
time of day, weather) plus a passive "in front of you" glance at notable blocks
(wood, leaves, water, lava, ores) within a few blocks in the direction it faces.
For full detail it calls the `perceive` tool, which returns the local grids
(11-by-11 X/Z head-level and walk-surface views) with a symbol legend. This
replaces the old model that force-fed the full grid every turn.

`cave_explore` is a hazard and lighting check, not a pathfinder: it detects lava,
large drops, and dark spots, but does not check whether blocks are passable or
find an exit. `find_resource` locates the nearest matching blocks within range
(with line of sight); generic "wood" matches all tree types, and "X planks" is
redirected to "X logs" (planks are crafted). `mine_block` can target exact
coordinates. For a one-block ascent, the NPC must preserve the raised support
block, clear the two blocks above it for headroom, then jump onto it; the `up`
direction only targets the single block directly above its feet.

`gather` is an autonomous bulk-gathering tool: it locks onto the nearest coherent
structure (one tree/vein), then walks to each block, mines it, and collects the
drops in one call. Line of sight for wood gathering ignores leaves, snow, and
other logs (so the NPC can mine up/through a tree), but solid blocks still block.
When the NPC is high up (e.g. on a tree), it can mine downward to descend.

`NpcSpatialMemory` is a sparse, short-term 3D lattice associated with each NPC.
It stores cells confirmed by perception scans; it does not infer or fill
unobserved terrain. NPCs can exchange remembered cells while they are in the
same chunk. After they separate, their caches can diverge. The cache forgets
observations outside its eight-chunk range, is capped at 32,768 cells per NPC,
and is cleared when the server stops or the NPC is removed.

`explored_lattice` queries this remembered cache. The spectator lattice page
shows a local slice and nearby coordinates, not a complete volumetric rendering
of all chunks in the retention range.

Longer-lived `WorldKnowledge` is separate from the lattice. It is shared at the
world level and saved under the world's `AI-player` data directory. It stores
semantic locations such as resources, hazards, landmarks, and waypoints; it is
not a continuous map of every block.

## Persistence

Persistent NPC and world records are stored in the save's `AI-player` data
directory, organized by NPC where applicable. These records include NPC data,
conversation sessions, semantic memories, plans, blueprints, regions, group
projects, and shared world knowledge. NPC entities are also saved by Minecraft.

The spatial lattice is deliberately runtime-only. It is not restored after a
server restart, and observations are not retained after the associated NPC is
removed.

LLM connection and agent settings are stored in `config/aiplayer/config.json`.
Forge gameplay settings are stored in `config/aiplayer-settings.toml`. API
credentials should be kept private and should not be committed to source
control.

## Client and spectator view

Server state and tool execution remain authoritative. Networking synchronizes
NPC updates, speech, and spectator data with clients. Spectating provides a
live view of an NPC; its pages include status/inventory and a remembered
lattice slice with nearby coordinates. The spectator display is a view of
available data, not an independent world scanner.

## Operational limits

- NPC autonomy requires a reachable, correctly configured model endpoint.
- The perception grid is local and surface-oriented; the lattice only preserves
  cells actually seen by scans.
- Lattice retention and capacity are bounded, and the cache is runtime-only.
- Persistent semantic knowledge is distinct from observed block geometry and
  may require in-world revalidation before acting on an old location.
- NPC chunk loading uses a 10-chunk radius around each NPC; it is not an
  unlimited world-loading mechanism.
