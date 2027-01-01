# AGENTS.md

This guide documents local setup, build, lint, type-check, test, security scanning, packaging, release verification, and Gradle cache verification commands that mirror `.github/workflows/build.yml` and `.github/workflows/release.yml`.

## Prerequisites

- **Java**: JDK 21 (Temurin recommended).
- **Bun**: `>=1.4.0` (pinned to `bun@1.4.5` in `vue/package.json` for CI; used by `vue/` scripts and hooks).
- **IOG `libsodium`**: Installed at `/usr/local/lib/libsodium.so` (commit `dbb48cce5429cb6585c9034f002568964f1ce567` from `input-output-hk/libsodium`) when running VRF-dependent backend JUnit suites.
- **Vulnerability scanner**: `osv-scanner` v2.x ([release binaries](https://github.com/google/osv-scanner/releases)) for local lockfile CVE checks.

### Installing IOG `libsodium` Locally

`src/main/resources/application.properties` configures `libsodium.path=/usr/local/lib/libsodium.so`, and VRF tests (`BlockVerifyTest`, `LeaderLogCalculatorTest`) load `/usr/local/lib/libsodium.so` via JNA for Cardano's `crypto_vrf_ietfdraft03_*` symbols (not exported by stock OS `libsodium` packages).

Build and install commit `dbb48cce5429cb6585c9034f002568964f1ce567` into `/usr/local` (matching `.github/workflows/build.yml`):

```bash
BUILD_DIR="$(mktemp -d /tmp/libsodium.XXXXXX)"
cd "$BUILD_DIR"
git init -q
git fetch --depth=1 https://github.com/input-output-hk/libsodium.git dbb48cce5429cb6585c9034f002568964f1ce567
git checkout --detach FETCH_HEAD
DO_NOT_UPDATE_CONFIG_SCRIPTS=1 ./autogen.sh
./configure --prefix=/usr/local
make -j"$(nproc)"
sudo make install
sudo ldconfig
rm -rf "$BUILD_DIR"
```

Verify that `/usr/local/lib/libsodium.so` exports the required Cardano VRF symbols:

```bash
nm -D /usr/local/lib/libsodium.so | grep -E ' T crypto_vrf_ietfdraft03_(proof_to_hash|verify)$'
```

## Decoupled Local Build, Lint, and Test Commands (CI Parity)

Frontend and backend checks are decoupled in both Gradle and GitHub Actions CI (`.github/workflows/build.yml`). Running `./gradlew test` or `./gradlew ktlintCheck` does **not** require Bun, invoke Vitest, or write into `src/main/resources/static`.

### Frontend (`vue/`)

- **Bootstrap frontend dependencies** (requires Bun `>=1.4.0`):
  ```bash
  cd vue && bun install --frozen-lockfile
  ```
- **Run frontend ESLint checks** (enforces `pluginVue.configs['flat/recommended']`, strict TypeScript rules, and `--max-warnings 0`; use `bun run lint` to autofix):
  ```bash
  cd vue && bun run lint:check
  ```
- **Type-check Vue and TypeScript sources without emitting files**:
  ```bash
  cd vue && bunx --bun --no-install vue-tsc --noEmit
  ```
- **Run Vitest unit tests** (use `bun run test`, **not** `bun test`; console output + JUnit XML and JSON reports in `build/reports/vue-tests/`):
  ```bash
  cd vue && bun run test
  ```
- **Build production SPA assets into `vue/dist/`**:
  ```bash
  cd vue && bunx --bun --no-install vite build
  ```
- **Install Playwright Chromium browser for E2E tests** (run once after `bun install`, or after `@playwright/test` upgrades; omit `--with-deps` on macOS/Windows):
  ```bash
  cd vue && bunx playwright install --with-deps chromium
  ```
- **Run Playwright browser E2E tests** (builds and serves `vue/dist/` via `vite preview` on `127.0.0.1:4173` by default, or set `PLAYWRIGHT_SKIP_BUILD=1` when `vue/dist/` is already freshly built; writes HTML report to `vue/playwright-report/` and failure traces/screenshots to `vue/test-results/`):
  ```bash
  cd vue && bun run test:e2e
  ```

Optional Gradle wrappers `./gradlew testVue` and `./gradlew buildVue` remain available for manual use and write outputs to `build/reports/vue-tests/` and `vue/dist/` respectively without modifying `src/main/resources/static`.

### Backend (Repository Root)

- **Check Kotlin and Gradle Kotlin DSL formatting** (use `./gradlew ktlintFormat` to autofix):
  ```bash
  ./gradlew ktlintCheck
  ```
- **Run backend unit tests without Bun or rebuilding Vue assets**:
  ```bash
  ./gradlew test
  ```
- **Run only the VRF block verification test**:
  ```bash
  ./gradlew test --tests 'com.swiftmako.jormanager.BlockVerifyTest'
  ```
- **Run all backend checks without stopping at the first failure** (matches CI `backend` job):
  ```bash
  ./gradlew ktlintCheck test --continue --build-cache --stacktrace
  ```

### Packaging, Local Run, and Configuration Cache

- **Build executable JAR (`bootJar`) locally** (runs `buildVue` -> `vue/dist/` and embeds under `BOOT-INF/classes/static/`):
  ```bash
  ./gradlew bootJar
  ```
- **Build executable JAR with prebuilt `vue/dist/`** (matches CI `package` job, no Bun required):
  ```bash
  ./gradlew bootJar -PprebuiltFrontend=true --build-cache --stacktrace
  ```
- **Generate and verify local release JAR checksum**:
  ```bash
  ./sha256sum.sh
  # or pass an explicit version matching build.gradle.kts:
  ./sha256sum.sh 11.4.0
  ```
  `sha256sum.sh` hashes only `build/libs/jormanager-<version>.jar` (never `*-plain.jar`), writes `build/libs/jormanager-<version>.jar.sha256`, and self-verifies with `sha256sum -c`.
- **Run the application locally** (builds `vue/dist` and serves compiled SPA assets alongside Spring Boot static locations):
  ```bash
  ./gradlew bootRun
  ```
- **Verify configuration-cache reuse across invocations**:
  ```bash
  GRADLE_ENCRYPTION_KEY=<base64-key> ./gradlew help --configuration-cache
  ```
  Generate a local 32-byte base64 test key if needed via `head -c 32 /dev/urandom | base64 -w0`.

## Dependency Locking & Vulnerability Scanning (OSV-Scanner)

`build.gradle.kts` enables strict Gradle dependency locking (`LockMode.STRICT`) across all project configurations (excluding `ktlint*` tool configurations). Any change to `build.gradle.kts` or `buildSrc/src/main/kotlin/Versions.kt` that alters resolved Maven coordinates will fail the Gradle build until `gradle.lockfile` is updated and committed.

- **Regenerate `gradle.lockfile`** after modifying backend dependencies:
  ```bash
  ./gradlew dependencies --write-locks
  ```
- **Refresh `vue/bun.lock`** after modifying `vue/package.json` (requires Bun `>=1.4.0`):
  ```bash
  cd vue && bun install
  ```
- **Run offline OSV-Scanner check locally** (matches `.github/workflows/build.yml` and `.github/workflows/osv-scan.yml`; both lockfiles must report zero known advisories):
  ```bash
  osv-scanner --offline --download-offline-databases --lockfile=vue/bun.lock --lockfile=gradle.lockfile
  ```

## Automated GitHub Releases & Verification

`.github/workflows/release.yml` automates GitHub Releases on `v*` tag pushes while `.github/workflows/build.yml` remains dedicated to branch pushes and pull requests:

- **Version alignment**: Before creating and pushing a `v*` tag (such as `v11.5.0` or pre-release `v11.5.0-alpha1`), ensure `version = "<version>"` in `build.gradle.kts` matches `${tag#v}`. Tag mismatches fail immediately in the read-only `build` job before `publish` runs.
- **Privilege isolation**: `.github/workflows/release.yml` sets `permissions: contents: read` at the workflow root. Only the isolated `publish` job receives `contents: write`, `id-token: write`, and `attestations: write`, and it never checks out repository code or runs Gradle/repository scripts.
- **Published artifacts**: `publish` attests `jormanager-<version>.jar` with `actions/attest-build-provenance` and attaches `jormanager-<version>.jar` and `jormanager-<version>.jar.sha256` to the GitHub Release (marking hyphenated versions such as `-alpha` as pre-releases and excluding `*-plain.jar`).
- **Verifying a published GitHub Release**:
  ```bash
  sha256sum -c jormanager-<version>.jar.sha256
  gh attestation verify jormanager-<version>.jar --repo AndrewWestberg/jormanager
  ```
  *(Note: OIDC provenance verification applies to releases published by `.github/workflows/release.yml`; historical tags predating this workflow do not have GitHub OIDC attestations, and local builds are not release qualification.)*

## Git Hooks

Configure the repository pre-commit hook (runs `./gradlew ktlintCheck -x testVue -x buildVue` on staged Kotlin/Gradle files and `bunx --bun --no-install eslint --max-warnings 0` on staged frontend files under `vue/`):

```bash
./gradlew installGitHooks
```

## Build & Packaging Guardrails

- **Clean `src/main/resources/`**: Frontend builds (`:buildVue` / `./vue/deploy.sh`) emit compiled Vite assets exclusively to `vue/dist/` and must never copy files into `src/main/resources/static/`.
- **Deterministic `bootJar`**: `bootJar` packages `vue/dist/` directly under `BOOT-INF/classes/static/` with normalized timestamps and reproducible file order, and `:bootBuildInfo` excludes `time` while preserving `build.version`.
- **Single-project Gradle layout**: Keep custom frontend tasks (`:buildVue`, `:testVue`) annotated with `@CacheableTask` and complete `@PathSensitive(PathSensitivity.RELATIVE)` inputs (including `vue/tests` on `:buildVue` for `vue-tsc` coverage).

## Target Runtime & Engineering Guardrails

- **Authoritative Node Contract (`cardano-node 12.0.1+`)**: `cardano-node` (`12.0.1+`, shipping final Dijkstra/Leios/Peras support) is the sole runtime oracle—never legacy prototype binaries (such as `cardano-node-leios` 11.x). Before designing or modifying any tracing, metric, config, or CLI integration, verify exact versions, namespaces, severities, metric names, and `forMachine` fields directly via `cardano-node --version` and `cardano-node trace-documentation`.
- **Pre-Implementation `/plan` Adversarial Checklist**: Every plan touching chain ingestion, tracing, config migration, or frontend store state must explicitly verify and document:
  1. **Runtime oracle**: Exact verified `cardano-node` version and command output backing any external namespace, metric, or CLI flag.
  2. **Boundary & lifecycle callers**: Every caller and alternative path of hooked code—specifically fast-catchup segments, chain rollbacks, transient tracing TCP reconnects, and `SmartLifecycle` vs `ApplicationReadyEvent` startup ordering.
  3. **Mainnet scale & hot-path math**: Real epoch cardinality (~21,600 blocks per 5-day epoch), PostgreSQL's 65,535 bind-parameter limit on `IN` clauses (chunk batches <= 1,000), and zero unthrottled synchronous DB fan-out on the block ingestion thread.
  4. **Frontend state ownership**: Single source of truth per Pinia field, global broadcast (`@SendTo("/topic/messages")`) vs `requestId`-scoped isolation, multi-node aggregation across mixed live/metric sources, and reset triggers on disconnect, `null` responses, and network changes.
- **Behavioral Testing Invariant**: Never stub out newly added database writes, state transitions, or protocol parsers to return no-ops in tests. Every new state transition (fast-catchup boundaries, rollback reversal, >2,000-row epoch aggregation, chunked backfill races, multi-producer UI aggregation, disconnect resets, and real Haskell `Show` strings) must be covered by tests executing the real code path.
