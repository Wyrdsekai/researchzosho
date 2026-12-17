#!/usr/bin/env bash
# Build the release artifact and its checksums, from this tree, on this machine.
#
#   scripts/release-build.sh            -> dist/researchzosho-<version>.tar.gz + dist/SHA256SUMS
#
# The version is the one in build.gradle.kts. CI signs what is published; it builds nothing (see
# .github/workflows/release.yml and docs/RELEASING.md).
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
VER="$(sed -n 's/^ *version = "\(.*\)"/\1/p' build.gradle.kts | head -1)"
[[ -n "$VER" ]] || { echo "no version in build.gradle.kts" >&2; exit 1; }
[[ "$VER" != *-SNAPSHOT ]] || { echo "version $VER is a snapshot; a release is not" >&2; exit 1; }
# the launcher on npm, the registry entry, the assistants' plugin and the compose file all name this version: they move together
for f in npm/package.json server.json plugins/researchzosho/.claude-plugin/plugin.json; do
    V=$(python3 -c "import json,sys; print(json.load(open('$f'))['version'])")
    [[ "${V%%-*}" == "$VER" ]] || { echo "$f says $V, build.gradle.kts says $VER — bump them together" >&2; exit 1; }   # an npm-only suffix (0.1.6-1) is allowed
done
# the project's key for its signed message (0.8.11): a release that carries the placeholder refuses every message the project sends
KEY=$(sed -n 's/^ *static final String PUBLIC_KEY = "\(.*\)";.*/\1/p' librarian/src/main/java/org/researchzosho/librarian/ProjectNotice.java)
python3 -c "import base64,sys; k=base64.b64decode(sys.argv[1], validate=True); sys.exit(0 if len(k) == 44 and k[:12] == bytes.fromhex('302a300506032b6570032100') else 1)" "$KEY" 2>/dev/null \
    || { echo "ProjectNotice.PUBLIC_KEY is not the project's key (it says \"$KEY\"): make the key pair once with scripts/site/write-notice key <a file outside this tree>" >&2; exit 1; }
grep -q "researchzosho:$VER\b" docker-compose.yml || { echo "docker-compose.yml does not name researchzosho:$VER" >&2; exit 1; }
grep -q "\"identifier\": \"ghcr.io/wyrdsekai/researchzosho:$VER\"" server.json || { echo "server.json's image is not :$VER" >&2; exit 1; }
# the site's answer to every install's daily check, {"latest":"<version>"}: written from this version, and refused when the
# front page or the download page names another (in the private tree only: the site is not in the public one)
if [ -d site ]; then python3 scripts/site/write-latest site "$VER"; fi
./gradlew -q :librarian:installDist
export DO_NOT_TRACK=1   # the checks below run the program just built: a build machine is never counted (0.8.8)
# every model row and pinned build the on-demand install would fetch must still resolve (a row went 404 upstream once, 2026-09-12)
librarian/build/install/researchzosho/bin/researchzosho model check
rm -rf dist && mkdir -p dist
# the plain tarball runs on any of the five platforms we ship for: its SQLite driver keeps those natives and drops the other twenty
PLAIN=$(mktemp -d); cp -R librarian/build/install/researchzosho "$PLAIN/researchzosho"
JAR=$(ls "$PLAIN"/researchzosho/lib/sqlite-jdbc-*.jar 2>/dev/null | head -1)
if [ -n "$JAR" ]; then
    DROP=$(unzip -Z1 "$JAR" | grep '^org/sqlite/native/[^/]*/[^/]*/.' | grep -Ev '^org/sqlite/native/(Linux/x86_64/|Linux/aarch64/|Linux-Musl/x86_64/|Linux-Musl/aarch64/|Mac/x86_64/|Mac/aarch64/|Windows/x86_64/)' || true)
    [ -z "$DROP" ] || echo "$DROP" | xargs zip -q -d "$JAR" >/dev/null
fi
tar czf "dist/researchzosho-$VER.tar.gz" -C "$PLAIN" researchzosho
rm -rf "$PLAIN"
# the builds with their own Java runtime, one per platform, from the tarball just made (scripts/package-runtime.sh)
scripts/package-runtime.sh dist "$VER"
( cd dist && sha256sum researchzosho-*.tar.gz > SHA256SUMS )
ls -l dist
echo "publish: gh release create v$VER dist/researchzosho-*.tar.gz dist/SHA256SUMS --repo Wyrdsekai/researchzosho --title v$VER --notes-file <notes>"
