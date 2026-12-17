# scripts/ — operational scripts for LLMage

Every operational script (launchers, deploy, monitoring, test tooling) lives here —
run them from the repo root, e.g. `bash scripts/start-server.sh`. All scripts resolve
the repo root from their own location, so they work from any CWD.

`clean_dbs.sh` remains at the repo root on purpose: it is an upstream XMage file,
and moving tracked upstream files creates conflicts on every upstream sync.

## Server / client / proxy

| script | what it does |
|---|---|
| `start-server.sh` | **Canonical LLM configuration point.** Archives old logs, bootstraps plugin symlinks, starts the server (`:17171`). Env-overridable models/effort/dialects; keys via env only. |
| `start-server-charm.sh` | Hosted-deployment launcher: `XMAGE_LLM_PROVIDER=charm` (default), `ollama`, or `commandcode`; reads the API key from `$XMAGE_KEY_FILE`, exports shared model/endpoint/effort to both seats, wires the P1 runtime environment, and delegates to `start-server.sh`. Command Code requests include the `x-cmd-zdr: 1` routing header. |
| `start-client.sh` | Desktop Swing client (`Mage.Client/release/lib/*`). |
| `start-proxy.sh` | Web proxy (`:8090`); needs built frontend + proxy JAR. IPv4-stack fix included; hosted-deployment toggles via env. |
| `launch-rig-detached.sh` | Detached rig: `start-server[-charm].sh` + `start-proxy.sh` via setsid (survives shell-session teardown); docker-cgroup-aware pre-flight guards. `--plain` selects plain defaults, `--no-proxy` skips the proxy, and `--proxy-only` attaches just the proxy to a running server. Polls for the server JVM up to `RIG_BOOT_TIMEOUT` seconds (default 180), then for the proxy for 20 s. |
| `launch-proxy-detached.sh` | Detached proxy only (same guard design). |
| `bootstrap-plugins.sh` | Recreates `plugins/` symlinks from release JARs; fails loudly on dangling links. |
| `deploy-release.sh` | Maven-assembly-driven deploy into `Mage.Server/release/` with per-JAR md5 verification. |
| `archive-logs.sh` | Rotates `gamelogs/`, `gamesHistory/`, `*.log` into `oldlogs/` (run by `start-server.sh`). |
| `backup.sh` | Zstd tarball of the source tree (excludes images/builds/logs/data). |
| `clean_dbs.sh` | *(upstream, repo root)* wipes cards H2 DB files. |
| `migrate-h2-db.sh` | Offline H2 1.4.x → 2.x export/import of one persistent DB. Java opens only a restrictive, hash-checked working copy; schema metadata and every table row count must match (never row contents). Migrate `authorized_user.h2` and `feedback.h2` when present; rebuild derived cards. Rehearse boot/login/game/save-reload in the copy before a retained-backup atomic cutover with owner/mode restoration. |

## Configuration and startup

`start-server.sh` maps the `xmage.llm[2].*` properties to JVM `-D` flags. Only
assignments written as `${VAR:-default}` are environment-overridable. Export
`LLM1_MODEL`, `LLM1_EFFORT`, `LLM1_THINKING_DIALECT`, `LLM1_API_DIALECT`, and similar
variables to override them, or edit the script. Current model/effort defaults are
`gemma4:31b-cloud`/`high` and `deepseek-v4-flash:cloud`/`max`; these are intentional.

Fixed assignments such as `LLM1_STREAM="true"`, `LLM1_VERBOSE="true"`,
`LLM_CONV_MAX_EXCHANGES="0"`, and `LLM_MAX_TOKENS="65536"` are script defaults, not
environment overrides; change them in the script. The launcher also archives old logs
and bootstraps plugin symlinks, so use it rather than invoking `java` directly.

After changing effort or dialect values, confirm that the next table join logs
`LLM dialect probe OK (<model>, apiDialect=…, thinkingDialect=…, effort=…)` with the
intended values. Per-seat web overrides use `applyOverrides()` and write only non-null
fields, so “server default” retains the launcher value. See
[`Mage.Player.LLM/AGENTS.md`](../Mage.Server.Plugins/Mage.Player.LLM/AGENTS.md) for the
player-side lifecycle.

`start-server-charm.sh` reads the key from the file named by `$XMAGE_KEY_FILE` (outside
the repo) and exports it as `LLM1_KEY`/`LLM2_KEY`. `XMAGE_LLM_PROVIDER` selects:

- `charm` (default, `hyper.charm.land`),
- `ollama` (`ollama.com`), or
- `commandcode` (`api.commandcode.ai/provider/v1`, GOAT plan).

Command Code model IDs are vendor-prefixed, for example
`deepseek/deepseek-v4.1-flash` and `z-ai/glm-5.3-flash`; `LLMClient` sends the
`x-cmd-zdr: 1` zero-retention header to that host. There is deliberately no in-repo
key fallback. Never add keys to `start-server.sh` or another repository file.

## Deployment

Default reactor deployment:

```bash
mvn clean install -DskipTests
(cd Mage.Server && mvn package assembly:single -DskipTests)
scripts/deploy-release.sh
```

To include the opt-in legacy web proxy, use a clean full build with both profiles and
opt in at deployment:

```bash
mvn clean install -DskipTests -Pwebui -Pllmage
(cd Mage.Server && mvn package assembly:single -DskipTests)
XMAGE_WEBUI=1 scripts/deploy-release.sh
```

`deploy-release.sh` uses `Mage.Server/target/mage-server.zip` as the runtime JAR
**file list**, not as a source of JAR bytes. It sources each JAR from the appropriate
module `target/` or `~/.m2`, checks that it is loadable, and md5-verifies the project
JARs against their build outputs. This is why a hand-picked copy list is insufficient:
it normally omits the player/game/tournament/deck plugins that
`bootstrap-plugins.sh` resolves through `release/lib/`.

The Maven assembly places player/game plugins in its own `plugins/`, while bootstrap
reads them from `release/lib/`. The deploy script therefore copies those plugins to
`release/lib/`; the LLM player and optional legacy proxy belong in `release/plugins/`.
`release/lib/` is not tracked. Do not omit `mage-sets`, and do not copy JARs to the
top-level `release/` directory.

<details><summary>Manual core-JAR examples (the script automates the complete set)</summary>

```bash
cp Mage.Server.Plugins/Mage.Player.LLM/target/mage-player-llm.jar \
   Mage.Server/release/plugins/mage-player-llm-1.4.63.jar
cp Mage.Server/target/mage-server-1.4.63.jar \
   Mage.Server/release/lib/mage-server-1.4.63.jar
cp Mage.Client/target/mage-client-1.4.63.jar \
   Mage.Client/release/lib/mage-client-1.4.63.jar
cp Mage/target/mage-1.4.63.jar Mage.Server/release/lib/mage-1.4.63.jar
cp Mage.Common/target/mage-common-1.4.63.jar Mage.Server/release/lib/mage-common-1.4.63.jar
cp Mage.Sets/target/mage-sets-1.4.63.jar Mage.Server/release/lib/mage-sets-1.4.63.jar
# Only for an explicitly staged legacy proxy:
cp Mage.WebProxy/target/mage-web-proxy-1.4.63.jar \
   Mage.Server/release/plugins/mage-web-proxy-1.4.63.jar
```

The current release is 1.4.63-V2; JAR filenames use `1.4.63`. The script reads the
version from the root pom's `<mage-version>`, removes old versioned JARs, and refuses
duplicate versions of one artifact.

</details>

After deployment, run `scripts/bootstrap-plugins.sh` and restart the server/client so
no JVM retains old classes. The repository ships source only; see `INSTALL.md`.

## Bot-game testing

| script | what it does |
|---|---|
| `run-bot-game.sh` | Headless LLM-vs-LLM game via `BotGameRunner` (exit 0 complete / 1 start fail / 2 timeout). |
| `pipeline.sh` | Full loop: ensure server → bot game → analyze postgame. |
| `analyze-postgame.py` | Extracts bug claims from postgame reviews, cross-checks known false positives; classifies thinking visibility per seat (reports `hidden reasoning: N tokens`, suppresses the missing-thinking warning for hidden-thinking seats via marker or `--hidden-thinking-seat`). |
| `pick-random-setup.py` | Random format/deck/model selection for autonomous testing (needs local Ollama for the pool). |
| `monitor-games.sh` | One-shot game-stall/error monitor. |
| `monitor-watch.sh` | Background watcher for parallel Bo3 matches. |
| `diag-rollback-prompts.py`, `verify-rollback-replay-e2e.py` | Replay/rollback diagnostics (2026-09-21). |
| `webtest-deck.txt` | 63-card vanilla test deck for web-UI tests (MTGO-style text list, bare names). |

## Replay maintenance

| script | what it does |
|---|---|
| `replay-codec-migrate.sh` | One-time gzip→zstd conversion of `saved/*.game` (2026-09-24 codec switch; streamed, byte-exact verified, idempotent). |
| `replay-retention.sh` | Prunes replay pairs by size/age policy, oldest first — **dry-run by default**, `--apply` to delete. Pairs stay consistent; see `--help`. |
| `verify-replay-retention.sh` | Self-contained fixture harness for `replay-retention.sh` (no server/docker; temp trees under `$TMPDIR`). |
| `verify-replay-llm-crossgame.sh` | Offline harness for cross-game `replayLLMData` scoping: Bo3 manufacture on the engine's player-reuse path, corpus walk (`--corpus DIR`), injected-defect selftest, and a walk of the committed pre-game fixture (`scripts/fixtures/replay-pregame.game`, phase [4]). The walk still asserts that the `misbound_pre_save` beginStep family is limited to the characterized cleanup-step shape. No server/network; compiles against the built tree. |

### Save-surface UID gates and recovery

Build the gate modules first with `mvn -pl Mage,Mage.Common,Mage.Server -am install -DskipTests`; these checks use the built classes and need no server or network.

| script | what it does |
|---|---|
| `check-serial-uid-drift.sh` | Per-class Serializable pin/allowlist gate. `--changed [BASE]` delegates phase 2 to the full manifest gate; `--update-allowlist` regenerates `serial-uid-allowlist.txt`. |
| `check-save-uid-manifest.sh` | Recomputes every save-surface class's UID and fails on drift, additions, removals, or unresolved rows. Use `--write-manifest [--reference DIR]` for deliberate regeneration, `--affected-saves DIR...` for a bounded corpus compatibility audit, and `--self-test` for the negative control. |
| `gen-serial-oracle-cp.sh` | Generates `scripts/.serial-oracle-cp.txt`, the runtime dependency classpath shared by the UID oracles. |
| `self-test-save-uid-manifest.sh` | Negative control invoked by `check-save-uid-manifest.sh --self-test`; temporarily perturbs and restores `CardState.java`, so do not run it in a dirty/shared worktree. |
| `replay-uid-recover.sh [--in-place] <file-or-dir>...` | Converts older `.game` saves to this build's stream UIDs. Default writes `*.recovered.game`; `--in-place` overwrites and keeps a first-time `.orig` copy. Requires the Mage.Server build output. |
| `SerialOracle.java`, `SerialSaveScope.java` | JVM `ObjectStreamClass` drivers behind the two UID gates; normally invoked by the shell wrappers rather than directly. |
| `serial-uid-manifest.txt`, `serial-uid-allowlist.txt`, `save-uid-roots.txt` | Generated save-surface UID map, unpinned-class allowlist, and optional local reference-corpus paths consumed during deliberate manifest regeneration. |

## Card data

| script / file | what it does |
|---|---|
| `refresh-mtgjson-pin.sh` | Deliberate refresh of the pinned MTGJSON dataset: downloads the current `AllPrintings.json.zip` and `AtomicCards.json.zip`, then prints the new `Mage.Verify/mtgjson-pin.txt` lines and the staging steps. It changes nothing by itself; verify the staged bytes with `sha256sum` before committing the pin. |
| `Mage.Verify/mtgjson-pin.txt` | SHA-256 record of the dataset the `Mage.Verify` card-data audit reads from `-Dxmage.mtgjson.dir`. The service verifies no checksum, so the pin is a manual provenance record; never hand-edit it. |

The pinned-dir audit is a local Maven invocation, not a workflow in this tree; see
`docs/developer-guide/testing.md` (Card-data verification) for the command and the hard-error
behavior of a missing or unreadable dataset directory.

## Live verification harnesses (web/LLM)

End-to-end drivers that exercise the REAL web-proxy path against a local stack (several
against `mock-llm-sideboard.py`), used as end-to-end gates. Each harness has its own
reserved ports — do not run two at once.

| script | what it does |
|---|---|
| `mock-llm-sideboard.py` | Strict OpenAI-compatible mock for live LLM-seat tests: deterministic answers per prompt class; `MOCK_STALL_REFLECTION_SECONDS=N` holds the post-game reflection (marker `[REFLECTION-STALL]`). |
| `verify-llm-sideboard-live.{py,sh}` | Live LLM-seat Bo3 driver: raw-WS human seat + a `COMPUTER_LLM` seat against the strict mock; asserts the sideboard-summary + postgame files. |
| `verify-early-submit-repro.{py,sh}` | Measures the game_over→SIDEBOARDING race (base vs fixed legs; `--expect-fixed`). |
| `verify-run-bot-game-host.sh` | No-server check of `run-bot-game.sh`'s default host handling (docker-bridge substitution trap). |
| `verify-reason-field-live.sh` + `reasonverify-{launch-stack.sh,live-driver.py,postchecks.py,teardown-stack.sh}` | Ask-reason REASON-line verification: flag-on wire shapes → transcript assertions; flag-off byte-identity vs the pre-feature build; hostile-shape legs. |
| `verify-postgame-reflection-async.sh` (+ `-launch.sh` / `-teardown.sh`, `.py` driver) | Async post-game reflection E2E: control leg (postgame files ARE written) + stall leg (match proceeds while the reflection is held). |
| `VerifyReplayLlmCrossgame.java` | Driver behind `verify-replay-llm-crossgame.sh` (cross-game `replayLLMData` scoping). |
| `prod-chain-llm-driver.py` | Production TLS-chain smoke driver: human + mock-backed `COMPUTER_LLM` table, provider POST/state/turn assertions, and concede cleanup. Requires `--token`; optional host/mock/log controls are in `--help`. |
