# Changelog

All notable changes to the AI Player mod are documented here.
The format follows [Keep a Changelog](https://keepachangelog.com/), and the project uses
[Semantic Versioning](https://semver.org/).

## [1.1.0] - 2026-12-23

A major release introducing the A/B/C cognitive architecture and a large batch of NPC
behavior and quality-of-life improvements developed through iterative in-game testing.

### Added

- **Damage-scaled self-defense:** the NPC responds to attacks proportionally —
  - **Mobs & declared enemies:** always fights back.
  - **Players, light hit (a "love tap", ≤2 hearts):** de-escalates — flees and says it
    was (maybe) an accident. If hit again, automatically re-engages and fights back.
  - **Players, heavy hit (a "sword stab", >2 hearts):** fights back immediately.
  - Combat state resets after a lull so fresh encounters start clean.
- **Auto-equip armor:** the NPC automatically wears armor pieces from its inventory
  (identified by helmet/chestplate/leggings/boots), so it has protection without the
  LLM having to remember to equip it.
- **Autonomous fishing:** `fish` now casts repeatedly (default 8, configurable) and stops
  as soon as it catches something — one call can land a meal. Each cast has a ~2% chance
  of failing (catching nothing) for realism. Catches vary (cod/salmon/tropical fish/
  pufferfish). Re-runnable.
- **Autonomous farming:** `farm` gains a `tend` action (the smart default) that walks to
  the designated farm plot and tends it end-to-end in one call — harvest mature crops,
  replant, till untilled soil, and plant seeds. Idempotent: running it again tends the
  SAME plot, never starts a new one.
- **Autonomous strip-mining (`mine_vein`):** dig a staircase tunnel down from where you
  stand, mining the walls for ore (auto-detects valuable ore at each depth, or target a
  specific ore). Stops automatically when hungry, tired, or inventory full — and heads home
  to dump into a chest when full. One call mines up to ~24 blocks.
- **Feature requests (`request_feature`):** the NPC can request a NEW tool/ability for
  itself when it identifies a capability gap — describing what it wants and what it keeps
  failing at. Requests are saved to a `requests` folder (timestamped text files) for a
  developer to review. The AI reflects on its own limitations and asks for help instead of
  just flailing.
- **Powder snow hazard awareness:** the NPC now recognizes when it's standing in powder
  snow (and that it's the source of its freezing damage) and is told to move to solid ground.
- **A/B/C cognitive architecture:**
  - **B — Reconciler (`NpcReconciler`):** a mechanical post-action reconciler that diffs the
    world state after each action, flags memorable events (landmarks, resources, hazards,
    lessons), persists them as memories, and builds the short "story so far" briefing that A
    receives. Its default is silence — routine actions produce no output.
  - **C — Consolidator (`NpcConsolidator`):** compresses the girthy action book into a thin
    distilled summary and archives raw material; runs during the sleep cycle.
  - **A — Conscious (`NpcAgent`):** wired to receive B's briefing.
- **Plan step verification (`NpcPlanVerifier`):** mechanical checks gate `advance_plan` so a
  plan can't advance on false assumptions ("code the checks").
- **Pull-based perception:** the NPC gets a compact passive summary each turn (position,
  water/air, ground/fire/light, nearby notable blocks in view) plus B's briefing, and calls
  `perceive` on demand for full detail — replacing the old force-fed grid.
- **Synchronous movement:** `move` waits until the NPC arrives before the next action runs.
- **Autonomous `gather`:** walks to each block, mines it, and collects drops in one call;
  locks onto one coherent tree/vein at a time (target locking); leaf/snow-permeable line of
  sight; can mine downward to descend from heights; larger scan radius.
- **Tiered `build_shelter` templates:** tier 1 (starter 5x5 dirt/cobble), tier 2 (house 5x5
  wood/stone), tier 3 (fancy 7x7 brick/chiseled stone brick), with material auto-fallback and
  automated site preparation (flattens/clears the footprint before building).
- **`find_resource` improvements:** generic "wood" matches all tree types; "X planks" is
  redirected to "X logs"; flexible name resolution ("oak wood"/"oak log"/"oak" → oak_log).
- **Block collapse:** unsupported blocks above a mined block (snow layers, sand, gravel) now
  fall/collapse the way they would for a player break.
- **Movement self-healing:** the NPC recovers on the fly from lost brains/state
  (`ensureBrainAndState`), with diagnostics logging.
- **Water-aware pacing:** slower turn rate and longer walk timeout when in water.
- **Spectator overlay rebuilt** to show A/B/C tier activity (newest-first).
- **JSONL memory storage** (crash-safe, legacy JSON-array compatible).
- **A/B/C debug announcement:** the `[AI cycle]` debug line shows tier status.

### Changed

- **A's toolset simplified:** knowledge/memory tools are hidden from A (B/C own them);
  `find_resource` and `cave_explore` kept as discovery tools. A is the actor, not the librarian.
- **Goal stability:** guidance to commit to a goal and gather wood from trees (not buildings).
- **Spawn position** uses `MOTION_BLOCKING_NO_LEAVES` (NPCs no longer spawn on treetops).
- **Dedicated-server load fix:** `merge-source-sets` + `ClientModInit` dist isolation so the
  mod loads correctly on dedicated servers.
- **Brain persistence:** the NpcMob brain requires persistence and is repaired if lost.
- Documentation updated (README, ARCHITECTURE) and a new `ABC-ARCHITECTURE-PLAN.md` design log.

### Fixed

- Drift bug: the NPC no longer walks away from a target while mining (navigation stops during
  actions).
- "Movement state unavailable" errors: move tool no longer blocks on a stale state when the
  brain can handle the move; self-healing recovers from lost state.
- "Still walking" false positives when the NPC is actually stationary.
- Gather stopping early on snow-covered/leafy trees (line-of-sight now ignores leaves/snow/logs).
- Floating snow/sand after mining (unsupported blocks now collapse).

## [1.0.0] - Initial release

- LLM-driven Minecraft NPCs with per-NPC persistent records, tool-based interaction,
  local perception grids, spatial memory, sleep/compaction, and social actions.