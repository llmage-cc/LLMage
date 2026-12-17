# AGENTS.md — Mage.Server

Scope: server RPC behavior, server-side diagnostics, and logging. Repository-wide
fail-fast and test rules are in the root `AGENTS.md`.

## XMage RPC Debugging

1. **`MageServerImpl.executeWithResult` catches `Exception` and rethrows a
   message-only `MageException`.** The client loses the stack trace. Our
   `handleException` logs the full trace server-side first, so check the server log
   for `RPC call failed` when the client receives a cause-less `MageException`.
2. **`catch (Exception)` misses `Error` subclasses** such as `NoSuchMethodError`,
   `NoClassDefFoundError`, and `StackOverflowError`. Use `catch (Throwable)` at RPC
   boundary code where those failures must be logged or translated.
3. **Silent `return false` paths need diagnosis.** When debugging, add an error log
   at relevant failure returns and temporary entry/step logs to find the silent path;
   do not turn temporary step instrumentation into permanent noise.
4. **`SessionImpl` uses JBoss Remoting bisocket transport.** Callbacks arrive
   asynchronously on listener threads. Protect shared callback-handler state with
   appropriate synchronization or volatile visibility.

The detached rig launcher redirects JVM stdout/stderr to
`/tmp/xmage-server-console.log`; that is the first place to look for the full RPC
trace. `mageserver.log` exists only when the server's own Log4j configuration wins
the root logger, as described below.

## Logging

Know which destination you are reading:

- **`/tmp/xmage-server-console.log`** — live server stdout/stderr from
  `scripts/launch-rig-detached.sh`, including verbose LLM output. It exists on every
  rig boot, is appended across boots, and is not rotated by that launcher.
- **`mageserver.log`** (repo root) — written only when the server's
  `log4j.properties` wins the root logger. Its appenders are `console, logfile`, with
  `logfile.File=mageserver.log`. `scripts/archive-logs.sh`, invoked by
  `start-server.sh`, rotates it to `oldlogs/mageserver_<ts>.log`.

Both `mage-server-<v>.jar` and `mage-web-proxy-<v>.jar` carry a root
`log4j.properties`. The proxy configuration has only `stdout`; the server
configuration has `console` and `logfile`. reload4j resolves the resource through
classpath enumeration, and directory order is not sorted. A proxy JAR in
`release/lib/` can therefore suppress `mageserver.log` entirely.

Check the boot lines:

```bash
grep "log appender" /tmp/xmage-server-console.log
# GOOD: - log appender: console | Level: INFO
#       - log appender: logfile | Level: INFO | File: mageserver.log
# BAD:  - log appender: stdout | Level: INFO
```

`scripts/deploy-release.sh` skips proxy JARs while populating `release/lib/` and
fails if one remains there. When the opt-in proxy is staged, it stays in
`release/plugins/`; `plugins/*` follows `lib/*` on the classpath, so the server's
configuration wins deterministically. `scripts/monitor-games.sh`,
`scripts/monitor-watch.sh`, and `scripts/pipeline.sh` fail loudly if `mageserver.log`
is absent while a server runs rather than reporting false zeros.

Other locations:

- `gamelogs/game_<hash>/` — LLM transcripts and post-game analysis.
- `gamelogsJson/` — JSON game logs.
- `gamesHistory/` — game-history records.
- `oldlogs/` and `oldlogs+saves/` — archived logs.

Verbose LLM mode logs `LLM request body: N chars` before API calls and
`LLM conversation summarized: X msgs -> Y chars` when compression fires.
