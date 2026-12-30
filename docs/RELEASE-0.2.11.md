# Celeste 0.2.11

Direct-Ollama credentials now reach every path even when the server entry's URL was saved with
a trailing slash or surrounding whitespace.

## What changed

**Normalised URL match for the direct-Ollama credentials.** The spontaneous turn, the scheduled
skill runner and the `/api/tags` preflight resolved the server address first (trim + strip the
trailing `/`) and then looked the `ServerConfig` back up with a strict `it.url == resolved`
compare. An Ollama entry saved as `http://host:11434/` (or with stray spaces) matched nothing,
so those three paths sent **no `Authorization` header** — while the streaming chat and the model
list, which already go through `findOllamaServer()` + `applyServerAuth()` in `ServerAuth.kt`,
were authenticated.

All three now use those shared helpers; the three hand-written
`when (config.effectiveAuthType)` blocks and their now-unused `okhttp3.Credentials` imports are
gone.

**Tests.** New `ServerAuthLookupTest` pins the trailing-slash/whitespace match, the display-name
fallback and the non-matches. `:core:test` 1223 tests, `:platform:test` 110 tests — green.

**Version 0.2.11.** `build.gradle.kts`, `AppInfo.kt` (`APP_VERSION`), the Arch PKGBUILD and the
Debian changelog all say 0.2.11 (pkgrel 1).

## Packages

| Package | Size | SHA-256 |
|---|---:|---|
| `celeste-linux-0.2.11-1-x86_64.pkg.tar.zst` (Arch) | 112,760,143 B | `d7470dee7bb53268e0295a751195afb20c0734a6b8d57ea4df07b46e3e4b66fd` |
| `celeste-linux_0.2.11_amd64.deb` (Debian) | 100,903,536 B | `cbdea02947e48a1aa08d2c277b52bd91cc2cd8ab842b166137db06207cac3a5a` |
| `celeste-linux-dbgsym_0.2.11_amd64.deb` | 1,451,412 B | `da44109f7c996c08120361210aa230a86e09ab17a1d69686d2eaebadd278100e` |

Install:

```sh
# Arch
sudo pacman -U celeste-linux-0.2.11-1-x86_64.pkg.tar.zst

# Debian
sudo apt install ./celeste-linux_0.2.11_amd64.deb
```

The Debian package was built in the `celeste-linux-deb` Debian 13 container; the Arch package on
Arch (EndeavourOS).

## Verification

- `./gradlew :core:test :platform:test` — green (1223 + 110), including `ServerAuthLookupTest`
  and `VersionConsistencyTest`.
- Arch package built with `makepkg` (`0.2.11-1`); Debian package through
  `packaging/debian/build-package.sh` in the container (the ONNX smoke test passed).
- Both packages carry `core-0.2.11-*.jar`; `javap` on the packaged jar shows
  `performSpontaneousOllamaCall`, `performScheduledSkillOllamaCall` and
  `preflightSpontaneousServer` calling `findOllamaServer` / `applyServerAuth`.

The Android counterpart is in the `VoiceAssistant` repository (1.0.12, commit `9b20e4d`).

## Known limitations

Unchanged from 0.2.10; see [RELEASE-0.2.10.md](RELEASE-0.2.10.md).
