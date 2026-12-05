# Celeste 0.2.10

Ollama servers can be locked down now: the application authenticates with the configured bearer
token on **every** request path, not only on chat. This release promotes the local 0.2.9-2 rebuild
to a clean version and publishes both packages.

## What changed

**Bearer tokens on every Ollama path.** A server entry whose Authentication is **Api key** sends
`Authorization: Bearer <key>` on:

- streaming chat, spontaneous turns, scheduled skill runs and suggested replies (already did);
- the model list (`/api/tags`, `/v1/models` fallback) and the per-server catalog (`/api/show`) —
  these were Basic-only, so a token-protected server listed no models while chat worked;
- OCR and screen vision (a non-streaming `/api/chat` with an image) — this sent no credentials;
- the main Voice Gateway chat request, which was Basic-only.

`ServerAuth.kt` is now the single place a server entry becomes an `Authorization` header; the chat,
catalog, vision, health and direct-chat builders delegate to it. A blank key sends no header on
purpose, so the server's own 401 reaches the user instead of an empty `Bearer `. The server editor
states the wire shape under the key field: `Sent as: Authorization: Bearer <key>`.

**Server-side guide.** [`OLLAMA-AUTH.md`](OLLAMA-AUTH.md) describes what the deployment must do:
bind Ollama to loopback, put a token-checking reverse proxy in front, answer 401 without the exact
header, do not buffer the NDJSON stream, allow long generations, with Caddy/nginx shapes,
verification curls and the failure-symptom table.

**Version 0.2.10.** Supersedes the local 0.2.9-2 rebuild. `debian/rules` now compares the app image
against the upstream version (0.2.10) instead of the full package version, so a packaging revision
is not mistaken for a version drift.

**0.2.10-2 rebuild (2026-12-05).** The 0.2.10-1 packages carried `APP_VERSION = "0.2.9"` in
`AppInfo.kt`, so Settings and About reported the previous release while the jar and the package
said 0.2.10. The constant now matches the project version, the MCP client version derives from it,
and `VersionConsistencyTest` fails the build on the next forgotten bump. Nothing else changed.

## Packages

| Package | Size | SHA-256 |
|---|---:|---|
| `celeste-linux-0.2.10-2-x86_64.pkg.tar.zst` (Arch) | 112,771,378 B | `85fc1b4d5515ff3d23c36d5095b3243254a018f42d97787c0f99076a047df19d` |
| `celeste-linux_0.2.10-2_amd64.deb` (Debian) | 100,930,560 B | `b8c309994e0bee45f59ae0be48c3de81bc96b481594c3102caec41bc9fdd1c1b` |
| `celeste-linux-dbgsym_0.2.10-2_amd64.deb` | 1,452,656 B | `cf928a712c97ba290cd61d775f4555dd48cb60705eae3464cf5d1ea7a786e214` |

Install:

```sh
# Arch
sudo pacman -U celeste-linux-0.2.10-2-x86_64.pkg.tar.zst

# Debian
sudo apt install ./celeste-linux_0.2.10-2_amd64.deb
```

The Debian package was built in the `packaging/debian/Containerfile` Debian 13 environment; the
Arch package on Arch.

## Verification

- `./gradlew build` — green, including the full `:core:test` suite, the new `OllamaBearerAuthTest`
  (model list, catalog, vision; blank-key and NONE-entry negative cases), and
  `VersionConsistencyTest`.
- `tools/sync-from-android.sh --check` — no drift. `tools/network-audit.sh` — every URL recorded.
- Both packaged `core-0.2.10` jars contain `ServerAuthKt` and the updated `DocumentOcrKt`.
- The Debian container build passed its ONNX smoke test over the trimmed runtime.

The Android counterpart is in the `VoiceAssistant` repository (`ebe7cbc`); its version is unchanged
at 1.0.11.

## Known limitations

Unchanged from 0.2.9; see [RELEASE-0.2.9.md](RELEASE-0.2.9.md).
