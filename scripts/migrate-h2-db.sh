#!/usr/bin/env bash
# migrate-h2-db.sh — one-time migration of one H2 1.4.x persistent database to 2.x.
#
# The server bundles H2 2.5.252 (CVE-2021-42392, CVE-2022-23221). H2 2.x cannot open
# MVStore files written by H2 1.4.x, so the old engine exports a private working copy
# and the new engine imports that export. The supplied source is never opened by Java.
#
# Rules:
#   - Stop every process using the supplied database before starting. Keep a separate
#     backup; this script hashes the source before/after and exports only a mode-600 copy.
#   - The output base path and its .mv.db/.trace.db files must not exist.
#   - Only XMage's default empty database password is supported; no password enters argv.
#   - Migrate db/authorized_user.h2 and db/feedback.h2 when present. Cards are derived:
#     remove cards.h2.mv.db/.trace.db only during the later rehearsed cutover and let the
#     server rebuild them through its supported repository initialization.
#   - This script neither installs/swaps supplied files nor creates the retained backup.
#
# Usage (paths in a distinct, offline copied-data directory):
#   bash scripts/migrate-h2-db.sh --db /scratch/xmage-copy/db/authorized_user.h2
#   bash scripts/migrate-h2-db.sh --db /scratch/xmage-copy/db/feedback.h2 \
#       --out /scratch/xmage-copy/db/feedback.h2.v2
#
# Options:
#   --db PATH        source database base path (without .mv.db)           [required]
#   --out PATH       target base path (default: <db>.v2); must not exist
#   --old-jar PATH   validated H2 1.4.x jar (default: pinned 1.4.197 in ~/.m2)
#   --new-jar PATH   validated H2 >=2.1.210 jar (default: pinned 2.5.252)
#   --user NAME      database user (default: empty, as XMage connects)
set -euo pipefail
umask 077

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HERE/.." && pwd)"
PINNED_NEW=2.5.252
DB=""
OUT=""
OLD_JAR="$HOME/.m2/repository/com/h2database/h2/1.4.197/h2-1.4.197.jar"
NEW_JAR=""
DB_USER=""
WORK=""

usage() {
    sed -n '2,28p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
    exit "${1:-0}"
}
fatal() { echo "FATAL: $*" >&2; exit 1; }
validate_jdbc_path() {
    local label=$1 value=$2
    if [[ "$value" == *';'* || "$value" =~ [[:cntrl:]] ]]; then
        fatal "$label contains a JDBC delimiter or control character; use a JDBC-safe path"
    fi
}
jar_version() {
    unzip -p "$1" META-INF/MANIFEST.MF 2>/dev/null | tr -d '\r' |
        sed -n 's/^Implementation-Version: *//p'
}
validate_jar() { # validate_jar <label> <path> <old|new>
    local label=$1 jar=$2 kind=$3 version listing
    [ -r "$jar" ] || fatal "$label not found or unreadable: $jar"
    listing="$(unzip -l "$jar" 'org/h2/Driver.class' 2>/dev/null)" ||
        fatal "$label cannot be read as a jar: $jar"
    [[ "$listing" == *'org/h2/Driver.class'* ]] ||
        fatal "$label is not an H2 engine artifact: $jar"
    version="$(jar_version "$jar")"
    case "$kind" in
        old)
            [[ "$version" =~ ^1\.4\.[0-9]+$ ]] ||
                fatal "$label has unsupported version '$version'; an H2 1.4.x artifact is required"
            ;;
        new)
            [[ "$version" =~ ^2\.[0-9]+\.[0-9]+$ ]] ||
                fatal "$label has unsupported version '$version'; H2 >=2.1.210 is required"
            [ "$(printf '%s\n' 2.1.210 "$version" | sort -V | sed -n '1p')" = 2.1.210 ] ||
                fatal "$label version $version is older than the required 2.1.210"
            ;;
    esac
    printf '%s' "$version"
}
cleanup() {
    if [ -n "$WORK" ] && [ -d "$WORK" ]; then rm -rf -- "$WORK"; fi
}
trap cleanup EXIT
trap 'exit 1' HUP INT TERM

while [ "$#" -gt 0 ]; do
    case "$1" in
        --db) DB="${2:-}"; shift 2 ;;
        --out) OUT="${2:-}"; shift 2 ;;
        --old-jar) OLD_JAR="${2:-}"; shift 2 ;;
        --new-jar) NEW_JAR="${2:-}"; shift 2 ;;
        --user) DB_USER="${2:-}"; shift 2 ;;
        --password) fatal "the password option is not supported; only XMage's empty password is accepted, never on argv" ;;
        -h|--help) usage 0 ;;
        *) echo "FATAL: unknown argument: $1" >&2; usage 1 ;;
    esac
done

[ -n "$DB" ] || { echo "FATAL: --db is required" >&2; usage 1; }
[ -n "$OUT" ] || OUT="$DB.v2"
validate_jdbc_path '--db' "$DB"
validate_jdbc_path '--out' "$OUT"
[ -r "$DB.mv.db" ] || fatal "source database not found: $DB.mv.db"
[ "$DB" != "$OUT" ] || fatal 'source and output base paths must be distinct'
if [ -e "$OUT" ] || [ -e "$OUT.mv.db" ] || [ -e "$OUT.trace.db" ]; then
    fatal "output already exists: $OUT (choose another --out)"
fi

SRC_HEAD="$(head -c 200 "$DB.mv.db" 2>/dev/null | tr -c '[:print:]' '.')"
case "$SRC_HEAD" in
    *"format:1"*) ;;
    *"format:2"*|*"format:3"*) fatal "$DB.mv.db is already an H2 2.x file format; nothing to migrate" ;;
    *) fatal "unrecognised H2 MVStore format; refusing to open $DB.mv.db" ;;
esac

if [ -z "$NEW_JAR" ]; then
    if [ -r "$REPO/Mage.WebProxy/target/lib/h2-$PINNED_NEW.jar" ]; then
        NEW_JAR="$REPO/Mage.WebProxy/target/lib/h2-$PINNED_NEW.jar"
    else
        NEW_JAR="$HOME/.m2/repository/com/h2database/h2/$PINNED_NEW/h2-$PINNED_NEW.jar"
    fi
fi
OLD_VERSION="$(validate_jar 'old H2 jar' "$OLD_JAR" old)" || exit 1
NEW_VERSION="$(validate_jar 'new H2 jar' "$NEW_JAR" new)" || exit 1

WORK="$(mktemp -d "${TMPDIR:-/tmp}/h2-migrate.XXXXXX")"
chmod 700 "$WORK"
WORK_DB="$WORK/source"
validate_jdbc_path 'private working-copy path' "$WORK_DB"
SQL="$WORK/export.sql"
SRC_HASH_BEFORE="$(sha256sum "$DB.mv.db" | cut -d' ' -f1)"
cp -- "$DB.mv.db" "$WORK_DB.mv.db"
chmod 600 "$WORK_DB.mv.db"
COPY_HASH="$(sha256sum "$WORK_DB.mv.db" | cut -d' ' -f1)"
[ "$COPY_HASH" = "$SRC_HASH_BEFORE" ] || fatal 'working-copy hash differs from the source; source was not quiescent'

printf 'source : %s (%s bytes, sha256 %s)\n' "$DB.mv.db" "$(stat -c '%s' "$DB.mv.db")" "$SRC_HASH_BEFORE"
printf 'target : %s\nold jar: %s (%s)\nnew jar: %s (%s)\n' \
    "$OUT.mv.db" "$OLD_JAR" "$OLD_VERSION" "$NEW_JAR" "$NEW_VERSION"

echo '[1/4] exporting the private working copy with H2 1.4.x'
java -cp "$OLD_JAR" org.h2.tools.Script \
    -url "jdbc:h2:file:$WORK_DB" -user "$DB_USER" -script "$SQL"

cat >"$WORK/H2SchemaReport.java" <<'JAVA'
import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Emits schema metadata and row counts only; never selects application rows. */
public final class H2SchemaReport {
    private static String clean(String value) {
        if (value == null) return "";
        return value.replace("\\", "\\\\").replace("\t", "\\t")
            .replace("\r", "\\r").replace("\n", "\\n").replace("|", "\\p");
    }
    private static String quote(String value) { return "\"" + value.replace("\"", "\"\"") + "\""; }
    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("dbBase user report");
        Class.forName("org.h2.Driver");
        List<String> out = new ArrayList<>();
        try (Connection connection = DriverManager.getConnection(
                "jdbc:h2:file:" + args[0] + ";IFEXISTS=TRUE", args[1], "")) {
            DatabaseMetaData metadata = connection.getMetaData();
            List<String[]> tables = new ArrayList<>();
            try (ResultSet rs = metadata.getTables(null, null, null, new String[]{"TABLE"})) {
                while (rs.next()) {
                    String schema = rs.getString("TABLE_SCHEM");
                    if (schema == null) schema = "";
                    if (schema.equalsIgnoreCase("INFORMATION_SCHEMA")) continue;
                    tables.add(new String[]{schema, rs.getString("TABLE_NAME")});
                }
            }
            tables.sort((a, b) -> (a[0] + "\0" + a[1]).compareTo(b[0] + "\0" + b[1]));
            for (String[] table : tables) {
                String schema = table[0], name = table[1];
                out.add("TABLE|" + clean(schema) + "|" + clean(name));
                List<String> columns = new ArrayList<>();
                try (ResultSet rs = metadata.getColumns(null, schema, name, null)) {
                    while (rs.next()) {
                        columns.add(String.format("%08d|COLUMN|%s|%s|%s|%d|%d",
                            rs.getInt("ORDINAL_POSITION"), clean(schema), clean(name),
                            clean(rs.getString("COLUMN_NAME")), rs.getInt("DATA_TYPE"),
                            rs.getInt("NULLABLE")));
                    }
                }
                Collections.sort(columns);
                for (String column : columns) out.add(column.substring(9));
                String qualified = schema.isEmpty() ? quote(name) : quote(schema) + "." + quote(name);
                try (Statement statement = connection.createStatement();
                     ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM " + qualified)) {
                    rs.next();
                    out.add("ROWS|" + clean(schema) + "|" + clean(name) + "|" + rs.getLong(1));
                }
            }
        }
        if (out.stream().noneMatch(line -> line.startsWith("TABLE|")))
            throw new IllegalStateException("no user tables found");
        try (BufferedWriter writer = Files.newBufferedWriter(Path.of(args[2]), StandardCharsets.UTF_8)) {
            for (String line : out) { writer.write(line); writer.newLine(); }
        }
    }
}
JAVA
javac -d "$WORK" "$WORK/H2SchemaReport.java"
java -cp "$OLD_JAR:$WORK" H2SchemaReport "$WORK_DB" "$DB_USER" "$WORK/old.report"

echo '[2/4] importing with the validated new H2 engine'
java -cp "$NEW_JAR" org.h2.tools.RunScript \
    -url "jdbc:h2:file:$OUT" -user "$DB_USER" -script "$SQL"

echo '[3/4] comparing schema metadata and every table row count (never row contents)'
java -cp "$NEW_JAR:$WORK" H2SchemaReport "$OUT" "$DB_USER" "$WORK/new.report"
if ! cmp -s "$WORK/old.report" "$WORK/new.report"; then
    diff -u "$WORK/old.report" "$WORK/new.report" || true
    fatal 'source/output schema metadata or row counts differ'
fi
cat "$WORK/new.report"

echo '[4/4] rechecking the supplied source hash'
SRC_HASH_AFTER="$(sha256sum "$DB.mv.db" | cut -d' ' -f1)"
[ "$SRC_HASH_AFTER" = "$SRC_HASH_BEFORE" ] || fatal 'source hash changed; restore the retained backup and investigate'
[ -r "$OUT.mv.db" ] || fatal 'new engine completed without creating the output database'
case "$(head -c 200 "$OUT.mv.db" | tr -c '[:print:]' '.')" in
    *"format:3"*) ;;
    *) fatal 'output is not H2 write format 3' ;;
esac

echo "OK: $OUT.mv.db ($(stat -c '%s' "$OUT.mv.db") bytes); schema/row counts match and source hash is unchanged"
echo 'Next: rehearse the copied output first: isolated boot, a real migrated-account login, game completion, and save/reload.'
echo 'Only after that passes, stop every database user, retain a backup, atomically rename the rehearsed output into place,'
echo 'and restore its original owner/group/mode (10001:10001 for the container runtime) before the live boot.'
echo 'Repeat for feedback.h2 when present; rebuild derived cards. This script does not install, swap, or delete supplied DBs.'
