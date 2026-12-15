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

## Autonomy and tools

Autonomy can be enabled or disabled for each NPC. When enabled, the agent sends
the current situation and relevant remembered context to the configured model,
then executes the model's tool calls. Tool results are returned to the model
for subsequent decisions. The agent loop is bounded; it is not an unlimited
sequence of actions in one server tick.

The tool registry includes:

- **Perception:** a local 11-by-11 X/Z view. Each cell reports the nearest
  visible walkable surface within 11 blocks above or below the NPC. It is a
  surface-oriented navigation view, not a complete 3D voxel dump.
- **Movement and survival:** point-to-point movement, jumping, eating, sleeping,
  and interactions with the world.
- **Work:** mining, gathering, placing, crafting, smelting, farming, repairing,
  and related resource actions.
- **Memory and planning:** per-NPC semantic memory, goals, multi-step plans,
  and plan progression.
- **Cooperation and world context:** group projects, named regions, shared
  world knowledge, and the `explored_lattice` query.
- **Social actions:** speech, emotes, trading, and other supported entity
  interactions.

Tool actions are validated and executed by the mod; the language model does not
directly modify Minecraft state.

## Perception and spatial memory

The local perception grid is refreshed from the NPC's current surroundings.
Its vertical search range is 11 blocks upward and downward, while each X/Z cell
still resolves to a nearby visible walkable surface. The grid's symbols are
described in the returned legend.

`cave_explore` is a hazard and lighting check, not a pathfinder: it detects lava,
large drops, and dark spots, but does not check whether blocks are passable or
find an exit. `mine_block` can target exact coordinates. For a one-block ascent,
the NPC must preserve the raised support block, clear the two blocks above it
for headroom, then jump onto it; the `up` direction only targets the single
block directly above its feet.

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
