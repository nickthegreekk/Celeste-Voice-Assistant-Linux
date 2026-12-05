# Android patches

These are the Android counterparts of fixes in this repository, delivered as patches because
`../VoiceAssistant` is read-only for this repository's agents (AGENTS.md §1). The first three
target `hardening-wip` at commit `cc6a257`; both branches have moved since, so run
`git apply --check` before applying. `android-ollama-bearer-token.patch` was checked against
both current `master` (`ada5bd3`, 1.0.11) and current `hardening-wip` (`f704030`).

| Patch | What it fixes | Linux reference |
|---|---|---|
| `android-gateway-credential-guard.patch` | Refuses gateway TTS/Test Voice before sending when a BASIC entry has no username/password or an API-key entry has no key; names the empty field. | `a594f11` |
| `android-ollama-think-flag.patch` | Sends `think` as a top-level request field; Ollama ignores `options.think`, which left thinking models burning `num_predict` and returning blank replies. | `61e44b1` |
| `android-context-headroom.patch` | Holds back an eighth of the context window from history, so a near-window prompt cannot leave the reply with only a few dozen output tokens. | `1a29b17` |
| `android-ollama-bearer-token.patch` | Sends an `API_KEY` entry's key as `Authorization: Bearer` on every Ollama request: the model list (`fetchModels`) and the per-server catalog (`/api/tags`, `/api/show`) were Basic-only, so a token-protected server listed no models while chat worked; it also fixes the gateway `/text-chat` path, which was Basic-only too. | `ServerAuth.kt`, `OllamaBearerAuthTest` |

All four apply together from the Android checkout (verify first; see the branch note above):

```sh
cd ../VoiceAssistant
P=/mnt/SSD1TB/VoiceAssistant-Linux/patches
git apply --check $P/android-gateway-credential-guard.patch \
                  $P/android-ollama-think-flag.patch \
                  $P/android-context-headroom.patch \
                  $P/android-ollama-bearer-token.patch
git apply         $P/android-gateway-credential-guard.patch \
                  $P/android-ollama-think-flag.patch \
                  $P/android-context-headroom.patch \
                  $P/android-ollama-bearer-token.patch
```

Tests to port:

- credentials: the three credential cases in `GatewaySynthesisTest`, mutation-checked against
  the guard; Android's harness is `GatewayResolutionTest` / the instrumented
  `GatewayCredentialResolutionInstrumentedTest`.
- `think`: `ThinkingFlagPlacementTest`, which captures the request body and asserts `think` is
  top-level and absent from `options`, for a thinking and a non-thinking persona.
- headroom: the budget arithmetic cases in `Fix6OverflowTest`, plus
  `MessageTimestampServiceTest`'s recomputation of the budget.
- bearer: `OllamaBearerAuthTest` over `BearerOllamaStub` — a loopback server that 401s unless
  the exact `Authorization: Bearer` header arrives. Port the model-list and catalog cases (the
  Android app has no vision/OCR path); keep the negative cases, where a blank key and a stored
  key on a `NONE` entry must put no Authorization header on the wire.

The eSpeak teleprompter and the speech-dispatcher stop fix are Linux-specific implementations
(seams 2 and 6); they have no Android counterpart in these patches.
