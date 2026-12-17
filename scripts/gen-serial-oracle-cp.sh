#!/usr/bin/env bash
# gen-serial-oracle-cp.sh — build the classpath fragment the SerialSaveScope oracle needs.
#
# Two things force a DEPENDENCY classpath beyond the modules' own target/classes:
#
#  1. THIRD-PARTY field types. org.apache.log4j.Logger etc. are declared as field types on mage
#     classes; ObjectStreamClass reflects over ALL declared fields, so any unresolvable field type
#     makes lookup throw (the deckprobe NoClassDefFoundError lesson of 2026-09-30).
#
#  2. The H2 JDBC DRIVER (runtime scope). --stream-uids deserializes save graphs with a real
#     ObjectInputStream, so it runs the classes' own readObject hooks — and one of them reaches
#     mage.abilities.effects.common.ChooseACardNameEffect$TypeOfName, whose enum <clinit> touches
#     mage.cards.repository.CardRepository. CardRepository.<init> opens an H2 connection
#     (DatabaseUtils.prepareH2Connection) via ormlite's JdbcConnectionSource, which needs
#     org.h2.Driver on the classpath. h2 is declared <scope>runtime</scope> in the root pom
#     (pom.xml:~297), so `-DincludeScope=compile` OMITS it: the oracle logs
#     "Driver class was not found for H2 database. Class not found: org.h2.Driver" /
#     "No suitable driver" and can mis-resolve the classes whose stream UIDs it is there to read.
#     Build the deps classpath with -DincludeScope=runtime so the driver is present.
#
# Output: scripts/.serial-oracle-cp.txt (colon-joined jars, consumed by check-serial-uid-drift.sh
# and check-save-uid-manifest.sh)
# Usage:  bash scripts/gen-serial-oracle-cp.sh        (from the worktree root or scripts/)
# Cheap: five mvn calls; safe under the shared maven lock.
#
# The calls must not run `mvn -o` with the bare `dependency:` prefix. A host whose local
# repository holds every dependency the build just resolved but NOT maven-dependency-plugin —
# no build step uses it, so nothing ever fetched it — cannot resolve that prefix offline: all
# five calls warn, the accumulated list is EMPTY, and the check dies with "the dependency
# classpath is missing or stale", which blames the wrong thing. The calls pin the plugin by
# full coordinates and resolve it online like the rest of the job; a module that cannot produce
# a classpath is fatal here, and an empty list is refused instead of written.
#
# 2026-10-02 FIX: the filter used to run on the WHOLE one-line colon classpath, so a module whose
# classpath contains a single /org/mage/*.jar (Mage.Sets, Mage.Server, the plugins — all of them
# depend on mage core) had its ENTIRE classpath deleted by that grep line, and the accumulated CP
# was only Mage's ~1 KB. A thin CP made ObjectStreamClass.lookup() throw on unresolved field types,
# so the oracle silently under-reported Serializable classes — the gate passed on a false negative.
# The filter must be applied PER ENTRY, not per line.
set -euo pipefail
cd "$(dirname "$0")/.."

OUT="scripts/.serial-oracle-cp.txt"
TMP="$(mktemp)"
TMP_MOD="$TMP.mod"
TMP_ERR="$TMP.err"
trap 'rm -f "$TMP" "$TMP_MOD" "$TMP_ERR"' EXIT
: > "$TMP"

# maven-dependency-plugin by FULL coordinates rather than the `dependency:` prefix: prefix
# resolution reads the plugin-group metadata in the local repository, so a host that never ran
# this goal before cannot resolve it even with the plugin jar present. The version is pinned so
# the produced classpath does not depend on what the repository happens to advertise.
DEP_PLUGIN="org.apache.maven.plugins:maven-dependency-plugin:3.7.0"

for m in Mage Mage.Common Mage.Sets Mage.Server Mage.Server.Plugins/Mage.Player.AI; do
  rm -f "$TMP_MOD" "$TMP_ERR"
  # NO `-o`: the plugin is not part of the build, so a host's local repository can hold every
  # dependency the build resolved and still not have it. Offline mode then fails all five calls
  # and previously left an EMPTY classpath for the check to trip over later.
  if ! flock /tmp/xwave-maven.lock \
      mvn -q "$DEP_PLUGIN:build-classpath" \
          -DincludeScope=runtime \
          -Dmdep.outputFile="$TMP_MOD" \
          -pl "$m" >"$TMP_ERR" 2>&1; then
    echo "ERROR: build-classpath failed for $m — refusing to continue with an incomplete" >&2
    echo "       dependency classpath. Maven said:" >&2
    sed 's/^/    /' "$TMP_ERR" >&2
    rm -f "$OUT"
    exit 2
  fi
  [ -s "$TMP_MOD" ] || { echo "ERROR: empty classpath for $m — refusing to continue" >&2; rm -f "$OUT"; exit 2; }
  # tr the colon classpath to one entry per line, THEN drop the module's OWN /org/mage artifact
  # (stale .m2 copies must not shadow target/classes), one entry per line.
  tr ':' '\n' < "$TMP_MOD" | grep -vE '/org/mage/[^/]+/[^/]+/[^/]*\.jar$' | grep -v '^$' >> "$TMP" || true
done

entries=$(sort -u "$TMP" | grep -c . || true)
# Zero jars is not a classpath. Writing an empty file used to put the failure one step later,
# where the check could only guess ("dependency classpath is missing or stale").
if [ "$entries" -eq 0 ]; then
  echo "ERROR: no dependency jars resolved — refusing to write an empty $OUT" >&2
  rm -f "$OUT"
  exit 2
fi
sort -u "$TMP" | paste -sd: - > "$OUT"
echo "Oracle deps CP written: $OUT ($(wc -c < "$OUT") bytes, $entries jars)"
