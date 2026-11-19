# Security fixes — 2026-11-19

This is the durable record of the vulnerability audit run on 2026-11-19 across this repository,
[`../Flow-Linux`](../Flow-Linux) and [`../VoiceAssistant`](../VoiceAssistant) (the Android app),
and of the fixes that followed. **A later agent should start here**: the commit hashes below are
the diff; this file says why each change exists, how it was verified, and what was deliberately
left open.

The audit was read-only and covered:

- a secret scan of all three trees (no committed credentials or key material found; no tracked
  keystores or `.env` files);
- OSV advisory lookups for every pinned Maven coordinate and the notable transitive families
  (OkHttp/Okio, Ktor, coroutines, serialization, Compose, BouncyCastle, Conscrypt, Room/SQLite,
  ICU4J, Gson, ONNX Runtime, Coil, jsoup, protobuf, Rhino, SLF4J, JUnit);
- a source review of TLS trust, process execution, secret storage, backup rules, intranet
  servers, deserialization, SQL and URL literals;
- both projects' own `tools/network-audit.sh` (both pass).

## VoiceAssistant-Linux (this repository)

| Commit | Change |
| --- | --- |
| `4fd2935` | **`org.json` 20240303 → 20260719.** First release fixing **CVE-2026-59171** (JSONTokener unbounded numeric string → resource exhaustion; GHSA-ghc9-756g-vrcv). This port parses every HTTP response with `JSONObject`, and legacy backups/settings migrations use it too, so a malicious or compromised backend could hang or exhaust the process. Upstream has the artifact on its test classpath only, so the version upstream names would not have covered the port's runtime use. |
| `be8fc34` | **Credential-bearing files are owner-only.** A plain-text backup export carries provider keys and passwords unless the user asks for redaction, and the three JSONL tool audits can carry a command line, an MCP argument or a path with a secret. All were created with the process umask (commonly `0644`). The new `PrivateFiles.kt` writes the export through a `0600` sibling temp file and an atomic rename (which also prevents a truncated export), and tightens each audit file to `0600` before appending — including a file an older release left loose. |
| `af2eadc` | **The trust manager's hostless overload fails closed.** The two-argument `checkServerTrusted` has no host, so it previously read a pin under the shared name `"unknown"`; one approval could then apply to every host reaching that path. It now refuses any non-empty chain. OkHttp uses the socket overload, and the default hostname verifier is unchanged, so the normal path is unaffected. |
| `31f8af9` | **`notify-send` gets `--` before the message.** The body can be model output, and GOption does not stop at the first non-option; text beginning with `-` was parsed as an option (urgency, icon, actions). |
| `bf82c55` | **Gradle distribution SHA-256 pinned** in `gradle-wrapper.properties` (official 9.8.1 checksum from `services.gradle.org`), so the wrapper verifies what it downloads. |

Verification: `./gradlew :core:test :platform:test` green. New tests cover the permission
upgrade path (pre-seeding `0644` files so the result cannot pass by umask), the hostless trust
overload, and the notification argv. `tools/sync-from-android.sh --check` reports 0 failures
(all COPY files byte-identical).

## Flow-Linux

| Commit | Change |
| --- | --- |
| `3e2a4ce` | **WebDAV XXE fixed.** A `PROPFIND` answer is untrusted input (a malicious/compromised server, or a LAN attacker on an `http://` store). The StAX reader now disables DTD processing, external entities, and external DTD/schema access. `WebDavXxeTest` **failed before the fix** — an external entity pointing at a local file put that file's contents into the parsed `href` — and passes after. Recorded in `docs/DIFFERENCES.md`. |
| `636d38e` | **Transitive `jsoup` raised to 1.23.2** by a Gradle constraint (CVE-2026-75140, fixed 1.23.2; CVE-2026-71497, fixed 1.23.1). The port never calls jsoup directly — its WebDAV reader is StAX — but the vulnerable version was on the runtime classpath via NewPipeExtractor. `:core:dependencyInsight` confirms 1.22.2 → 1.23.2. |
| `a4e127e` | **MPRIS helper owner-only.** The PyGObject helper is extracted to a predictable cache path and executed. `writeMprisHelper` now tightens the directory to `0700` before writing and the script to `0600` after, on every start. `MprisHelperPermissionsTest` **failed before the fix** (seeded `0755`/`0644`) and passes after. |
| `d55fc6f` | **Gradle distribution SHA-256 pinned** (same official checksum). |

Verification: `./gradlew :core:test :platform:test` green;
`tools/sync-from-android.sh --check` 0 failures.

## VoiceAssistant (Android)

| Commit | Change |
| --- | --- |
| `3d402de` | **Keystore fallback excluded from backups.** When AndroidKeyStore fails, `SettingsManager` falls back to `voice_assistant_secure_prefs_fallback`, which holds the same settings, chat history and credentials as the encrypted file — but the backup rules excluded only `voice_assistant_secure_prefs.xml`. Both `backup_rules.xml` and `data_extraction_rules.xml` now exclude the fallback, and `filesDir/persona_images` (private artwork) with it. |
| `c508bd1` | **User-installed CAs no longer trusted.** `<certificates src="user"/>` was removed from `network_security_config.xml`. The TOFU client used for local/self-signed servers pins per host and never consults the platform trust store, so user-CA trust only widened every public HTTPS call made through the default client — where cloud providers send their API key in `Authorization`. Cleartext stays enabled for LAN Ollama/ComfyUI/gateways; the manifest's redundant `usesCleartextTraffic` was dropped (the network security config governs it, `minSdk` 31). |
| `6607a8f` | **OpenRouter pricing fetch is user-initiated.** `AssistantService.start()` called `syncOpenRouterPricing()`; its 24-hour guard was in memory, so every process launch made a request to `openrouter.ai` regardless of configuration. The Settings "sync prices" button (`force = true`) remains the only caller. The Linux port already works this way (PLAN.md §5). |

Verification: `./gradlew :app:processDebugResources :app:compileDebugKotlin` green. The published
release APK is signed by the maintainer's out-of-band keystore flow; the Gradle project has no
signing config. The applied patch is also preserved at
`/tmp/android-security-patch/android-security.patch` (scratch; the commits are the source of truth).

## Left open (deliberately)

- **Dependency verification metadata** (`gradle/verification-metadata.xml`) is absent in all
  three repositories. Adding it changes every future dependency resolution until regenerated and
  deserves its own change.
- Flow still resolves `NewPipeExtractor` through **JitPack**, upstream's coordinate.
- Android still uses the deprecated `androidx.security:security-crypto:1.1.0-alpha06`; migration
  is a dependency decision, not a security patch.
- Android cleartext remains globally permitted because user-configured LAN servers can be
  arbitrary private addresses; a per-host policy would be stricter.
- `/mnt/SSD1TB/VoiceAssistant` still carries its two **pre-existing** uncommitted changes
  (`gradle/libs.versions.toml` AGP 9.5.0 → 9.5.1, `app/release/output-metadata.json`); they are
  not part of the security commits and were left untouched.
- The audit was static and advisory-database based, not a dynamic scan; transitive coverage is
  the direct coordinates plus the notable families, not a full resolved-graph SBOM.
- `settings.json` still stores provider keys and the RAG password in plaintext at `0600`, a
  documented decision (`docs/PROVENANCE.md`), not a regression.

## Rebuilding the packages

The fixes are released as **0.2.9** (Celeste), **`3.0.5-linux.1` / Arch `pkgrel` 4** (Flow) and
**1.0.11** (Android). They were built with the projects' documented commands: Celeste's Arch
package via `packaging/arch/PKGBUILD` (which runs `:desktop:createDistributable` and the ONNX
native cut) and its Debian package in the project's Debian 13 container; Flow's app
image/Debian/tarball/Arch artifacts via the tasks and `tools/package-arch.sh` listed in its
README; and the Android release/debug APKs via `:app:assembleRelease` / `:app:assembleDebug`.
The signed Android APK is produced by the maintainer's Android Studio keystore flow. Celeste's
`docs/RELEASE-0.2.9.md` records the package sizes and hashes.
