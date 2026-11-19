# Celeste 0.2.9

Security release. No user-facing feature changes; the application is configured and used exactly
as 0.2.8. The full audit record is [SECURITY-FIXES.md](SECURITY-FIXES.md).

## What changed

- **`org.json` 20240303 → 20260719**, fixing CVE-2026-59171 (JSONTokener unbounded numeric
  string → resource exhaustion). This port parses every HTTP response with `JSONObject`, and its
  legacy-backup reader and settings migrations use it too, so a malicious or compromised backend
  could hang or exhaust the process.
- **Backups and tool audits are owner-only.** A plain-text export carries the same provider keys
  and passwords as `settings.json` unless the user asks for redaction, and the three JSONL tool
  audits can carry a command line or an argument with a secret. All are now created `0600`, and a
  file an older release left `0644` is tightened before the next append. The export is written
  through a sibling temporary file and an atomic rename, so a killed export no longer leaves a
  truncated file.
- **The TOFU trust manager's hostless overload refuses.** It previously keyed a pin under the
  shared name `"unknown"`; one approval could apply to every host reaching that path. The normal
  OkHttp path (per-socket host and the default hostname verifier) is unchanged.
- **`notify-send` gets `--`** before the message, so model-generated text beginning with `-` is
  shown as text instead of being parsed as an option.
- **The Gradle distribution checksum is pinned** (the official 9.8.1 SHA-256), so the wrapper
  verifies what it downloads.

## Packages

| Package | Size | SHA-256 |
|---|---:|---|
| `celeste-linux-0.2.9-1-x86_64.pkg.tar.zst` (Arch) | 112,770,846 B | `0a877a2245f7cd9d219d05984f197e32ec60ea87f1c35390ea56453a1a5a1918` |
| `celeste-linux_0.2.9_amd64.deb` (Debian) | 100,921,980 B | `34be1228768be8501eced17b1d908c00a9c17766e15ca1f301535d53f568d9b5` |
| `celeste-linux-dbgsym_0.2.9_amd64.deb` | 1,452,184 B | `34326e81defeb0eab3d879ded604936a9afc3d36c5672bb9ce4323b208e1fe07` |

The app image is 187 MB.

Install:

```sh
# Arch
sudo pacman -U celeste-linux-0.2.9-1-x86_64.pkg.tar.zst

# Debian
sudo apt install ./celeste-linux_0.2.9_amd64.deb
```

The Debian package was built in the `packaging/debian/Containerfile` Debian 13 environment, so its
bundled runtime links Debian's glibc. The Arch package was built on Arch; its `build()` trims the
ONNX Runtime jar to the `linux-x64` native and `check()` loads it over the shipped VAD model.

## Verification

- `./gradlew :core:test :platform:test` — green.
- The app image contains `core-0.2.9` and `json-20260719`; `APP_VERSION` reads `0.2.9`.
- `tools/sync-from-android.sh --check` — **no drift**; the pin matches upstream HEAD
  `99155cf4c84593c004d55966bec07d53d5ee2f1e`.
- `tools/network-audit.sh` — every URL literal is recorded in PLAN.md §5.
- Regression tests for the fixes: `PrivateFilesTest`, the hostless case in
  `PinnedTrustManagerTest`, and `NotifySendNotifierTest`. The WebDAV XXE and MPRIS permission
  fixes are the Flow port's; see its `docs/SECURITY-FIXES.md`.

## Known limitations

Unchanged from 0.2.8; see [RELEASE-0.2.8.md](RELEASE-0.2.8.md).
