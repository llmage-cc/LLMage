# AGENTS.md — LLM Player

Scope: `Mage.Server.Plugins/Mage.Player.LLM/` and LLM-specific behavior in tests,
desktop/web seat configuration, and tournaments. Repository-wide build, fail-fast,
and testing rules are in the root `AGENTS.md`; user configuration is in
[LLM-README.md](../../LLM-README.md).

## Architecture and Lifecycle

- The LLM player is a **server-side plugin**, not a client. `LLMPlayer` extends
  `ComputerPlayer`, which extends `PlayerImpl`.
- **`fetchModelContextWindow()` must remain in `LLMPlayer.init()`** for normal
  server-key seats. It detects the model context from Ollama at startup; moving it
  breaks context-aware summarization. Client-key seats instead require the browser
  to supply the detected window, and test harnesses skip live detection.
- Keep deck-format validation enabled for **all** players, including AI/LLM. Never
  skip validation to work around an invalid deck.
- Conversation summarization compresses old history near the context limit. Preserve
  the `summarizeContextRatio`, `summarizeTargetRatio`, and
  `summarizeKeepExchanges` controls.
- Per-seat web overrides pass through `applyOverrides()` and write only non-null
  fields. A “server default” form value must continue to inherit the launcher's
  configuration.

## Game Log Capture

`GameImpl.informPlayers()` stays aligned with upstream. `LLMGameLogCollector`,
registered by `DataCollectorServices.init()`, captures events through
`state.addGameLog()`; do not re-add that call directly to `informPlayers()`.

`GameState.gameLogEnabled` defaults false. LLM seats enable it in
**`LLMPlayer.useDeck()`**, not `init()`. `GameController` also enables it for every
game when `saveGameActivated` is true so saved non-LLM games carry a replay log.
Accumulation is therefore a no-op only for games with neither an LLM seat nor saving
enabled.

## Provider and Thinking Dialects

The per-model property `xmage.llm[2].api_dialect` selects:

- `chat-completions` (default)
- `openai-responses`
- `anthropic-messages`

`ApiDialect`/`DialectCodecs` and the three codec classes own the wire protocols. An
unknown value fails at seat construction. The desktop dialog and WebProxy seat JSON
(`apiDialect`) expose the same control; old `.game` saves without the field normalize
to chat-completions.

Thinking controls include `xmage.llm[2].thinking_dialect` (`effort` or `budget`),
`thinking_max_tokens` (default 32768; 0 means no cap), `terse_answer_stop` (default
true), and `skip_thinking_probe` (default false; true for sandboxed CI). The startup
probe speaks the configured API dialect and rejects invalid thinking parameters at
seat creation rather than during a match.

After changing model, effort, or dialect configuration, confirm the next table join
logs the effective values:

```text
LLM dialect probe OK (<model>, apiDialect=…, thinkingDialect=…, effort=…)
```

## API Retry and Terminal-Failure Policy

`LLM_MAX_RETRIES = 5` bounds the five-attempt retry ladder:

- Retry IOExceptions and empty answers.
- Direct-provider HTTP 429/500/502/503/504 honor `Retry-After`, otherwise wait
  2 s → 4 s → 8 s → 16 s between the five attempts. Other direct 4xx fail immediately.
- Browser-reported 429/5xx use the browser's retryable classification.
- Ordinary priority failures log and pass after exhaustion. A client-key timeout at
  priority forfeits.
- Non-priority callbacks without a legal pass forfeit on exhausted, non-retryable,
  or dead-seat failures with `LLM_FAILURE`.
- Client-key timeout/missing-session shapes do not enter the five-attempt ladder;
  deck assessment re-issues its first timeout once.
- Sideboard failure submits the unchanged registered deck and quits the match.
- Local parse and prompt-assembly defects still fail fast.

Do not replace this callback-specific policy with a generic “retry then crash” rule.

## Tournament Specifics

- Join P1 first when P1 is AI; `NewTournamentDialog` collects decks and configs from
  P1 onward.
- `startTournament` accepts `READY_TO_START`.
- `TableManagerImpl.addPlayer` creates a fresh `LLMPlayer` copy and `Deck.copy()` for
  sub-tables, isolating state between rounds.
- Each `TournamentPlayer` carries its `LLMPlayerConfig` through the tournament
  lifecycle and into sub-table seats.
- Sub-table cleanup and `isMatchTableStillValid` behavior are intentional; see the
  root testing rules before changing them.

## Debugging Artifacts

LLM transcripts and post-game analysis live under `gamelogs/game_<hash>/`; structured
logs live under `gamelogsJson/`. Cross-check model claims against the complete game
log before changing player logic. Server log destinations and the classpath-order
trap are documented in [Mage.Server/AGENTS.md](../../Mage.Server/AGENTS.md).
