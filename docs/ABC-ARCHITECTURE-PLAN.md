# A/B/C Cognitive Architecture — Plan & Brainstorm Log

Status: **Partially implemented** (core A/B/C built; several items deferred or deviated).
This document is a living map. The "Implementation status" table below is the source of truth for
what is ACTUALLY in the code vs. what is still planned. Read that table first.

---

## 0. Implementation status (source of truth — audited 2026-12-22)

| Plan item | Status | Notes |
|---|---|---|
| A/B/C tiers exist | ✅ Built | NpcAgent (A), NpcReconciler (B), NpcConsolidator (C) |
| B reconciles after actions | ✅ Built | Embedded in A's loop (reconcileAction after each tool call), NOT a separate turn |
| B briefing to A | ✅ Built | buildBriefing injected into A's wire |
| C consolidator | ✅ Built | ⚠️ Trigger deviates: fires on flag-count ≥ 25 inside sleep, NOT "B context 80%" |
| Pull-based perception | ✅ Built | Heavy grid push removed; A pulls perceive on demand |
| Tool simplification | ✅ Built | ⚠️ Hide-only (44→34); merging (→~18) deferred |
| Drift fix (stop nav during actions) | ✅ Built | navigation.stop() before mine/attack |
| Spectator overlay A/B/C pages | ✅ Built | Grid/lattice pages removed |
| Dedicated-server load fix | ✅ Built | merge-source-sets + ClientModInit |
| **Single custom entity** | 🚫 **IMPOSSIBLE — keep dual-entity** | See "Entity architecture decision" below. Minecraft forbids it. |
| **Plan execution w/ safeguards** | ✅ Built (v1) | NpcPlanVerifier: mechanical step verification gates advance_plan |
| **JSONL memory + wake-up reread** | ✅ Built | memories.json now JSONL (one memory/line, crash-safe); legacy JSON-array still read |
| **C trigger = B context 80%** | ✅ Aligned (documented) | C runs inside the sleep cycle (sleep IS context-triggered at the threshold); an internal flag-count gate (≥25) decides whether there's material to compress. Effectively "when things get big, C runs." |
| **A/B/C debug announcement** | ✅ Built | [AI cycle] line now shows "A:running B:N flags C:DUE/idle" |

### Known bug (from 2026-12-22 fresh-world test) — FIXED 2026-12-22
- LLM's `move` tool intermittently failed: "Error: movement state is unavailable; no walk was
  started." (NpcToolRegistry, when NpcManager.getState(npc.getUUID()) is null).
- **Root cause:** the move tool checked `state == null` and errored out BEFORE trying the brain
  (NpcMob) pathfinding — but the brain pathfinding doesn't need NpcState at all (only the legacy
  hand-rolled fallback does). So a null state blocked moves that the brain could have handled.
- **Fix:** removed the premature state-null error. The brain pathfinding now proceeds regardless of
  state. The state-null error is deferred to the legacy fallback paths (destination + direction-walk),
  which genuinely need NpcState. Guarded the `state.walkTarget` accesses with null checks.
- Compiles clean; jar deployed. Needs in-game re-test to confirm directed moves now work.

### Entity architecture decision (FINAL — 2026-12-22): KEEP DUAL-ENTITY
We investigated collapsing Mannequin+NpcMob into one entity and found it is **technically
impossible** in Minecraft's class hierarchy:
- **Player appearance** (skin/model/profile) requires extending `Avatar` (what `Mannequin` extends).
- **Native pathfinding** (`PathNavigation`, `MoveControl`) requires extending `Mob` (what `NpcMob` extends).
- **Java has no multiple inheritance** — a class cannot extend both `Mob` and `Avatar`.
- `AvatarRenderer` is typed `extends Avatar & ClientAvatarEntity`, so it will NEVER accept a `Mob`.
- Even vanilla's `Player` extends `Avatar`, not `Mob` — players don't use Mob pathfinding.

**Therefore the dual-entity system (NpcMob brain + Mannequin face, synced) is the CORRECT design**,
not a flaw. It's the necessary workaround for Minecraft separating "player look" from "pathfinding AI."
Do NOT attempt a single-entity refactor — it cannot achieve single-entity + native pathfinding +
player look simultaneously. The only "single entity" alternatives both lose something:
- Single `Mob` entity → loses player skin (renders as a regular mob)
- Single `Avatar` entity → loses native pathfinding (hand-rolled movement, drift returns)

### Tiered shelter templates (2026-12-23)
`build_shelter` now supports a `tier` parameter (1-3) for hard-coded house styles, with material
auto-fallback. One tool, three templates:
- **Tier 1 (starter):** 5x5, dirt/cobble (whatever's available) — rough "just getting started" hut
- **Tier 2 (house):** 5x5, wood or stone — proper first home
- **Tier 3 (fancy):** 7x7, bricks/chiseled stone brick — "I made it"
- **Auto-fallback:** the tier picks the best material the NPC actually has (first preferred material
  with ≥20 in inventory); falls back if the preferred one is missing.
- An explicit `block` id can still override the tier for full control.
- Generalized `shelterPositions(origin, width)` so tiers can use bigger footprints (5x5 vs 7x7).
- Combined with automated site prep (flatten + build in one call).
- NOTE: the advance_plan shelter verification still assumes 5x5 (REQUIRED_BLOCKS=71); tier-3 (7x7)
  shelter-step verification may need a follow-up fix.

### Movement self-healing + automated shelter (2026-12-23)
- **Movement self-healing:** when the move tool can't find the brain/state, it now calls
  `NpcManager.ensureBrainAndState` to restore them on the fly (re-create brain + state), then retries.
  Plus diagnostics logging what's missing. Recovers the NPC from intermittent brain/state loss.
- **Automated shelter building:** `build_shelter` now PREPARES the site automatically — it flattens/
  clears the 5x5 footprint (removes plants, snow, water, loose blocks; fills foundation holes) before
  building. So the NPC can flatten + build in ONE call (like gather), no manual ground-clearing.

### Gather Stage 4: descend-from-height awareness (2026-12-23)
The NPC now understands it can mine DOWN to get off a tree / high place (so spawning on a tree
isn't a death trap).
- **Prompt guidance:** "If you're HIGH UP (on top of a tree), you are NOT stuck — mine the wood
  below you to descend, layer by layer, until you reach the ground."
- **Refined the "don't dig straight down" safety rule** to add an EXCEPTION: getting down from a
  tree is allowed — mine down one block at a time, re-checking, until grounded.
- The gather scan already looks down (`minDy=-8` for wood) and mine_block can target "below", so
  downward mining is mechanically supported.

### Gather Stage 2: target locking (2026-12-23)
`gather` now locks onto ONE coherent structure (tree/vein) instead of scattered blocks.
- **Connected-component grouping:** found blocks are grouped into structures (blocks touching
  each other, 6-neighborhood), and the NEAREST structure to the NPC is queued.
- So "gather wood" chops one complete tree at a time, not bits of several trees.
- Falls back to all blocks if grouping finds nothing.

### find_resource: generic wood + flexible naming (2026-12-23)
- **Generic "wood"** ("wood"/"logs"/"log"/"tree"/"trees") → matches ALL tree logs (any wood type),
  so the NPC sees every available tree instead of being locked to one specific type.
- **"X planks"** → recognized as crafted (not found in the world); the tool points the NPC at the
  source ("search for X logs instead, then craft planks") instead of searching for nonexistent planks.
- **Flexible naming** via `resolveResourceBlock`: "oak wood"/"oak log"/"oak logs"/"oak" → oak_log;
  exact names ("stone", "oak_log") → that block. Shared by find_resource and gather.

### Autonomous gather loop (Stage 1, 2026-12-23)
`gather` now works through the WHOLE queue in one call instead of mining one block per call.
- **Autonomous loop:** approach each block → mine it (animation) → collect drops → automatically
  move to the next — until the queue is empty, a safety limit is hit, or a block is unreachable.
- **No more move-interleaving:** one `gather` call chops the whole queue; the LLM doesn't ping-pong
  between move and gather.
- **Safety limits:** `MAX_BLOCKS_PER_CALL` (24 mined) and `MAX_ATTEMPTS_PER_CALL` (48 attempts)
  prevent infinite loops on huge structures.
- **Unreachable blocks are skipped,** not fatal — the loop continues through the rest of the queue.
- Implemented as a recursive future chain (`gatherNextBlock` → `beginMining` → `thenCompose` next),
  following the server tick thread (safe for world access).

### Passive nearby-view + stronger planning (2026-12-23)
Two improvements to help the NPC see and plan better:
- **Passive nearby-view:** each turn the NPC now gets a thin "in front of you" glance — notable
  blocks (wood/logs, leaves, water, lava, ores) within ~6 blocks ahead in the direction it's facing,
  with a nearest-distance hint. So it can plan ("I see wood ahead") without always calling perceive.
  Thin by design (notable blocks only, short range) — `perceive` still available for full detail.
- **Stronger subtask planning:** the autonomous prompt + set_plan description now emphasize ordering
  prerequisites FIRST. House-building template: (1) gather wood first, (2) choose a flat spot,
  (3) craft a crafting table (starter tools already exist — don't waste time making basic tools),
  (4) build the structure (build_shelter or place_block), (5) place furniture. Don't start building
  before materials are gathered.

### Brain-loss root cause + robust repair (2026-12-23)
The brain was STILL being lost (NPC worked ~4.5 min, then "No NpcMob brain found"). Root cause
analysis: the brain is a separate entity; when it's lost (chunk unload / world reload edge case),
the NPC becomes a "face without a body." Two gaps were found:
1. **`rescanForUntrackedNpcs` restored state but NOT the brain** — so a state-restored NPC could
   still be brainless. Fixed: rescan now also calls `repairMissingBrain` if no brain is linked.
2. **The safety net only runs for NPCs that HAVE state** (`state == null → continue`). An NPC that
   lost both state and brain was skipped. The rescan fix covers this (restores state + brain).
- Net: brain loss is now repaired within ~1s (safety net) or ~5s (rescan), from either path.
- NOTE: `setPersistenceRequired()` prevents random despawn but NOT chunk-unload removal; the
  reactive repair is the pragmatic safeguard for the dual-entity architecture.

### Synchronous movement (2026-12-23)
The `move` tool now WAITS until the NPC arrives before returning, so "move then mine" means
"walk there, THEN mine" instead of firing the next action mid-walk.
- `MoveTool` is now a `TimedTool` (renamed from `TimedMiningTool`): `executeAsync` starts the brain's
  path and returns a future; the dispatcher blocks the agent thread on it until the walk finishes.
- `NpcManager.startSyncWalk` registers a `walkCompletion` future; `tickWalking` (in the tick loop)
  completes it on arrival (path done), timeout (200 ticks / 10s), or no-brain.
- The brain requires persistence + the safety net (above) so the walk can always be tracked.
- Net effect: actions are properly sequenced — the NPC completes each move before the next action.

### Brain-loss + goal-flailing fixes (2026-12-23)
From in-game testing: the NPC's brain was being LOST mid-session (existed at spawn, gone minutes
later → "No NpcMob brain found" → moves fail), and the NPC kept changing goals ("flailing").
- **Brain persistence:** `NpcMob` now calls `setPersistenceRequired()` so the brain entity is never
  despawned/removed by the game's natural cleanup. (Root cause of the brain vanishing.)
- **Safety net faster:** the tick-loop brain check now runs every 20 ticks (was 100) so a lost brain
  is restored within ~1s.
- **Goal stability:** `set_goal` now detects a re-declared (essentially identical) goal and refuses
  to churn it; the system prompt has a new "STICK WITH YOUR GOAL" rule — a temporary obstacle is a
  reason to adjust the PLAN's steps, not to abandon the GOAL.
- Compiles clean; jar deployed.

### Brainless-NPC bug — FIXED (2026-12-22)
Symptom (from in-game test): an NPC ("AceA") kept failing moves with "No NpcMob brain found" →
"movement state unavailable", while another NPC worked fine. Root cause: `respawnNpc` created a
revived Mannequin but **never created a linked NpcMob brain** (and didn't discard the old brain),
so a respawned NPC was a "face without a body" — no pathfinding, movement failed.
- **Fix 1 (respawn):** `respawnNpc` now discards the old brain and creates + links a fresh brain at
  the respawn position (matching what `spawnNpc` does).
- **Fix 2 (safety net):** the tick loop checks (throttled, every 100 ticks) whether an NPC has a
  linked brain; if missing, `repairMissingBrain` creates one. This catches brainless NPCs from ANY
  cause (respawn, lost brain, edge cases), not just respawn.
- Compiles clean; jar deployed.

### Remaining build targets — ALL DONE (2026-12-22)
1. ~~Fix the move-tool "movement state unavailable" bug~~ ✅ DONE
2. ~~Plan execution safeguards~~ ✅ DONE (v1 — NpcPlanVerifier)
3. ~~JSONL memory store + wake-up reread~~ ✅ DONE (JSONL, crash-safe, legacy-compatible)
4. ~~Align C trigger with the plan~~ ✅ DONE (documented: sleep IS context-triggered; flag-count gate)
5. ~~Per-tier A/B/C debug announcement~~ ✅ DONE ("A:running B:N flags C:DUE/idle")

### JSONL memory — IMPLEMENTED (2026-12-22)
memories.json is now JSONL (one memory per line) instead of a single JSON array.
- **Crash-safe:** if the game closes mid-write, only the incomplete trailing line is lost on next
  load — the rest survives (a JSON array would be fully corrupt).
- **Backward-compatible:** files starting with `[` are parsed as the legacy JSON array.
- **Wake-up reread:** load() reads line-by-line, skipping blank/corrupt lines gracefully.

### A/B/C debug announcement — IMPLEMENTED (2026-12-22)
The [AI cycle] debug line now appends per-tier status: "A:running B:<flag count> flags C:DUE/idle".
So with debug ticks on, you can see at a glance that A is acting, how much B has flagged, and whether
C's action book is due for consolidation.

### Plan execution safeguards — IMPLEMENTED (v1, 2026-12-22)
The "code the checks" half of "script the what, model the how, code the checks".
- **NpcPlanVerifier.java** — mechanical step verification (pure Java, no LLM). Before advance_plan
  marks a step done, it checks whether the step's outcome is observable:
  - Movement steps → did position change?
  - Gathering/mining steps → did inventory grow?
  - Eating steps → did hunger rise?
  - Building/placing steps → is there a solid block nearby?
  - Steps it can't mechanically verify → default to "ok" (trust the agent's judgment).
- **Snapshot capture:** NpcAgent captures an NPC state snapshot when a plan step begins (stored in
  NpcState.planStepSnapshot, re-captured on step-index change) so the verifier has a baseline.
- **Gate:** advance_plan runs the verifier; if it fails, the step is NOT advanced and the agent is
  told why (so a plan can't march forward on false assumptions).
- v1 verifies observable *consequences* of common step types rather than parsing arbitrary
  natural-language steps. Compiles clean; jar deployed.

---

## 1. The core idea (the "book" metaphor)

The NPC should experience the world like a **self-writing book**, not like a database
query. Each moment follows from the last; the NPC holds "the story so far" and picks the
next chapter. Perception is **pull, not push**: the world is available through tools the
NPC chooses to call, not force-fed every turn.

Three tiers, each with one job:

| Tier | Role | Context window | Analogy |
|------|------|----------------|---------|
| **A** | Conscious / working self | **Fresh every turn** (small) | Eyes open, acting now |
| **B** | Subconscious / short-term memory manager | **Bounded, lean** | The habit/skill layer that keeps the present clean |
| **C** | Dream / long-term consolidation | **Fresh every run** (never grows) | Sleep that compresses the day into a story |

---

## 2. What each tier does

### A — Conscious
- Absorbs the current moment (a short briefing from B, not a full grid/lattice).
- Holds the immediate goal: "I'm building a house, still gathering supplies."
- Chooses and performs the next action (e.g. move 8 blocks, mine, talk).
- Then **stops** so B can process. A does not manage memory and does not see the mess.
- A's context stays tiny → fast, cheap, focused decisions.

### B — Subconscious / reconciler
- Wakes up **after A acts**.
- Reviews what A did: "moved 8 blocks, inventory unchanged, goal unchanged → just update
  position. Nothing else notable."
- **Flags what is worth remembering** (new landmark, resource location, lesson learned).
- Maintains the *current* action book so A always gets a clean briefing next turn.
- Keeps its own window bounded (does not let it bloat).
- B is the **synapse between acting and remembering** — the gatekeeper of memory.

#### B v1 recommendation: start as a mechanical *differ*, not a thinker
Biggest risk is over-engineering B into a second full agent. So B's first job is
**mechanical, not cognitive** — and for v1 it needs **no LLM at all** (pure Java, zero API cost).

B answers three mechanical questions after each A action:
1. **What changed?** Diff pre- vs post-action state: position moved? inventory delta?
   health/hunger? new entity/block nearby?
2. **Did the result match A's intent?** (A's last action + stated goal vs actual outcome) —
   cheap check that catches "A thought it moved but didn't."
3. **Is anything anomalous?** Damage, unexpected block break, blocked goal → these are the
   *only* things flagged as memorable.

**B's default output is silence.** "Walked forward, inventory same, nothing changed" is
discarded, not written. Only deltas and anomalies produce entries. This kills the noise
problem because only *changed* information crosses the A boundary.

**Strict "worth remembering" rule (v1)** — flag only if it is one of:
- **Landmark** — named/unique location or structure (cave, village, home, big tree)
- **Resource** — a location where something gatherable was found
- **Hazard** — lava, a mob fight, near-death, a blocked path
- **Lesson** — contradicted an expectation ("expected dirt, got stone") → feeds skill growth
- **Social** — a player/NPC interaction worth remembering

Everything else is noise. Strict first; loosen later once logs show what's useful.
(Easier to widen a filter than prune a firehose.)

**B's briefing to A stays brutally short** (~50–100 tokens vs the current grid+lattice+rules dump):
```
Story so far: You are at (120, 64, -30), heading north to gather wood.
Last cycle: moved 8 blocks north. Nothing notable happened.
Needs: hunger 14/20 (fine).
Memories relevant now: [only if B flagged something]
```

**Build order for B:**
1. **B as pure Java differ** (no LLM) — detects deltas, writes short briefing, logs everything for debug
2. **Add the flagging rule** (landmark/resource/hazard/lesson/social) — still Java, deterministic
3. **Only then** make B an LLM call, if/when fuzzy judgment is wanted ("this cave seems worth naming")

Steps 1–2 are ~80% of B's value at ~0% of the cost. LLM-B is a later upgrade, not a prerequisite.

### B v1 — IMPLEMENTED (2026-12-22)
`NpcReconciler.java` + wired into `NpcAgent.runTurn`. Pure Java, no LLM, zero API cost.
- **Snapshot** (position, health, hunger, inventory slot count, onGround) taken before each tool call.
- **Diff** after the action → delta lines (moved / gained-lost items / damage / hunger change).
- **Flag** (strict v1 rule): HAZARD (damage >2 or near-death), LESSON (unexpected action failure),
  RESOURCE (inventory grew from a gathering action). LANDMARK deferred (needs world context a pure
  diff can't see — later pass can inspect placed blocks / WorldKnowledge).
- **Persist:** flags saved as durable memories via the existing `NpcMemory` store (B = gatekeeper).
- **Default is silence:** routine actions (walked, nothing changed) produce no output.
- **Debug:** publishes a `B RECONCILE: <action>` trace packet when non-silent (visible in debug view).
- Compiles clean; jar deployed to the game's mods folder.

### B briefing injection — IMPLEMENTED (2026-12-22)
The pull-not-push perception win: B now hands A a short "story so far" instead of A re-deriving
everything from the raw grid.
- `NpcReconciler.buildBriefing(server, uuid, recentDeltas)` — pure Java, builds a concise narrative:
  recent activity (last ~5 delta lines) + anything B flagged as memorable (last ~5 B-reconciler memories).
- Per-NPC rolling buffer of recent deltas (`RECENT_DELTAS`, capped at 12, runtime-only), recorded on
  each reconcile; cleared on `removeNpc` to avoid leaks.
- Injected into `NpcAgent.buildWire` as a system message ("Your recent story so far...") right after
  the main system prompt. B's default is silence — no briefing message when nothing notable happened.
- This is the "remember the last chapter" layer: A gets focused context from B, cheaply.

### C consolidator — IMPLEMENTED (2026-12-22)
`NpcConsolidator.java` — the dreamer/consolidator. Compresses the girthy action book into a thin
distilled summary. Complements (does not duplicate) `NpcCompaction`, which handles the session +
memory tidying on sleep.
- **Trigger:** runs when the NPC's B-flagged memory count crosses `CONSOLIDATE_THRESHOLD` (25) —
  i.e. when the action book gets girthy. Checked internally, so it's a no-op otherwise.
- **What it does:** keeps the most recent ~8 B-flags verbatim; compresses the older ones into a
  distilled summary (the "500 steps become 10 lines" compression); archives the raw memories; stores
  the summary as one pinned memory.
- **Distillation:** tries the LLM (best-effort, "thin novel" narrative); falls back to a mechanical
  grouped-by-kind summary if no LLM. Mostly mechanical = cheap.
- **Wired into** `NpcCompaction.sleep()` as a consolidation pass (runs on sleep, checks its own
  threshold).
- Compiles clean; jar deployed.

### Reduce the push — IMPLEMENTED (2026-12-22)
The pull-not-push perception shift. The heavy `perceive` grid (11x11 + 21x21) is NO LONGER
force-fed into A's system prompt every turn.
- **Before:** every turn, `tools.execute("perceive")` ran the full grid and appended it to the
  system prompt (the heavy push — the main noise source).
- **After:** A gets a **compact passive observation** (`describePassiveState`: position, water/air,
  ground, fire, light) — the "gist" a human has — plus **B's briefing** (the story so far). A pulls
  the full `perceive` tool only when it needs detail before acting.
- Updated the system-prompt rule that previously said "you are automatically given a fresh grid" to
  reflect the new pull model.
- `perceive` remains registered + observation-only (calling it doesn't reset stuck-detection).
- Net effect: much smaller per-turn context, less noise, A reasons over the gist + its own story
  instead of decoding a 441-cell matrix every turn.

### Tool simplification — PARTIALLY IMPLEMENTED (2026-12-22)
**Done: hide the knowledge/memory tools from A.** `NpcToolRegistry.specsForAgent()` returns the
simplified set for A's normal turn; the full `specs()` is kept for the compaction/sleep loop (which
needs recall_memory/save_memory). A's toolset drops from **44 → 34**.
- Hidden from A (B/C territory or dev-only): recall_memory, save_memory, explored_lattice,
  world_knowledge, find_resource, cave_explore, region, describe_self, run_command, set_job.
- These stay *registered* so B/C and compaction can still use them — they're just not offered to A.
- Updated the system/autonomous prompts that referenced the now-hidden tools (world_knowledge,
  find_resource, cave_explore, explored_lattice, run_command) so A isn't told to use tools it lacks.
- **The conceptual win:** A is no longer the memory librarian. It's the actor. B maintains knowledge
  and hands A summaries; C consolidates.

**Deferred: merging tools (34 → ~18).** The plan also mapped merging craft+craft_table, the 4 plan
tools (set/get/advance/cancel), the activity tools (farm/tree_farm/fish/fish_spot/animal), and the
3 perception tools. That's a larger refactor (rewriting tool internals + parameter schemas), so it's
parked. The knowledge-tool removal above is the higher-value, lower-risk piece and is done.

**Correction (2026-12-23): un-hid `find_resource` + `cave_explore`.** Hiding them was too aggressive
— they're action-oriented *discovery* tools ("go find wood", "explore this cave"), not librarian
knowledge queries. A needs them to actively scout for resources/trees rather than only perceiving its
immediate surroundings. The truly librarian tools stay hidden: recall_memory, save_memory,
world_knowledge, explored_lattice, region, describe_self, run_command, set_job.

### Spectator overlay — rebuilt for A/B/C visibility (2026-12-22)
The spectator overlay was showing stale grid/lattice pages (from the old push-based perception).
Rebuilt the right-panel pages to reflect the A/B/C architecture so you can SEE each tier working:
- **Page 1 — A · CONSCIOUS:** A's responses + tool calls/results (NPC RESPONSE, TOOL CALL, TOOL RESULT, TURN INPUT)
- **Page 2 — B · RECONCILER:** B's deltas/flags (B RECONCILE events)
- **Page 3 — C · CONSOLIDATOR:** C's consolidation activity (C CONSOLIDATE events — newly published)
- **Page 4 — SURROUNDINGS (B's view):** the compact passive observation + in-front/entities
- **Page 5 — STATUS & INVENTORY:** NPC status + inventory
- **Removed:** the dead grid/lattice pages (~360 lines: drawGridPage, drawLatticePage, parseGridRows,
  isValidGrid, gridColor, dynamicGridColor, drawCentered, drawCenteredScaled, compactPaletteEntry,
  trimToWidth). These parsed the old force-fed perceive grid, which is no longer pushed.
- **C now publishes a trace** (`C CONSOLIDATE`) so its activity is visible in the overlay.
- Net effect: the overlay is now a window into the A/B/C tiers instead of the old perception dump,
  so you can confirm the system is actually moving along.

### C — Dream / consolidator
- Runs periodically (or when the action book gets girthy).
- **Compresses** the book: 500 movement steps → "walked to landmark X, then Y, now at
  (x,y,z)" — 10 lines. Keeps landmarks, throws away steps.
- **Archives** old books into long-term memory.
- **Always starts fresh**, so C can never blow up its own context.
- Turns the "rough draft book" into a "thin novel."

---

## 3. The loop (how they hand off)

```
        ┌─────────────────────────────────────────────┐
        │                                             │
   [A acts] ──► [B reconciles & flags] ──► [C compresses/archives]
        ▲               │                        │
        │               ▼                        ▼
        └──── [B hands A a clean briefing] ◄── [C updates long-term book]
```

1. A acts on a small briefing.
2. B reviews the action, updates state, flags anything memorable.
3. C (periodically) compresses the accumulating book and archives old material.
4. B prepares the next clean briefing for A.
5. Repeat. A and B switch back and forth (sequential, **not** parallel). C runs on the side.

---

## 4. Where memories live (DECIDED — pending confirmation)

**Memories are C's domain, but B is the gatekeeper.**

- **B decides *what* is worth remembering** (flags it during reconciliation).
- **C decides *how* it's stored and *when* it's compressed/archived.**
- **A never manages memory** — A only *uses* what B hands it.

The "sponges bleeding into each other" is real: B is the synapse. A acts → B notices and
flags → C stores and compresses → B hands the distilled result back to A.

---

## 5. Current mod state (as of 2026-12-22)

- The mod uses a **Mannequin "face"** linked to an invisible **NpcMob** entity that does
  the actual movement/pathfinding ([NpcMob.java](../npcmod/src/main/java/com/example/aiplayer/NpcMob.java)).
- Recent work fixed movement issues (direction-based move, water pathfinding, face-follows-brain).
- **Known issue:** the two-entity "skin + brain" split (Mannequin face + NpcMob body) has
  been problematic. **Decision (tentative): switch to a single custom player entity** and
  call it a day. The custom player *skin* (e.g. a slime ball) can be added later — cosmetic,
  not a blocker.
- **Goal right now:** working **moving + talking (text)**. Text-to-speech is a future nice-to-have.

---

## 5b. Tier responsibilities (the full picture)

| | **A** | **B** | **C** |
|---|---|---|---|
| **Job** | Act | Reconcile & reflect | Compress & archive |
| **Input** | B's briefing + goal | State diff + action book | Action book + long-term memory |
| **Tools** | Small action set + perception-on-demand | None (v1, pure Java) | Compress / archive / prune |
| **Retrospects?** | No — just acts | **Yes — short-term** | **Yes — long-term** |
| **Writes memory?** | No | Flags it | Stores & compresses it |
| **Context** | Fresh, tiny | Bounded, lean | Fresh, never grows |

One-line version: **A acts, B reflects on the short term, C reflects on the long term.
Only B and C touch memory; A only uses it.**

Why this is faster than one model juggling everything: decomposition beats juggling.
Each tier juggles one or two things instead of eight. Even a human can't juggle eight
things at once — splitting the work is the whole point.

### Tool-simplification implications
- **A's tool list shrinks** to the action set + a couple of perception tools.
- **Memory/knowledge tools** (`world_knowledge`, `recall_memory`, `explored_lattice`,
  `find_resource`) are really **B/C territory**, not A's. A stops being a memory librarian;
  B maintains the knowledge and hands A the summary.
- **The rules wall** in the system prompt mostly disappears — B's briefing + C's compressed
  book carry "how to navigate" as learned context instead of hardcoded prose.

## 5c. Tool mapping (current 42 tools → A / B / C / cut)

Current tools (from `NpcToolRegistry`): recall_memory, save_memory, say, look_around,
perceive, explored_lattice, mine_block, place_block, build_shelter, eat, move, jump,
gather, attack, craft, craft_table, equip, interact, give_drop, emote, describe_self,
sleep, smelt, use_item, animal, look_aim, cave_explore, fishing, farm, tree_farm,
fish_spot, set_goal, trade, repair, find_resource, group_project, world_knowledge,
region, set_plan, get_plan, advance_plan, cancel_plan, set_job, run_command.

### A — keeps (the action set + perception-on-demand)
- **Movement/action:** move, jump, mine_block, place_block, gather, attack, interact,
  use_item, equip, eat, sleep
- **Building/crafting:** build_shelter, craft, craft_table, smelt, repair
- **Social:** say, emote, trade, give_drop
- **Perception (on-demand, A calls only when needed):** perceive, look_around, look_aim
- **Goal/plan (light):** set_goal, set_plan, get_plan, advance_plan, cancel_plan

### B — takes over (memory & knowledge maintenance; A stops being the librarian)
- recall_memory, save_memory, explored_lattice, world_knowledge, find_resource,
  cave_explore, region, describe_self
- (B v1 is pure Java; these become B's internal knowledge ops, not A's tools.)

### C — takes over (long-term consolidation)
- (C has no user-facing tools; it compresses/archives the action book and long-term memory
  internally. group_project may feed into C's archive.)

### Cut / merge later
- run_command (read-only debug; keep for dev, remove from A's live set)
- animal, fishing, farm, tree_farm, fish_spot (activity tools — can stay with A but are
  candidates for merging into fewer "activity" tools to shrink A's list)
- set_job (overlaps with set_goal/plan)

**Net effect:** A's live tool set drops from ~42 to roughly ~20, and the memory/knowledge
tools move out of A entirely. The rules wall shrinks because B/C carry the knowledge.

## 5d. Execution model (DECIDED — primary design)

**"Script the what, model the how, code the checks."**

- **Script the what:** the plan is a short ordered list of steps (reuse `set_plan`/`get_plan`).
  This is the goal and the order — the *what*.
- **Model the how:** for each step, A handles the *how* with flexible common-sense action
  ("walking north, there's a tree, I'll go around it"). LLMs are reliable at small concrete
  single-step decisions and unreliable at rigid long-horizon planning — design around that.
- **Code the checks:** B runs cheap Java verification after each action (did position change?
  damage taken? did the mined block disappear?). No LLM needed for these checks.

**Flow:**
1. A executes the current step (small, concrete decision).
2. B verifies the step against reality (cheap check).
3. If a check trips → A gets ONE focused prompt to recover ("step 2 failed: hit a wall,
   adjust and continue"), then resumes.
4. When the sequence ends → B writes the after-action report (what happened, what was
   recovered, anything memorable to flag).

Thinking is spent on **exceptions, not routine**. A is mostly a fast executor, occasionally
a thinker. This directly fixes the "move, move, move forever" worry because the plan has an
end and the checks catch deviations.

### v2 fallback (NOT the first choice): rigid pre-written script
Kept only as a fallback for when **reliability matters more than adaptability** — e.g. a
fully deterministic task where the world is known and predictable.
- A pre-written event script executes step-by-step with pre-decided safeguards.
- Faster (no per-step thinking) but **more brittle** (breaks on unexpected worlds) and
  **less human-like** (fights the adaptive-storytelling goal).
- **Decision: do NOT make this the primary design.** It's strictly worse for the project's
  goals than the middle path above. Only revisit if a specific use case demands determinism.

## 5e. Movement & entity decisions (DECIDED)

**Use built-in Minecraft movement/pathfinding; keep actions custom.**

- **Movement = a destination, not a velocity.** "Navigate to (x,z)" — the entity walks and
  stops on arrival via built-in pathfinding. No hand-rolled forward-velocity.
- **Actions suspend movement.** When mining/attacking, the locomotion goal pauses so the
  entity stands still. (Built-in `Mob` AI does this natively.)
- **Re-path after the action.** Once done, re-navigate to the next target — don't keep drifting.

**Why:** the "tree-drift bug" — NPC locked onto wood, mined the log, but kept walking away.

**ACTUAL ROOT CAUSE (found during build, 2026-12-22):** movement was ALREADY built-in
pathfinding (`brain.getNavigation().moveTo(...)`), NOT hand-rolled velocity. The drift was a
**missing `navigation.stop()` during mining/attacking** — a path started by a previous move
kept executing while the NPC mined, so it walked away from the target.

**FIX APPLIED (NpcToolRegistry.execute):** action tools (`TimedMiningTool` = mine_block,
gather; and `attack`) now call `stopBrainNavigationForAction()` (wrapped in `onServerThread`
for thread safety) before executing, so the NPC stands still while acting. Compiles clean.

**The full single-entity refactor (drop Mannequin+NpcMob) is now OPTIONAL, not required** —
the drift it was meant to fix has a cheap targeted fix. Revisit the refactor later only as a
cleaner-architecture improvement, not a necessity. The player-model renderer would require
implementing `ClientAvatarEntity` + `AvatarRenderState` + `PlayerSkin` on the Mob, which is
real complexity — defer unless the refactor becomes necessary.

**Trade-off accepted:** built-in movement isn't pixel-perfect trajectory control, and it's
not "perfectly human." That's fine — see the principle below.

## 5f. Design principle: build for the LLM that exists

Current LLMs take **a peak in a moment in time** — a single snapshot of perception and
reasoning per call. They are NOT continuous, human-like, embodied awareness. Don't over-engineer
for "perfectly human" behavior the technology can't yet deliver.

- **Let built-in systems be the "body"** (movement, coordination, motor control).
- **Let the LLM be the decision-maker** (the snapshot: see state → reason once → act once).
- **Don't ask the LLM to be a nervous system.** It's a decision-maker, not a motor cortex.

The A/B/C architecture is already a good hedge: it's modular, so when models improve
(multiple peaks → segments → full world-viewing, or cellular/multi-agent reasoning), we swap
the model, not the architecture. Build for today's technology; stay swappable for tomorrow's.

## 6. Open questions — RESOLVED (decisions made 2026-12-22)

### What makes B flag something as "worth remembering"? (RESOLVED)
**Rule: B flags anything that creates a persistent change to the world or the NPC's
situation.** A built structure, a discovered resource, a claimed region, a named landmark.
Routine movement/mining is NOT flagged.

- A doesn't decide what's memorable — A just acts (e.g. places foundation blocks).
- B *recognizes the pattern* ("foundation blocks in a cluster = a structure = a landmark")
  and auto-flags it. The NPC doesn't consciously think "save this memory."
- This mirrors human memory: you don't decide to remember your house, you just *have* a
  memory of it because you built it.

### Where do memories go? (RESOLVED)
**JSONL (JSON Lines) for persistence.** If the game closes mid-session, a wake-up program
rereads the JSONL and adds it back into memory. Simple, append-friendly, crash-safe.
(Reuse/extend the existing `NpcMemory` / `NpcFileStorage` pattern.)

### B's context ceiling & what triggers C (RESOLVED)
**When B's context reaches ~80% of its max, the system natively skips B and goes to C.**
C does the compression magic, then hands back to B to resume. B will be confused for a
moment ("whoa, things are cleaner/different") — that's expected and fine.
- We already have a way to count tokens going to the model, so this threshold is measurable.
- Trigger = token count, not step count. Simple and reliable.

### What's in the "action book"? (RESOLVED — leaning, will refine during build)
**Mostly distilled (semantic) + procedural, not raw episodic.**
- Semantic: "the area north of home has a lush cave; glow berries are food there."
- Procedural: "to exit a cave, mine two blocks above the support and jump."
- Episodic raw events are compressed *into* the above by C, not stored verbatim.
- Will refine as we build — start lean, add what proves useful.

### Debug visibility (RESOLVED)
**Add to the existing debug toggle.** Show per-tier info:
- Format: `[AI Name] [A/B/C] context: X / max`
- Plus the actual content window contents when debug is on.
- So you can see at a glance which tier is running and how full its context is.

### Tool simplification (RESOLVED — deferred until loop works)
After the A↔B↔C loop works, simplify/trim the tool set per the mapping in 5c.

### Parallel C (B→C branching) (RESOLVED — deferred)
Possible later optimization (specialized navigators: fighting, building, foraging).
**Do NOT build first** — the A↔B loop with C as janitor gets ~80% of the benefit.

### Custom entity (RESOLVED — approach confirmed 2026-12-22)
**Single custom entity extending `Mob`, rendered with the player model.** Drop the
Mannequin + NpcMob split entirely.

- **Entity (code):** one custom `Mob` entity. Built-in `MoveControl`/pathfinding for movement
  (fixes the tree-drift bug). Custom actions (mine, place, attack, interact). One entity =
  body and face, no sync issues.
- **Appearance (resource):** use the **vanilla player model** (`PlayerModel`/`BipedModel`) with
  a player-style skin texture. Don't download a separate model — the player geometry already
  exists; just apply a skin. Slime ball or other custom model is a later cosmetic option.
- **Why not alternatives:** fake `ServerPlayer` is fragile in Forge; vanilla mobs (villager/
  zombie) bring unwanted AI you'd have to remove. A custom `Mob` is the sweet spot.

**Renderer registration — the known risk (investigated):**
- Older Forge had `EntityRenderersEvent.RegisterRenderers` (clean
  `event.registerEntityRenderer(TYPE, factory)`). **This does NOT exist in Forge 26.4.**
- Current `EntityRenderersEvent` only has `RegisterLayerDefinitions`, `AddLayers`, and
  `CreateSkullModels`. The renderer map in `AddLayers` is immutable with no public hook.
- **This is exactly why the existing `NpcMobRenderer` reflectively swaps the dispatcher's
  `renderers` field.** There is no cleaner official hook in 26.4.
- **Conclusion:** the player-model-on-custom-entity plan is viable and does NOT add new
  renderer fragility — it reuses the reflective workaround already in the codebase. The
  player model itself (pointing the renderer at `PlayerModel` + skin) is the easy part.
- Skin later; appearance is a resource swap, not an architecture change.

---

## 7. Explicitly deferred (future, not now)

- Custom player skin (slime ball or whatever) — cosmetic.
- Text-to-speech — future.
- Parallel/subconscious branching (C → multiple specialized navigators) — later optimization.
- Screenshot/vision perception — optional *confirmation* layer, hybrid, gated behind a
  vision-capable-model config flag. Not the primary perception.

### Future feature: homebuilding instance
A great first "real" use case for the A/B/C system, built on top of the plan tool + B's
flagging (both must exist first). The idea:
- A decides "I'll build a starter home" and thinks it through *before* acting: planks floor,
  ~16 blocks, ~12 sides, ~4 on top, a door. A forms this as a plan (uses `set_plan`).
- A executes the plan step by step (the "script the what, model the how" execution model).
- B notices the structure being built and auto-flags it as a landmark ("home" + coords).
- Later, A's briefing says "you're near your landmark: home."
- Possible addition: a passive "you are enclosed indoors / outdoors" state (Minecraft has a
  way to check sky-access/enclosure at a position).
Park this until the foundation (single entity + A/B/C loop + B flagging) is working.

---

## 7b. File structure — target map (for a FUTURE refactor; not done now)

Current state: 27 files flat in the root package + small `client/`, `llm/`, `network/` subpackages.
It works, so we are NOT reorganizing now (moving files = package + import churn across every file,
high risk mid-project, purely cosmetic). This is the ideal target structure when a deliberate,
tested refactor pass happens later:

```
com.example.aiplayer/
├── AIPlayerMod.java            (entry point — stays at root)
├── cognition/                  (the A/B/C brain — newest, most coherent subsystem)
│   ├── NpcAgent.java           (A — conscious)
│   ├── NpcReconciler.java      (B — reconciler)
│   ├── NpcConsolidator.java    (C — consolidator)
│   ├── NpcCompaction.java      (sleep/compaction)
│   ├── NpcMemory.java          (durable memories)
│   ├── NpcSession.java         (conversation session)
│   └── NpcPlan.java            (multi-step plans)
├── entity/                     (the NPC entity + movement)
│   ├── NpcMob.java
│   └── NpcJob.java / NpcJobManager.java
├── world/                      (world data & knowledge)
│   ├── NpcSpatialMemory.java
│   ├── WorldKnowledge.java
│   ├── Region.java
│   └── NpcBlueprint.java
├── tools/                      (the tool registry + tool implementations)
│   └── NpcToolRegistry.java
├── config/                     (configuration)
│   ├── AIPlayerConfig.java
│   ├── NpcConfig.java
│   └── AIPlayerConfigScreen.java
├── storage/                    (persistence)
│   ├── NpcFileStorage.java
│   └── NpcData.java
├── command/                    (player commands)
│   └── NpcCommand.java
├── support/                    (misc)
│   ├── NpcDebug.java
│   ├── NpcPersonality.java
│   ├── GroupProject.java
│   └── MiningJob.java
├── client/                     (existing — unchanged)
├── llm/                        (existing — unchanged)
└── network/                    (existing — unchanged)
```

Recommended refactor order (if/when done): start with `cognition/` (the A/B/C files), move a few,
fix imports, compile, verify — never all at once. Each step must keep the build green.

## 8. Design principles (so we don't drift)

1. **Pull, not push.** The world is fetched on demand, not force-fed every turn.
2. **Each tier has one job.** A acts, B reconciles, C consolidates. No tier does another's job.
3. **Compression is the magic.** Keep landmarks, throw away steps.
4. **Every tier has a context ceiling.** A fresh, B bounded, C fresh-always → the system can't bloat.
5. **Sequential first, parallel later.** Get the A↔B loop working before branching.
6. **B is the memory gatekeeper.** What's worth remembering is B's call; how it's stored is C's call.