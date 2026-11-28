#!/usr/bin/env bash
# Library Site - local runner for the non-Docker stages of the Jenkinsfile (LIB-51).
#
# Same stage order as the Jenkinsfile on main:
#   Checkout info -> Build & Test (./mvnw -B clean verify) -> publish reports (ALWAYS, like
#   `post { always { junit ...; archiveArtifacts jacoco } }`) -> Package (ONLY if Build & Test passed)
#   -> Docker Image / Deploy / Smoke test (printed as skipped: there is no Docker host here).
#
# This is NOT Jenkins. It is pipeline-as-code run by hand on a developer machine, used when no
# Jenkins/Docker host is available. Exit status: 0 = green, otherwise the failing stage's status.
#
# Output: target/ci-artifacts/<short-sha>/ with ci.log, surefire-reports/, failsafe-reports/,
# jacoco/ and (green runs only) library-site-<version>-<short-sha>.jar.
# Usage: scripts/ci-local.sh            (from any directory inside the repository)

set -u -o pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT" || exit 2

SHA="$(git rev-parse HEAD)"
SHORT_SHA="${SHA:0:7}"
BRANCH="$(git rev-parse --abbrev-ref HEAD)"
# Detached HEAD (e.g. a tag checkout): print "detached (<describe>)" instead of "HEAD", as Jenkins prints n/a (PR-LIB-51 n-01).
if [ "$BRANCH" = "HEAD" ]; then
    BRANCH="detached ($(git describe --all --always 2>/dev/null || echo n/a))"
fi
OUT="target/ci-artifacts/${SHORT_SHA}"
# `mvn clean` deletes target/, so the log is written outside it first and copied in at the end.
LOG_TMP="$(mktemp -t ci-local-XXXXXX)"
STATUS=0
FAILED_STAGE=""

log() { printf '%s %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$*" | tee -a "$LOG_TMP"; }
stage() { log "========== [Stage] $* =========="; }
# sha256sum on Linux agents, shasum on macOS (PR-LIB-51 n-03).
sha256_of() { if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1"; else shasum -a 256 "$1"; fi; }

finish() {
    mkdir -p "$OUT"
    if [ "$STATUS" -eq 0 ]; then
        log "RESULT: SUCCESS (${SHORT_SHA} on ${BRANCH})"
    else
        log "RESULT: FAILURE in stage '${FAILED_STAGE}' (exit ${STATUS}); later stages were skipped"
    fi
    cp "$LOG_TMP" "$OUT/ci.log"
    chmod 0644 "$OUT/ci.log"  # mktemp creates 0600 (PR-LIB-51 n-03)
    rm -f "$LOG_TMP"
    echo "Log: $OUT/ci.log"
    exit "$STATUS"
}

# ---- Checkout (info only: the working tree is used as it is) -----------------------------------
stage "Checkout"
log "Commit ${SHA} (short ${SHORT_SHA}), branch ${BRANCH}"
DIRTY="$(git status --porcelain --untracked-files=no | wc -l | tr -d ' ')"
if [ "$DIRTY" != "0" ]; then
    log "WARNING: ${DIRTY} tracked file(s) modified - this run does not test commit ${SHORT_SHA} exactly"
fi
# Untracked files under src/ or pom.xml would be compiled/tested here but are absent from a clean Jenkins
# checkout (PR-LIB-51 m-02).
UNTRACKED="$(git status --porcelain --untracked-files=all -- src pom.xml | grep -c '^??' || true)"
if [ "$UNTRACKED" != "0" ]; then
    log "WARNING: ${UNTRACKED} untracked file(s) under src/ or pom.xml - a clean checkout of ${SHORT_SHA} would not contain them"
fi
VERSION="$(./mvnw -q -B help:evaluate -Dexpression=project.version -DforceStdout 2>/dev/null || true)"
[ -n "$VERSION" ] || VERSION="unknown"
log "Version ${VERSION}; java: $(java -version 2>&1 | head -1)"

# ---- Build & Test -----------------------------------------------------------------------------
stage "Build & Test"
log "./mvnw -B clean verify"
./mvnw -B clean verify 2>&1 | tee -a "$LOG_TMP"
BUILD_STATUS=${PIPESTATUS[0]}
log "Build & Test exit status: ${BUILD_STATUS}"

# ---- post { always }: publish test and coverage reports, pass or fail ---------------------------
stage "Build & Test / post always: publish reports"
mkdir -p "$OUT"
for dir in surefire-reports failsafe-reports; do
    if [ -d "target/$dir" ]; then
        mkdir -p "$OUT/$dir"
        cp target/$dir/*.xml "$OUT/$dir/" 2>/dev/null || true
        log "published $(ls "$OUT/$dir" | wc -l | tr -d ' ') XML file(s) from target/$dir"
    else
        log "no target/$dir (allowEmptyResults)"
    fi
done
if [ -d target/site/jacoco ]; then
    cp -R target/site/jacoco "$OUT/jacoco"
    log "published JaCoCo report (target/site/jacoco)"
else
    log "no JaCoCo report (allowEmptyArchive)"
fi
# Failing tests, as Jenkins' junit step would list them
FAILING="$(grep -l -E '<(failure|error)[ >]' "$OUT"/*-reports/*.xml 2>/dev/null || true)"
if [ -n "$FAILING" ]; then
    log "Failing test cases:"
    for f in $FAILING; do
        awk '/<testcase /{tc=$0} /<(failure|error)[ >]/{print tc}' "$f" \
            | sed -E 's/.*name="([^"]*)".*classname="([^"]*)".*/  \2 > \1/' | tee -a "$LOG_TMP"
    done
fi

if [ "$BUILD_STATUS" -ne 0 ]; then
    STATUS=$BUILD_STATUS
    FAILED_STAGE="Build & Test"
    log "Stage 'Package' skipped due to earlier failure(s)"
    log "Stage 'Docker Image' skipped due to earlier failure(s)"
    log "Stage 'Deploy to test env' skipped due to earlier failure(s)"
    log "Stage 'Smoke test' skipped due to earlier failure(s)"
    finish
fi

# ---- Package (only reached when Build & Test passed) -------------------------------------------
stage "Package"
JAR="$OUT/library-site-${VERSION}-${SHORT_SHA}.jar"
if [ -f target/library-site.jar ]; then
    cp target/library-site.jar "$JAR"
    log "archived $JAR ($(wc -c < "$JAR" | tr -d ' ') bytes, sha256 $(sha256_of "$JAR" | cut -c1-16)...)"
else
    STATUS=1
    FAILED_STAGE="Package"
    log "target/library-site.jar not found"
    finish
fi

# ---- Docker Image / Deploy / Smoke test --------------------------------------------------------
stage "Docker Image"
log "skipped: no Docker host"
stage "Deploy to test env"
log "skipped: no Docker host (Jenkins deploys only main, and needs the Docker host)"
stage "Smoke test"
log "skipped: no Docker host"

finish
