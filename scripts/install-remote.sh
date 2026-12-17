#!/bin/sh
# ResearchZosho one-line installer.
#
#   curl -fsSL https://researchzosho.org/install | sh
#
# Downloads the release from GitHub, checks it against the release's own SHA256SUMS, and installs it.
# Only this script comes from wherever you fetched it. The program and the checksums both come from
# the same GitHub release, so this script cannot hand you something those checksums do not match. If
# you would rather read it before running it, that is a good habit: fetch it, read it, then run it.
#
#   RESEARCHZOSHO_VERSION=0.1.0   install a specific release instead of the latest
#   RESEARCHZOSHO_PREFIX=~/.local where to install (default ~/.local, or /usr/local when run as root)
set -eu

REPO="Wyrdsekai/researchzosho"
BASE="${RESEARCHZOSHO_DOWNLOAD_BASE:-}"        # test hook; empty means GitHub
PREFIX="${RESEARCHZOSHO_PREFIX:-}"
[ -n "$PREFIX" ] || { [ "$(id -u)" = "0" ] && PREFIX=/usr/local || PREFIX="$HOME/.local"; }

die() { printf 'researchzosho: %s\n' "$*" >&2; exit 1; }
have() { command -v "$1" >/dev/null 2>&1; }

# Java 21 or newer on the machine gets the small tarball. Without it — or with RESEARCHZOSHO_RUNTIME=1 — the build
# for this platform that carries its own Java runtime is installed instead (Linux and macOS, x64 and arm64).
java_ok() { have java || return 1; JV=$(java -version 2>&1 | head -1 | sed -E 's/.*version "([0-9]+).*/\1/'); [ "${JV:-0}" -ge 21 ] 2>/dev/null; }
platform() { case "$(uname -s)-$(uname -m)" in
    Linux-x86_64) echo linux-x64 ;; Linux-aarch64|Linux-arm64) echo linux-arm64 ;; Darwin-arm64) echo macos-arm64 ;; Darwin-x86_64) echo macos-x64 ;; *) echo "" ;; esac; }
RUNTIME=""
if [ -n "${RESEARCHZOSHO_RUNTIME:-}" ] || ! java_ok; then
    RUNTIME=$(platform)
    if [ -z "$RUNTIME" ]; then
        if ! have java; then
            if have apt; then
                die "java not found, and there is no build with its own runtime for $(uname -s)/$(uname -m). ResearchZosho needs Java 21 or newer.
  On Debian or Ubuntu:  sudo apt install default-jre-headless   then run this again."
            fi
            die "java not found, and there is no build with its own runtime for $(uname -s)/$(uname -m). ResearchZosho needs Java 21 or newer on PATH (https://adoptium.net)"
        fi
        die "java ${JV:-?} found, and there is no build with its own runtime for $(uname -s)/$(uname -m). ResearchZosho needs 21 or newer"
    fi
fi
have curl || die "curl not found"
have tar  || die "tar not found"

VER="${RESEARCHZOSHO_VERSION:-}"
if [ -z "$VER" ] && [ -z "$BASE" ]; then
    VER=$(curl -fsSL "https://api.github.com/repos/$REPO/releases/latest" \
          | sed -n 's/.*"tag_name": *"v\{0,1\}\([^"]*\)".*/\1/p' | head -1)
    [ -n "$VER" ] || die "could not find the latest release. Set RESEARCHZOSHO_VERSION"
fi
[ -n "$BASE" ] || BASE="https://github.com/$REPO/releases/download/v$VER"

TAR="researchzosho-$VER.tar.gz"
if [ -n "$RUNTIME" ]; then
    TAR="researchzosho-$VER-$RUNTIME.tar.gz"
    printf 'researchzosho: installing the %s build, which carries its own Java runtime\n' "$RUNTIME"
fi
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT INT TERM

printf 'researchzosho: downloading %s\n' "$TAR"
curl -fsSL "$BASE/$TAR" -o "$TMP/$TAR" || {
    [ -n "$RUNTIME" ] && die "download failed: $BASE/$TAR
  This release may carry no build with its own runtime for $RUNTIME. Install Java 21 or newer (https://adoptium.net) and run this again."
    die "download failed: $BASE/$TAR"; }
curl -fsSL "$BASE/SHA256SUMS" -o "$TMP/SHA256SUMS" || die "no SHA256SUMS in the release. Refusing to install something unchecked"

# A download that does not match is not installed: a broken download and a swapped one look the same until you check.
EXPECT=$(sed -n "s/^\([0-9a-f]\{64\}\)  *\.\{0,1\}\/\{0,1\}$TAR\$/\1/p" "$TMP/SHA256SUMS" | head -1)
[ -n "$EXPECT" ] || die "$TAR is not listed in SHA256SUMS"
if have sha256sum; then ACTUAL=$(sha256sum "$TMP/$TAR" | cut -d' ' -f1)
elif have shasum;   then ACTUAL=$(shasum -a 256 "$TMP/$TAR" | cut -d' ' -f1)
else die "no sha256sum or shasum found. Cannot check the download"; fi
[ "$EXPECT" = "$ACTUAL" ] || die "checksum mismatch for $TAR. Refusing to install
  expected $EXPECT
  got      $ACTUAL"
printf 'researchzosho: checksum verified\n'

LIBDIR="$PREFIX/share/researchzosho"
mkdir -p "$TMP/x" "$PREFIX/bin" "$LIBDIR/versions" "$LIBDIR/bin"
tar xzf "$TMP/$TAR" -C "$TMP/x"

# The install keeps its versions side by side: each in versions/<version>/, 'current' pointing at the one that runs, and the
# launchers in bin/ running that one. researchzosho update installs the next version beside it and moves the pointer, and
# researchzosho update back moves it back. An install from before 0.7.2 (bin/ and lib/ at the top) moves into versions/ first.
if [ -d "$LIBDIR/lib" ] && [ ! -L "$LIBDIR/current" ]; then
    OLD=$(ls "$LIBDIR/lib" | sed -n 's/^librarian-\([0-9][0-9.]*\)\.jar$/\1/p' | head -1)
    if [ -n "$OLD" ] && [ "$OLD" != "$VER" ] && [ ! -d "$LIBDIR/versions/$OLD" ]; then
        mkdir -p "$LIBDIR/versions/$OLD"
        for N in bin lib jre README.md LICENSE; do [ -e "$LIBDIR/$N" ] && mv "$LIBDIR/$N" "$LIBDIR/versions/$OLD/$N"; done
    fi
    for N in bin lib jre README.md LICENSE; do rm -rf "${LIBDIR:?}/$N"; done
    mkdir -p "$LIBDIR/bin"
fi
rm -rf "${LIBDIR:?}/versions/$VER"
mv "$TMP/x/researchzosho" "$LIBDIR/versions/$VER"
ln -sfn "versions/$VER" "$LIBDIR/current"
for NAME in researchzosho zosho; do
    { cat <<'LAUNCHER'
#!/bin/sh
# ResearchZosho: runs the version that 'current' points at. researchzosho update installs a new version beside it in versions/ and moves the pointer.
p=$0
while [ -h "$p" ]; do l=$(ls -ld "$p"); t=${l#*' -> '}; case $t in /*) p=$t ;; *) p=$(dirname "$p")/$t ;; esac; done
root=$(cd "$(dirname "$p")/.." && pwd -P) || exit 1
LAUNCHER
      printf 'exec "$root/current/bin/%s" "$@"\n' "$NAME"; } > "$LIBDIR/bin/$NAME"
    chmod +x "$LIBDIR/bin/$NAME"
done
# two versions are kept: this one and the newest before it, the way back
KEEP=$(ls "$LIBDIR/versions" | grep -E '^[0-9]+\.[0-9]+\.[0-9]+$' | grep -vx "$VER" | sort -t. -k1,1n -k2,2n -k3,3n | tail -1)
for D in "$LIBDIR"/versions/*; do N=$(basename "$D"); [ "$N" = "$VER" ] || [ "$N" = "$KEEP" ] || rm -rf "$D"; done

# A wrapper, never a symlink: on Windows under MSYS a symlink becomes a copy, and the launcher
# works out its own location from where it was called.
for NAME in researchzosho zosho; do
    printf '#!/bin/sh\nexec "%s/bin/%s" "$@"\n' "$LIBDIR" "$NAME" > "$PREFIX/bin/$NAME"
    chmod +x "$PREFIX/bin/$NAME"
done

printf 'researchzosho: installed %s/bin/researchzosho (and zosho, the short form)\n' "$PREFIX"
case ":$PATH:" in
    *":$PREFIX/bin:"*) ;;
    *) printf 'researchzosho: %s is not on your PATH. Add it:\n      export PATH="%s/bin:$PATH"\n' \
              "$PREFIX/bin" "$PREFIX" ;;
esac
printf '\nnext:  researchzosho setup      # a few questions, then your first document and your first answer\n'
# it updates itself unless the person says no (2026-12-16): said where it is installed, with the one command that turns it off
printf '\nResearchZosho updates itself: a new release is installed beside this one within a day of coming out, and runs\n'
printf 'from the next start; a version that does not start or answer is gone back from by itself.\n'
printf 'To update only by hand: researchzosho update auto off\n'

# DO_NOT_TRACK on the install command: the install count is off before the program makes its first check (0.8.8)
case "${DO_NOT_TRACK:-}" in
    ""|0) ;;
    *) "$PREFIX/bin/researchzosho" settings set install_count off \
         || printf 'researchzosho: DO_NOT_TRACK is set, but the install count could not be turned off here. Run: researchzosho settings set install_count off\n' ;;
esac

# what the program's check for a newer version sends, and why: said here, and by the program itself before it sends anything (0.8.8)
cat <<'NOTICE'

ResearchZosho checks researchzosho.org for a newer version once a day (sooner only to try again after a check
that failed), and when you run researchzosho update. The check sends the version you run and your system (such
as Linux on x64). When the site does not answer, and once a week, GitHub is asked for the latest release as
well. When ResearchZosho is installed, when it updates, and once a month after that, the check to
researchzosho.org also sends a random id made for this install, at most once a day. The site notes the country
the request came from and keeps it with the id. It does not keep your IP address: the web server's log holds a
shortened address, enough for the country, for 14 days. We count installs in use by version, system and
country to know which versions and systems to keep supporting, how fast a fix reaches people, and which
languages and countries' sources to work on. Nothing from your library is sent. To turn the count off:
researchzosho settings set install_count off (or set DO_NOT_TRACK=1).
What is kept, and for how long: https://researchzosho.org/privacy.html
NOTICE
