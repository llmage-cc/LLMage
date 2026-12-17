# AGENTS.md — LLMage (XMage LLM Integration)

Guidelines for AI coding assistants working on this codebase. Based on principles from
[mage-bench](https://github.com/GregorStocks/mage-bench), adapted for this project.

## Project Overview

**LLMage** (llmage.cc) is a fork of [XMage](https://github.com/magefree/mage) with
LLM-powered AI opponents. Work normally falls into three areas:

1. **LLM Player plugin** (`Mage.Server.Plugins/Mage.Player.LLM/`) — a server-side
   `ComputerPlayer` that delegates decisions to an external LLM.
2. **Legacy web client** (`Mage.WebProxy/`) — an opt-in Jetty WebSocket proxy and
   React frontend. The deployed web client is the separate LLMage-Nexus client.
3. **Core XMage fixes** — minimal, well-documented changes to `Mage.Server`,
   `Mage.Common`, `Mage.Client`, and related modules that support LLM/web features.

See `LLM-README.md` for user-facing setup and `docs/README.md` for the user, operator
and developer documentation. Read the scoped file for the area you touch:

- [LLM player and tournaments](Mage.Server.Plugins/Mage.Player.LLM/AGENTS.md)
- [Legacy WebProxy, build flavors, and wire compatibility](Mage.WebProxy/AGENTS.md)
- [Server RPC debugging and logging](Mage.Server/AGENTS.md)
- [Operational scripts, deployment, and runtime configuration](scripts/README.md)

## Build System

```bash
mvn clean install -DskipTests             # Full default-reactor deploy build
mvn test -pl Mage.Tests                  # JUnit tests
mvn test -pl Mage.Tests -Dtest=LLMBasicTest
mvn test -pl Mage.Tests -Dtest="LLM*"
```

Always use `-DskipTests` for a deploy build; run tests separately. `Mage.WebProxy`
is not in the default reactor. Its `-Pwebui -Pllmage` build and `-Pstock` counterpart
are documented in `Mage.WebProxy/AGENTS.md`; `-Pllmage` is not needed for the default
reactor build.

Convenience targets in the root `Makefile`: `make build` (install + package) and
`make test` (with `-Dxmage.dataCollectors.printGameLogs=false`).

If stale `target/` output causes classloading errors or `NoSuchMethodError`, run
`mvn clean` before rebuilding. Check artifact timestamps with:

```bash
stat --format='%y' Mage.Server/target/mage-server-1.4.63.jar
```

## Deploy and Run

Use `scripts/deploy-release.sh` rather than a hand-picked JAR copy list:

```bash
mvn clean install -DskipTests
(cd Mage.Server && mvn package assembly:single -DskipTests)
scripts/deploy-release.sh
```

The assembly supplies the runtime JAR list; the script sources loadable JARs from
module `target/` directories or `~/.m2`, places them under
`Mage.Server/release/{lib,plugins}`, and verifies project JARs against build output.
The legacy proxy is staged only after its explicit `-Pwebui -Pllmage` build, with
`XMAGE_WEBUI=1 scripts/deploy-release.sh`.

Do not omit `mage-sets`: without it the server loads zero cards and restart-loops.
Run `scripts/bootstrap-plugins.sh` after deployment and restart the server/client so
the JVM does not retain old classes. The repository ships source, not a pre-built
release tarball; see `INSTALL.md`.

Operational entry points:

- `scripts/start-server.sh` — canonical LLM configuration; also archives logs and
  bootstraps plugin symlinks.
- `scripts/start-server-charm.sh` — hosted-provider launcher. API keys come from
  `$XMAGE_KEY_FILE` outside the repo, never an in-repo key.
- `scripts/launch-rig-detached.sh` — preferred local launcher; its detached process
  survives shell-session teardown. Do not launch a long-lived server as a plain child.
- `scripts/run-bot-game.sh` and `scripts/monitor-games.sh` — bot-game execution and
  monitoring.

See `scripts/README.md` for provider/model defaults, environment-overridable settings,
deployment internals, and all operational scripts.

**Deck format pitfall:** use `.txt` decklists, not plain-name `.dck` files.
`DckDeckImporter` silently skips lines without `[SET:NUM]`; a plain-name `.dck`
imports as a zero-card deck and can cause the same restart loop as missing `mage-sets`.

## Testing

When changing Java code, add or update tests in `Mage.Tests/` and run the relevant
classes. XMage fixtures use `CardTestPlayerBase`; the LLM variant is
`CardTestPlayerBaseLLM` under `Mage.Tests/src/test/java/org/mage/test/LLM/`.

The save-surface UID gates do not run under `make test` or plain `mvn test`. After
changing a class that can reach a `.game` stream, build the gate modules and run both
the per-class pin/allowlist gate and the full manifest gate:

```bash
mvn -pl Mage,Mage.Common,Mage.Server -am install -DskipTests
make check-serial-uid
```

`make check-serial-uid` runs `scripts/check-serial-uid-drift.sh` and
`scripts/check-save-uid-manifest.sh`; the manifest gate checks every save-surface class
against the persisted manifest. `make check-serial-uid-selftest` is the negative
control. It temporarily perturbs and restores `CardState.java` and needs
`XMAGE_GAME_FIXTURES` pointing at a directory of `.game` saves for its bounded-run
checks (the repository tracks only one pre-game fixture). Do not run it in a dirty
worktree. See [scripts/README.md](scripts/README.md#save-surface-uid-gates-and-recovery).

## Test Failures

**Do not rerun tests merely to work around a failure.** Find and fix the root cause.
Common traps in this project:

- Serialization must not mutate live game objects. The old
  `stripAbilitiesForSerialization` behavior in `saveGame` broke later games and was
  removed; best-effort `NotSerializableException` handling is intentional.
- `CardView.getSpellAbility()` can return null; null-check it.
- Tournament sub-table cleanup is intentional: `isMatchTableStillValid` returns true
  for `tournamentSubTable`. Do not “fix” that behavior.

## Coding Style: Fail Fast

**Never add graceful fallbacks, silent defaults, or backwards-compatibility shims.**
If something fails or is missing, crash immediately with a clear error. Do not invent
fallback behavior, even if it seems safe or helpful. This includes:

- defaulting when a required config/file/path is missing;
- catching exceptions and continuing with degraded behavior;
- retaining old code paths solely for compatibility;
- swallowing an exception and returning a “reasonable” default.

If such behavior genuinely seems right, **stop and explicitly ask the maintainer**.
For an approved temporary migration shim, add machine-readable expiration metadata:

```java
// TODO(shim): expires=2026-09-01 Delete once all callers use the new API.
// TODO(shim): expires=issue:mana-tap-control Delete once mana plans are done.
```

Do not add an unlabeled shim.

```java
// Bad: hides the bug
try {
    result = session.sendPlayerString(gameId, choice);
} catch (Exception e) {
    result = false;
}

// Good: surfaces the bug
boolean result = session.sendPlayerString(gameId, choice);
if (!result) {
    throw new IllegalStateException("sendPlayerString failed for choice: " + choice);
}
```

## Branches and Shared Checkouts

Create descriptively named feature branches from `master`, such as
`llm-mana-tap-control` or `fix-serialization-mutation`.

Before branching or editing, check `git status --short` and `git worktree list`. Use a
separate worktree for parallel units, never switch another session's worktree, and
stage only explicit paths when committing.

## Issues

**File issues for bugs you discover**, even if you are not fixing them. Include a
description, reproduction steps, and severity so future sessions do not repeat the
investigation. Use the repository's GitHub issue tracker; do not commit issue files
to the tree.

## Notes for Future Agents

Keep durable observations in the commit message or a GitHub issue — the narrative of
a change belongs with the change, not in a dated progress log. Useful things to
record:

- debugging sessions that took hours, so the next agent does not repeat the journey;
- XMage upstream quirks that affect our code;
- build/deploy pitfalls discovered the hard way.
