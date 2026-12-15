# Command Reference

All commands use the `/ai-player` prefix.

## Targets and permissions

Commands that take `<target>` accept an AI Player's exact custom name
(case-insensitive) or UUID. They do not select the NPC under the crosshair.
`/ai-player list` displays active NPC names and UUIDs.

Commands that change NPCs or the world, and `spectate`, require permission to
use cheats (command permission level 2). Read-only commands such as `list`,
`config show`, and `config models` do not require that permission.

## Commands

| Command | Description |
|---|---|
| `/ai-player spawn <name> [personality] [grow]` | Spawn an NPC in front of you. Optional personality must be one of the 24 supported types; `grow` accepts true/false and defaults to true. |
| `/ai-player setbehavior <target> <behavior>` | Set a basic behavior: `idle`, `jump_in_circles`, or `wander`. Use `follow` to assign a player target. |
| `/ai-player setfriend <target> <player>` | Mark a player as the NPC's friend. |
| `/ai-player setenemy <target> <player>` | Mark a player as the NPC's enemy. |
| `/ai-player follow <target> <player>` | Make the NPC follow an online player; also marks them as a friend. |
| `/ai-player setradius <target> <radius>` | Set the `jump_in_circles` radius (1-64 blocks; default 5). |
| `/ai-player setjump <target> <true\|false>` | Toggle jumping in `jump_in_circles` behavior. |
| `/ai-player skin <target> <name>` | Set the NPC's skin using a Minecraft player name. |
| `/ai-player setfood <target> <item-id>` | Choose the item the NPC auto-eats when hungry, such as `minecraft:bread`. |
| `/ai-player feed <target>` | Restore the NPC's hunger to full (20). |
| `/ai-player inventory <target>` | Open the NPC's editable 36-slot inventory. Inventory changes are saved. |
| `/ai-player enable-autonomy <target>` | Enable LLM-driven autonomy for the NPC. |
| `/ai-player disable-autonomy <target>` | Disable LLM-driven autonomy for the NPC. |
| `/ai-player remove <target>` | Remove the NPC and delete its saved data. |
| `/ai-player spectate <target>` | Follow an NPC with the camera and open its spectator HUD. |
| `/ai-player spectate stop` | Return to your previous position and dimension. |
| `/ai-player list` | List active NPCs, their UUIDs, and hunger. |
| `/ai-player sleepall` | Put all NPCs to sleep and advance the day. |
| `/ai-player config show` | Show the current LLM connection settings; the API key is masked. |
| `/ai-player config models` | Fetch and list models from the configured server. |
| `/ai-player config set <key> <value>` | Change a supported LLM setting (see below). |

### Spawn details

The name is used to look up a Minecraft profile and skin. If it does not resolve,
the command uses the executing player's skin when available, otherwise an
unresolved name-based profile.

Supported `grow` values are `true`, `yes`, `on`, `1`, `false`, `no`, `off`, and
`0`. To specify `grow`, include a personality first. For example:

```text
/ai-player spawn Alex
/ai-player spawn Alex true_neutral false
```

Personality names are suggested in chat completion. The default is
`true_neutral`; growth defaults to enabled.

### LLM config command

`config set` supports these keys (aliases in parentheses):

| Key | Description |
|---|---|
| `baseurl` (`base_url`, `url`) | OpenAI-compatible server base URL. |
| `apikey` (`api_key`, `key`) | API key, if required by the server. |
| `model` | Model identifier. |
| `sleepthreshold` (`sleep_threshold`, `threshold`) | Context-usage threshold percentage (1-100) for the sleep/compaction cycle. |
| `maxtokens` (`max_tokens`) | Maximum generated tokens per model response. |
| `debugticks` (`debug_ticks`, `debug`) | Enable or disable AI-cycle debug messages. |

Example:

```text
/ai-player config set baseurl http://localhost:8080/v1/
/ai-player config set model qwen2.5
/ai-player config models
```

Additional settings, including request timeout, parallel LLM scheduling,
context-window handling, speech bubbles, gameplay defaults, and group huddling,
are available through the in-game configuration screens/config files. See the
repository README for the configuration file locations.

## Autonomy tools and shared systems

Autonomous NPCs can use registered tools; these are model actions, not separate
slash commands. They include:

- **Perception and memory:** `perceive`, `look_around`, `look_aim`,
  `cave_explore` (hazard/light scan only), `explored_lattice`, `save_memory`,
  `recall_memory`, and `world_knowledge`.
- **Movement and survival:** `move`, `jump`, `eat`, `sleep`, `interact`, and
  other supported item/entity interactions.
- **Gathering and making:** `find_resource`, `gather`, `mine_block`,
  `place_block`, `build_shelter`, `craft`, `craft_table`, `smelt`, farming,
  and repair tools.
- **Plans and cooperation:** `set_goal`, `set_plan`, `get_plan`,
  `advance_plan`, `cancel_plan`, `group_project`, and `region`.
- **Social and encounters:** `say`, `emote`, `give_drop`, `trade`, `animal`,
  `fish`, and `attack`.

The tool list and its argument schemas are defined in `NpcToolRegistry`. The
`explored_lattice` tool queries cells the NPCs have actually observed; it does
not reveal unscanned terrain. `cave_explore` does not find routes or exits.
For whole-house construction, `build_shelter` places and verifies a fixed 5x5
template in one tool execution. It requires 71 stable full blocks, a flat dry
site, and uses the natural ground as its floor. The blocks are saved in the
NPC's repair blueprint and protected from accidental mining; explicit
demolition removes the corresponding blueprint entry. `advance_plan` also
checks the saved shelter before allowing a house/shelter construction step to
be marked complete.

## Spectator HUD and lattice

The spectator HUD shows the latest task/context, state, actions, perception,
and remembered lattice view. Arrow keys switch the right-hand panel between
the latest perception, timestamped actions, the live walk grid, and the cached
explored-lattice coordinates. While spectating, the cursor is released and
Minecraft's pause-on-lost-focus setting is temporarily disabled so the NPC
continues running when you switch to another application. The original setting
is restored when spectating stops.

The live walk grid uses a dynamic symbol palette and represents the nearest
visible walkable surface for each X/Z cell within 11 blocks vertically. It is
not a full 3D voxel display. The lattice page shows remembered coordinates from
confirmed scans; the sparse cache is runtime-only, shared between NPCs while
they are in the same chunk, trimmed beyond eight chunks, and capped at 32,768
cells per NPC.

## Survival and persistence

- Hunger drains over time. Well-fed NPCs regenerate health; starvation can
  cause damage. NPCs can auto-eat their configured food item.
- NPCs can die. In non-hardcore worlds they respawn at their saved spawn point
  or the world spawn; hardcore death is permanent.
- Each NPC has an independent 36-slot inventory. Nearby dropped items can be
  picked up when there is room.
- NPC state, sessions, memories, plans, blueprints, regions, group projects,
  and shared world knowledge are saved under the world's `AI-player` data
  directory. The short-term spatial lattice is runtime-only.
- NPCs use a 10-chunk chunk-loading radius; they do not load the entire world.

## Example session

```text
/ai-player spawn Steve
/ai-player setbehavior Steve jump_in_circles
/ai-player setjump Steve true
/ai-player setradius Steve 8
/ai-player feed Steve
/ai-player inventory Steve
/ai-player enable-autonomy Steve
/ai-player spectate Steve
/ai-player remove Steve
```
