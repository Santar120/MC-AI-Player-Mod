# Contributing to AI Player

Thanks for your interest in contributing! This mod is an open, community-extensible foundation
for LLM-driven Minecraft NPCs. Contributions of all sizes are welcome — bug fixes, new tools,
better prompts, documentation, and performance improvements.

## Ground rules

- **Maintenance is community-led.** The original maintainer is stepping away. Pull requests may
  not be reviewed or merged; forks are welcome for continued development.
- **Keep it open.** This project is GPL-3.0. By contributing, you agree that your contributions
  will be licensed under the same terms.
- **Be kind.** Follow common sense courtesy in issues and PRs.

## Ways to contribute

- **New tools** — add a tool to `NpcToolRegistry` so the LLM can do something new (build, farm,
  fight, etc.). Tools are the main extension point.
- **Better behavior** — improve prompts, planning, memory, or the sleep/compaction cycle.
- **Bug fixes** — especially fairness issues (the NPC should never "cheat": no seeing through
  walls, no breaking many blocks at once, etc.).
- **Docs** — the README, command reference, and architecture doc all need love.

## Getting set up

1. **Fork** the repository on GitHub, then clone your fork:
   ```bash
   git clone https://github.com/<your-username>/MC-AI-Player-Mod.git
   cd MC-AI-Player-Mod
   ```
2. **Requirements:**
   - Java 25 (set `JAVA_HOME` to a JDK 25)
   - Minecraft 26.4 + Forge 67.0.4 (for testing in-game)
   - An OpenAI-compatible LLM server (llama.cpp or Ollama) for testing autonomy
3. **Build:**
   ```bash
   cd npcmod
   ./gradlew clean build -x test
   ```
   From the repository root, the jar lands in `npcmod/build/libs/` (or `build/libs/`
   when viewed from inside `npcmod`). Drop it into your `mods/` folder to test.

   > Always use `clean build` — incremental builds have produced empty jars.

## Making changes

1. Create a branch: `git checkout -b my-feature`
2. Make your change. Keep it focused — one feature or fix per PR.
3. **Test in-game.** This mod is very behavior-driven; a change that "compiles" may still behave
   badly. Play a world and confirm it works (and doesn't break fairness or cause loops).
4. Commit with a clear message. If you used an AI assistant to help, that's fine — just make sure
   you understand and have tested what you're submitting.
5. Push your branch. You may open a **pull request** against `main` to share the change, but there
   is no guarantee it will be reviewed or merged. If the project is inactive, continue development
   in your fork.

## Pull request checklist

- [ ] The mod builds cleanly (`./gradlew clean build -x test`)
- [ ] You tested the change in-game
- [ ] The change doesn't introduce "cheating" behavior (wall-hacks, instant multi-block breaks, etc.)
- [ ] No secrets, personal paths, or credentials are included
- [ ] You updated docs if the change affects user-facing behavior

## Code style

- Match the surrounding code (this is a small Java codebase; consistency matters more than style).
- Comment *why*, not *what* — the codebase favors explaining design decisions.
- Keep new tools' descriptions clear; the LLM reads them to decide when to use a tool.

## Reporting bugs

Open an issue with:
- Minecraft / Forge / Java versions
- What you did and what happened
- Relevant log output (`logs/latest.log`) — redact any personal info (API keys, server URLs)

Thanks for helping make AI Player better!