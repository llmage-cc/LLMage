# AGENTS.md — Legacy Mage.WebProxy

Scope: `Mage.WebProxy/`, its React frontend, and deployment of the legacy web UI.
This module remains supported for local rigs, desktop packaging, and official-server
use, but it is **opt-in** and is not the deployed LLMage-Nexus client.

## Build and Test

From the repository root:

```bash
mvn -Pwebui -Pllmage -pl Mage.WebProxy -am install -DskipTests
cd Mage.WebProxy/web/frontend/react && npm run build
```

`-Pwebui` adds the module to the reactor; a root `-pl Mage.WebProxy` command fails
without it. The frontend development server is `npm run dev`. The proxy defaults to
port 8090 and runs through `scripts/start-proxy.sh`.

Build flavors select source roots, not runtime toggles:

- **`-Pllmage`** — registers `/llm-relay` and writes manifest `LLMage-Build: true`.
- **`-Pstock`** — compiles the `LLMageRoutes` stub and writes `LLMage-Build: false`.
  Its companion stock frontend is built separately with `VITE_LLMAGE=false`
  (`__LLMAGE__` Vite define) so LLM UI is tree-shaken out.
  `Mage.WebProxy/scripts/build-stock.sh` performs and verifies both halves.
- **No flavor profile** — minimal/unit-test build with the same null seam.

Flavor activation is explicitly `-Pllmage` or `-Pstock`. Do not convert it to
property-based activation: a `!true` condition also fires when the property is absent.
A `-Pwebui` build without a flavor intentionally produces the minimal artifact.

Always clean before a deploy build after switching flavors. An incremental rebuild
can retain a stale seam class, yielding `LLMage-Build: true` with the stub and no
`/llm-relay`. Verify the class and, when live, the route:

```bash
unzip -p <jar> mage/webproxy/LLMageRoutes.class | strings | grep -q LLmRelayRoute
curl -X OPTIONS 'https://host/llm-relay?...'  # 404 means the stub was shipped
```

The React tree uses hand-rolled Node verification harnesses rather than a
Vitest/Playwright suite; check `web/frontend/react/package.json` for the applicable
scripts. This repository has no hosted build workflow, so after frontend changes build
the applicable bundle flavors and verify the served pointer/assets against fresh output.

## Runtime Capability Contract

Immediately after `connectStart`, `ServerCapabilities.probe` reads the server's own
`ServerState`: `llm` means `playerTypes` contains `COMPUTER_LLM`. The `connected`
message carries `{llm, p1, replayScrubber, replaySidecar, serverVersion, playerTypes}`.

This is a capability probe, not a fork/version/address discriminator. An LLMage
server reports `llm=true` even to a stock proxy; stock suppression is compile-time.
When `llm=false`, the frontend hides LLM tabs, seat options/configuration, and
Share-LLM-Chat. The proxy must also fail fast on crafted `fetch_models`,
`fetch_personalities`, `llm_decision`, `llm_error`, or `replay_seek` messages and
reject `COMPUTER_LLM`/`llmConfig` on table/tournament creation. Keep both UI and
dispatch gates when adding an LLM-only feature.

`GET /config` reports `{"hideServerTarget":…,"llmage":…}`.

## Wire Compatibility

`MatchView`, `Seat`, and `MatchOptions` serialVersionUIDs are pinned to the official
`xmage_1.4.62V1` values. Extra fork fields are safe because Java serialization matches
fields by name when the SUID matches. The pin was derived from tag commit
`eb69d05b88` by reading official classes with `ObjectStreamClass.lookup`; it remained
unchanged through `xmage_1.4.63V2`, whose merge changed only `MageVersion.java` among
those pinned classes.

If you touch fields in those classes, deliberately re-derive the pins rather than
letting them change accidentally. `WireCompatSuidTest` guards the values. Live checks:

- `Mage.WebProxy/scripts/verify-capability-gating.py` — legs a/b.
- `Mage.WebProxy/scripts/verify-capability-gating-legc.py` — local leg c.

Never send the fork-only `COMPUTER_LLM` enum constant to a stock server, and never
relax a same-release version gate to make an incompatible proxy connect.

## Run and Deploy

`scripts/start-proxy.sh` passes `-Djava.net.preferIPv4Stack=true`. On dual-stack
hosts, use `127.0.0.1`, not `localhost`, as the XMage server address; `localhost` may
resolve to `::1` while the server listens on IPv4.

`--bind <ip>` selects the proxy interface. For a non-localhost deployment, allow each
exact browser origin without editing `WebProxyServer.isAllowedOrigin()`:

```bash
XMAGE_PROXY_ALLOWED_ORIGINS=https://mage.example.com scripts/start-proxy.sh
# Equivalent JVM property: -Dwebproxy.allowedOrigins=https://mage.example.com
```

Multiple origins are comma-separated, normalized by trimming one trailing slash, and
matched exactly; wildcards are not supported. Localhost origins remain allowed.

To hide the connect form's Server/Port fields, set
`-Dwebproxy.hideServerTarget=true` and the required
`-Dwebproxy.pinnedXmageTarget=host:port`. The proxy refuses the hidden-target
configuration without a pinned target. The launcher exposes these as
`XMAGE_PROXY_HIDE_SERVER_TARGET` and `XMAGE_PROXY_PINNED_TARGET`. Verification:
`Mage.WebProxy/scripts/verify-hidden-target-e2e.py` and
`web/frontend/react/scripts/verify-connect-target-toggle.sh`.

To stage the legacy proxy into `Mage.Server/release/plugins/`, build with
`-Pwebui -Pllmage` and run:

```bash
XMAGE_WEBUI=1 scripts/deploy-release.sh
```

Without `XMAGE_WEBUI=1`, deployment removes stale proxy JARs from `release/plugins/`.
The proxy runs standalone even though its JAR shares the server plugin classpath.
Never copy it into `release/lib/`: its `log4j.properties` can shadow the server's and
disable `mageserver.log`. See [server logging](../Mage.Server/AGENTS.md#logging).
