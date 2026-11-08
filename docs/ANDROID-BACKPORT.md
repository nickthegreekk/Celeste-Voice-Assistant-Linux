# Android backport plan

**Status:** plan, 2026-11-08. **Not started.** The Android app is the upstream tree at
`../VoiceAssistant` (read-only), currently 1.0.10 / versionCode 10. This document lives in the
Linux repository because AGENTS.md §1 makes that tree read-only; it is the plan a follow-up
session (or the user) applies in the Android repository, never an edit made from here.

The **Linux tree is the reference implementation**, not a copy source for UI: read the Linux file
and its tests, then adapt to Android's Compose version, `Context`, `SharedPreferences` and
lifecycle. The Android feature set already includes MCP over HTTP, per-persona memory, the tool
loop and the QwQ/Ornith thinking fix, so those are **not** backports. Everything below is a gap.

## What Android already has (do not port)

- Streamable-HTTP MCP with trust, per-call approval and `mcp-tool-audit.jsonl`
  (`McpRegistry.kt`, `AssistantServiceMcpTools.kt`, `McpScreens.kt`).
- Long-term memory per persona, with the `remember` tool and the main-chat-only rule
  (`Memory.kt`, `MemoryScreens.kt`).
- The multi-provider tool loop (`AssistantServiceToolLoop.kt`, `McpTools.kt`, `ToolProtocol.kt`).
- The thinking-capability fix (`isThinkingModel` in `AssistantServiceChat.kt`).
- ComfyUI/A1111, rooms, spontaneous messages, skills, RAG and web search.

## Guiding rules

1. **Behaviour parity, not code parity.** The Linux tests name the invariants; the Android UI and
   storage do not have to look the same.
2. **Every persisted field is defaulted.** The Android `SettingsManager` and backup use
   `ignoreUnknownKeys`; an old backup must decode, and a new backup must still import into an older
   build (the extra field is ignored).
3. **Injection happens at composition time.** A stored prompt is never rewritten; unknown
   `{{keys}}` survive; skill/lorebook text resolves with the same `PlaceholderValues` as the
   persona prompt.
4. **Memory stays out of rooms** (`isSingleChat` is false there). Tools and screen vision stay out
   of rooms for the same reason: a room has no single user to answer a confirmation.
5. **One commit per stage**, with the tests arriving in it. The Android repo has no PLAN.md; the
   commit body and this document are the record.
6. **No new dependency without an explicit ask.** The PDF stage in particular has a dependency
   fork; the default is no new artifact.

---

## Stage 1 — Prompt placeholders (M18.4)

**Goal.** `{{cur_date}}`, `{{cur_time}}`, `{{cur_datetime}}`, `{{timezone}}`, `{{model_name}}`,
`{{char}}`, `{{user}}`, `{{location}}` and `{{os}}` (plus the aliases `{{date}}`, `{{time}}`,
`{{datetime}}`, `{{model}}`, `{{persona}}`, `{{system_version}}`) resolve when a request is
composed. The stored persona prompt is untouched; an unknown key is left exactly as written.

**Port.** `core/src/main/kotlin/com/nikosm/voiceassistant/PromptPlaceholders.kt` — essentially
unchanged. The only Android adaptation is `{{os}}`: use `"Android " + Build.VERSION.RELEASE` (no
`Build.MODEL`; the device name is not useful in a prompt and is one more identifier to leak).

**Land.**
- New `PromptPlaceholders.kt` in the Android package.
- `SettingsManager`: `user_nickname_v1` (`getUserNickname`/`saveUserNickname`), a Settings →
  General → Identity row, and `userNickname` in `BackupData` (defaulted).
- Request builders: the direct-Ollama path, the cloud path and the scheduled-skill builder each
  pass one `placeholderValuesFor(persona)`. Resolve the persona prompt there; `turnContextWithContext`
  (Stage 2) resolves skill and lorebook text with the same values.
- The gateway assembles its own prompt and stays out, as on Linux.

**Data.** `userNickname: String? = null` in `BackupData`; a null or absent value leaves the
existing nickname alone on import (the same rule as the Linux backup).

**Tests.** Port `PromptPlaceholdersTest.kt` unchanged (pure; the clock is injected). Add one
builder test that a persona prompt containing `{{user}}` and `{{cur_date}}` reaches the captured
request body with the nickname and today's date, and that a prompt with `{{example}}` keeps it.

**Accept.** Every key and alias resolves; case-insensitive, tolerant of inner spaces; an unknown
key survives; a null value leaves the stored prompt byte-identical; the nickname round-trips in a
backup. **Effort:** hours.

---

## Stage 2 — Lorebooks (M18.1)

**Goal.** A shared library of entries; a persona references books by id; an entry activates
ALWAYS or by keyword against the user's current message and the last N messages. Caps: 100 entries
per book, 2,000 characters per entry, 8,000 injected characters per turn, scan depth 1–50 (default
10). The block is labelled **user-authored context**, never instructions.

**Port.** `Lorebook.kt` (pure: `Lorebook`, `LorebookEntry`, `LorebookActivation`,
`activatedLorebookEntries`, `lorebookBlockForTurn`, `UsedContextItem`, the cap constants). Port
`LorebookScreens.kt` and adapt the Compose APIs; the Android app already has `PersonaEditor.kt`
and `SettingsScreens.kt` sections to host the library and the per-persona references.

**Land.**
- `SettingsManager`: a `lorebooks` JSON blob (library), `persona_lorebooks_<name>` (enabled ids),
  rename/delete migration, and the restore sweep. **Watch the prefix trap**: Linux learned that
  `persona_memory_` is a prefix of `persona_memory_enabled_`; give the library and the reference
  keys distinct prefixes and test the sweep.
- `PersonaEditor`: a Lorebooks section (enabled/disabled per book, like the skills section).
- `SettingsScreens`: the library editor (books and entries).
- `AssistantServiceContext.kt`: add `turnContextWithContext` beside `turnContextWithSkills` — the
  same shape as Linux: skills + lorebooks + placeholder resolution + `usedContext`. Keep
  `turnContextWithSkills` for the room call and the existing tests.
- Call sites: the text and voice paths use `turnContextWithContext` (`AssistantServiceChat.kt`),
  the scheduled runner uses it, and rooms join in Stage 4.

**Data.** `BackupData.lorebooks: List<Lorebook> = emptyList()` and
`personaLorebooks: Map<String, List<String>> = emptyMap()`; both defaulted. Deleting a book prunes
persona references; renaming a book is an id-stable edit; deleting/renaming a persona follows the
existing name-keyed migration.

**Tests.** Port `LorebookTest.kt` and `LorebookSettingsTest.kt`. Extend the existing
`SkillInjectionTest` with the Linux M18 lorebook cases (a keyword entry reaches the system prompt
and the ledger; a non-matching turn injects nothing; the content never leaks into the transcript).
Add backup round-trip and orphan-sweep tests.

**Accept.** ALWAYS always fires; a keyword fires only inside its window; a disabled entry, book or
persona reference never fires; case sensitivity and scan depth hold; the block is capped and
labelled; a deleted book leaves no enabled-but-missing row; an old backup decodes.

**Effort:** 1–2 days.

---

## Stage 3 — Context transparency (M18.2)

**Goal.** The chat shows a compact row under the user message naming what the turn actually
injected: a memory count, matched skills, activated lorebook entries with the reason
(`keyword: Vee`, `always`).

**Decision: add the field to `ChatMessage`.** Linux had to side-record because `Models.kt` is a
COPY file. Android owns `Models.kt`, so add
`val usedContext: List<UsedContextItem> = emptyList()` to `ChatMessage` and persist it with the
message. Defaulted, so old transcripts and backups decode; Linux's backups ignore the extra key
with its `ignoreUnknownKeys` setting, and Linux reads its own side ledger.

**Land.** `Models.kt`; `AssistantServiceChat.kt` where the turn is applied; `ChatComponents.kt`
(chip row); `RoomMessage` stays without it in v1 (a room round has several personas and the
context belongs to the round, not one bubble — the same deferral Linux recorded).

**Tests.** Pure formatting; a turn with memory + a matched skill + a fired lorebook shows exactly
the three items; a turn with none shows no row; an old message decodes with an empty list.

**Accept.** Reopening the chat shows what was sent, not a reconstruction from changed settings;
the row names entries but never prints their injected text. **Effort:** ~1 day.

---

## Stage 4 — Room context (the Linux 2026-11-08 slice)

**Goal.** A room speaker brings its own skills, lorebooks and placeholder resolution, exactly as
single chat and voice do. Memory stays out.

**Land.** `AssistantServiceRoomTurns.kt:350` currently calls `base.withSkills(...)`; replace it
with `turnContextWithContext(userText, persona, base.history.orEmpty(), base)`, the same one-line
change Linux made. On Android this is a plain edit — no COPY file, no demotion — but record it in
the commit body.

**Also fix the room query bug here.** The room path passes
`text = roomTurnInstruction(persona, room)` to `performCloudChat`/`performDirectOllamaChat`
(`AssistantServiceRoomTurns.kt:362,414`); the request builders use that same `text` for
`fetchWebSearchContext` and `fetchRagContext`, so a room persona with web search or RAG enabled
searches for the internal "it's your turn" instruction. Decide one:
- add a `contextQuery: String?` (or `searchText`) parameter to the builders, defaulting to `text`,
  and pass the last user turn from the room path; or
- disable web search and RAG for room personas and say so in the editor.
The first preserves the feature; the second is smaller and matches the "rooms are a narrower
surface" rule. Record the choice.

**Tests.** Port `RoomContextInjectionTest.kt` (five tests: ALWAYS injection and preamble order,
keyword firing, non-matching, memory exclusion, per-persona placeholders). Add a room web/RAG test
if the query fix is chosen.

**Accept.** A room speaker's ALWAYS/keyword lorebook reaches its system prompt; the room preamble
stays first; skill/lorebook placeholders resolve; a private memory note never appears; no tool
loop is introduced. **Effort:** ~½ day after Stages 1–2.

---

## Stage 5 — Session model override (M11)

**Goal.** The chat header can choose a model for the current session only; the persona's stored
model is unchanged and the override dies with the process.

**Port.** `SessionModelScreens.kt` (picker) and the Linux service helpers
(`sessionModelOverrides`, `sessionModelOverrideFor`, `withSessionModel`). Check the exact Linux
semantics before writing: the map is in-memory, keyed by persona, and the request builders resolve
`override ?: persona.model`.

**Land.** `AssistantService.kt`; `AssistantServiceChat.kt` builders; `MainVoiceScreen.kt` header
menu (the overflow at ~1451/2045 is the pattern). Do not put it in `Persona` or the backup.

**Tests.** Port `SessionModelsTest.kt`; a builder test that the override reaches the request and
the persona on disk is untouched; a UI test that selecting a model updates the header and a
restart clears it.

**Accept.** The override applies to the next turn; clearing it restores the persona model; a
persona switch uses that persona's own override; nothing is persisted. **Effort:** ~½ day.

---

## Stage 6 — Transcript search (M13)

**Goal.** Search across the main chat, every persona conversation and every room; show a snippet;
open the hit.

**Port.** `TranscriptSearch.kt` (pure matching/snippet and the service wrapper) and
`TranscriptSearchScreens.kt` (dialog). Adapt the wrapper to Android's stores: main `_messages`,
`personaMessages`, and room transcripts.

**Land.** `MainVoiceScreen.kt` header menu (Linux opens the dialog from the header at ~400/421/997);
a `TranscriptSearchDialog` in the Compose tree.

**Tests.** Port `TranscriptSearchTest.kt`; add a service test over fabricated transcripts in all
three kinds; a UI test that a hit opens the right conversation.

**Accept.** Case-insensitive search; persona/room names in the results; the snippet shows the
match; selecting a hit switches to that conversation; no content is written anywhere.
**Effort:** ~1 day.

---

## Stage 7 — Scheduled skills (M15)

**Goal.** A skill runs daily at a chosen local time, for a chosen persona, with a stored prompt
and the skill's instructions. One occurrence per day; no catch-up storm after the device sleeps.

**Port.** `ScheduledSkills.kt` (model and pure time math: `parseScheduledTime`,
`scheduledOccurrenceOn`, `nextScheduledOccurrence`, `dueScheduledOccurrences`,
`scheduledSkillEligibility`), `ScheduledSkillRunner.kt` (request building; adapt), and
`ScheduledSkillScreens.kt` (editor).

**Land.** `SettingsManager` (scheduled skills, per persona), `SpontaneousDeliveryWorker`/
`SpontaneousScheduler` as the WorkManager pattern: **one-shot followed by a self-reschedule**, not
a periodic request whose drift compounds; use the same no-catch-up rule as the spontaneous
scheduler. The runner's request must use `turnContextWithContext` so placeholders, skills and
lorebooks are the same as a manual turn. Consider a notification on completion; silent is the
default.

**Data.** `BackupData.scheduledSkills: List<ScheduledSkill> = emptyList()` (decide whether the
last-run timestamps travel; Linux's rule is the reference). Rename/delete migration for personas.

**Tests.** Port `ScheduledSkillsTest.kt`, `ScheduledSkillSettingsTest.kt`,
`ScheduledSkillServiceTest.kt` and `ScheduledCloudSkillTest.kt` where they do not need the Linux
service; add a fake-clock test for due/no-catch-up and a WorkManager reschedule test if the
infrastructure allows it.

**Accept.** The chosen local time is honoured within WorkManager's window; the same occurrence is
never run twice; a device that slept through several occurrences runs at most the due one; a
deleted/renamed persona or skill disables or migrates the schedule; a cloud persona follows the
eligibility rule recorded on Linux. **Effort:** 1–2 days.

---

## Stage 8 — Reply notifications (M14)

**Goal.** When a reply settles while the app is not in the foreground, post one notification; a
tap opens the chat. Silent mode wins; a foreground app posts nothing.

**Port.** `ReplyNotifications.kt` (pure body extraction). The Linux focus aggregation
(`reportWindowFocus`/`setWindowFocused`) becomes Android's foreground/background signal:
`ProcessLifecycleOwner` or an explicit visible-activity flag set from `MainActivity`.

**Land.** `AssistantService.kt` at the reply-settle point; reuse the notification channel and
intent plumbing in `SpontaneousNotifications.kt`; add the Settings → Notifications switch
(`notify_replies_when_unfocused`, default on) and a backup field only if the switch should travel
(Linux stores it locally; keep it local on Android too unless the user wants it backed up).

**Tests.** Port `ReplyNotificationTest.kt` (pure body: first line, truncation, image-only/error
messages); a fake-notifier test for foreground/background and silent; an instrumentation test for
the tap intent if the harness supports it.

**Accept.** One notification per settled reply; no duplicate when the app comes forward; silent
mode and the foreground suppress it; the notification names the persona and opens that
conversation. **Effort:** ~1 day.

---

## Stage 9 — Screen vision (M19)

**Goal.** The model can ask to see the screen. Every capture asks first (no session trust), the
image goes only to the persona's direct Ollama vision model, and only the description returns.
Off by default; global and per-persona policy.

**Port.** `ScreenCapture.kt` (the seam, `screenVisionPrompt`, `frameScreenDescription`,
`screenToolSpec`, `screenToolContractFor`), `ScreenTools.kt` (approval gate, mode policy, executor,
audit), `ScreenAudit.kt` (JSONL; adapt the path to `context.noBackupFilesDir` or `filesDir`), and
`ScreenScreens.kt` (settings and the approval dialog). The Android tool declaration and executor
plug into `McpTools.kt`/`AssistantServiceToolLoop.kt`, which already carry MCP and memory.

**Android implementation.** A `MediaProjection` capture: a foreground service with
`foregroundServiceType="mediaProjection"` (and `FOREGROUND_SERVICE_MEDIA_PROJECTION` on API 34+),
`ImageReader`/`VirtualDisplay`, one PNG frame, then delete the temp file. The system consent screen
is per projection session; the **app-level per-capture dialog remains** — the system grant is not
treated as session trust. The manifest, the service type and the Android 14 `MediaProjection.Callback`
requirement are the main risks.

**Data.** The policy keys are `screen_mode` (global) and `persona_screen_mode_<name>` (override);
the policy does not travel in the backup (Linux records that decision: it is a device permission).
The audit stays on-device.

**Tests.** Port `ScreenToolTest.kt`, `ScreenToolExecutorTest.kt`, `ScreenApprovalGateTest.kt`,
`ScreenSettingsTest.kt`; a fake capture seam (no real projection); audit assertions that the image
and description are never written.

**Accept.** OFF offers no declaration and enters no loop; ASK offers the tool only with a direct
Ollama vision target; a refusal, dismissal or timeout captures nothing and records which; an
approved call captures once with the approved question; the image is never in the transcript,
settings or audit; a corrupt policy decodes to OFF; a rename carries the override and a delete
drops it. **Effort:** 2–3 days.

---

## Stage 10 — PDF/DOCX/OCR (M18.3)

**Goal.** Attach a PDF or DOCX; text PDFs yield their text, a scanned page is OCR'd through the
persona's direct Ollama vision model; DOCX yields its body text. Caps: 100 pages, 10 OCR pages,
150 dpi, 200,000 characters, 25 MB. Nothing leaves the device except to the model the user
configured.

**Port.** `DocumentText.kt` (pure: DOCX via `ZipInputStream` + StAX, PDF page splitting, OCR
threshold/planning) and `DocumentOcr.kt` (direct Ollama vision target and request). `DocumentTools`
is the seam to rethink: Linux takes `Path`; Android gets a `content://` `Uri`, so the Android
implementation opens an `InputStream` from `ContentResolver` and the pure parser stays.

**PDF text extraction is the fork.** Android's `PdfRenderer` renders pages, it does not extract
text. The no-dependency path (recommended for v1) renders each low-text page and OCRs it through
the vision model — the same path as a scanned page on Linux — at the cost of 10 pages and a vision
call each. A text extractor would need `PdfBox-Android` (a new dependency; ask first). Decide
before writing the stage.

**Land.** The attachment picker (`MainActivity`/`ChatComponents`/`MainVoiceScreen` — Android
already has image attachments and the `attachments` request field); `DocumentTools`; the direct
Ollama vision call.

**Tests.** Port `DocumentTextTest.kt` (fabricated DOCX and page planning; no user document); OCR
tests with a fake Ollama; a picker test; a missing/failed path test (poppler's role becomes "no
PDF renderer" on Android).

**Accept.** A text PDF yields text (if the extractor is added) or a sentence; a scanned page is
OCR'd through the direct model; a DOCX yields its body; a gateway-only persona and a model that
cannot see images produce a sentence; caps hold; nothing is stored after the turn.
**Effort:** 2–4 days.

---

## Stage 11 — Live HUD motion (M20, partial)

**Goal.** The existing Celestial HUD reacts to the assistant's own voice, not just the
microphone, and can carry the persona-tinted state visuals.

**Port.** `AudioEnvelope.kt` (pure PCM16/WAV RMS and envelope mapping). Do **not** port
`LiveHud.kt`, `LiveHudPalette.kt` or `NebulaShader.kt` as-is: the shader is Skiko
(`RuntimeEffect`), the window/tray/cinema pieces are desktop concepts, and the Android HUD is a
screen inside the app. The palette/state math is portable; the shader would need an AGSL
(`RuntimeShader`, API 33+) implementation with a Compose Canvas fallback.

**Land.** `AssistantServiceAudio.kt`: publish a `speechAmplitude` from the PCM the process already
holds — Gateway chunk WAVs and replays. Android's system `TextToSpeech` exposes no samples; when
there is no measured PCM, use the same bounded decorative cadence Linux uses and **do not claim a
measurement**. `CelestialHud.kt` consumes the new amplitude (it already consumes
`micAmplitude`); optional AGSL shader behind an API check with a Canvas fallback.

**Tests.** Port `AudioEnvelopeTest.kt` (tone mappings, malformed WAVs) and
`SpeechAmplitudeTest.kt` (local/replay/stop wiring with fakes); a render smoke test for the HUD.

**Accept.** LISTENING reads the real mic peak; SPEAKING reads measured PCM where available and a
bounded fallback otherwise; a stopped/finished turn clears the amplitude; the HUD does not animate
a measurement it does not have. **Effort:** 2–4 days.

---

## Stage 12 — Cross-platform fixes (anytime)

1. **Empty transcription result.** `AssistantServiceChat.kt:232` and `:382` still throw
   `Exception("Empty transcription result")`. Hands-free triggers on far more than speech, so a
   cough arrives as a `SEVERE` stack trace and an `Error:` bubble. Decide on both platforms:
   treat "nothing recognised" as routine (no error bubble, no SEVERE), or keep a quiet message.
   Add the test that fails before the change.
2. **Room web/RAG query** — see Stage 4.
3. **Thinking** — already present upstream; verify the QwQ/Ornith names and the live catalog
   capability match the Linux 0.2.7 fix before assuming it is done.

---

## Sequencing

```
1 placeholders ──► 2 lorebooks ──► 3 context chips
                       └─────────► 4 room context (also fixes the room query bug)
5 session override ─┐
6 transcript search ─┤ independent after 2/3
7 scheduled skills ──┘ (uses turnContextWithContext)
8 reply notifications ─ independent
9 screen vision ──────┐ both use the direct Ollama vision target and the existing tool loop
10 PDF/DOCX/OCR ──────┘
11 Live HUD motion ─── independent
12 cross-platform fixes ─ anytime
```

Suggested release: one Android minor version for Stages 1–8 plus 12 (content/UI work), and a
second for 9–11 (device permissions and visuals), so the MediaProjection and storage risks do not
hold the content features. The user's latest Android is 1.0.10; 1.1.0 / 1.2.0 are the natural
names, but the bump is the user's call.

## Test strategy

- **Pure tests port byte-identically** where they touch no Android type:
  `PromptPlaceholdersTest`, `LorebookTest`, `SessionModelsTest`, `TranscriptSearchTest`,
  `ScheduledSkillsTest`, `ReplyNotificationTest`, `DocumentTextTest`, `AudioEnvelopeTest`.
- **Settings tests** (`LorebookSettingsTest`, `ScheduledSkillSettingsTest`, `ScreenSettingsTest`)
  adapt to `SettingsManager(Context)` and `SharedPreferences`; keep the tolerant-decoder cases
  (corrupt JSON, absurd values).
- **Service tests** (`RoomContextInjectionTest`, `ScheduledSkillServiceTest`,
  `ScheduledCloudSkillTest`, `SpeechAmplitudeTest`, the screen executor tests) use the Android
  service's fakes; every service built is shut down in teardown (the Linux lesson from M7 — a
  leaked coroutine fails whichever test runs next).
- **UI tests** are Compose tests in the Android test tree; the Linux Compose runner is not a
  source of truth for Android's test harness, only for the assertions.
- **Backup compatibility** gets one test per new field: an old JSON decodes to the default; the
  field round-trips; an unknown field is ignored by the other build.

## Risks

| Risk | Where | Mitigation |
|---|---|---|
| MediaProjection consent is per session, not per capture | Stage 9 | Keep the app-level per-capture dialog; treat the system grant as transport, not trust. Test refusal at both layers. |
| Android 14 `foregroundServiceType="mediaProjection"` + `FOREGROUND_SERVICE_MEDIA_PROJECTION` | Stage 9 | Manifest and service changes; declare the type; handle the projection `Callback`; test on API 34+. |
| WorkManager exactness and Doze | Stage 7 | One-shot self-reschedule, no catch-up storm, the same rule as `SpontaneousScheduler`; test the pure time math, not wall-clock. |
| Compose API drift between Compose Multiplatform and AndroidX | Stages 2,3,5,6,7,8,9 | Adapt the UI files; do not copy them byte-for-byte. |
| Settings prefix collisions (the `persona_memory_` trap) | Stage 2 | Distinct prefixes; explicit restore sweep; test that the library key is not read as a persona name. |
| `ChatMessage.usedContext` and the Linux backup | Stage 3 | Defaulted field; Linux ignores unknown keys; add a cross-build backup test if the two apps are used together. |
| Android TTS exposes no PCM | Stage 11 | Measure only Gateway/replay PCM; keep the bounded fallback and say it is not a measurement. |
| Scoped storage | Stage 10 | SAF `InputStream`; no filesystem workspace tools; PDF via renderer, not paths. |
| New dependency pressure (PDFBox-Android) | Stage 10 | No-dependency OCR path in v1; ask before adding a library. |

## What not to port

- `FsTool*` filesystem tools (scoped storage; the workspace-root model is different).
- `Command*` terminal tools (`run_command` is a desktop tool).
- The desktop Live HUD window, tray, cinema mode, always-on-top, geometry, HOST panel and weather
  panel (`SystemTelemetry`, `Weather`, `LiveHud.kt`, `Tray.kt` desktop parts).
- `AppEnv`, `platform/linux/`, `desktop/Main.kt`, packaging and the COPY/sync bookkeeping.
- The Linux room COPY demotion: Android's `AssistantServiceRoomTurns.kt` is editable; just change
  the line.

## File mapping

| Linux source (reference) | Android landing | Note |
|---|---|---|
| `PromptPlaceholders.kt` | new file | `{{os}}` becomes `Android <release>` |
| `Lorebook.kt` | new file | pure; port as-is |
| `LorebookScreens.kt` | Settings/PersonaEditor section | Compose adapt |
| `AssistantServiceContext.kt` | same file | add `turnContextWithContext` |
| `RoomContextInjectionTest.kt` | room service test | port the five cases |
| `AssistantServiceRoomTurns.kt` (Linux demoted line) | same file | `withSkills` → `turnContextWithContext`; fix the room query |
| `SessionModelScreens.kt` + service helpers | `MainVoiceScreen` header + `AssistantService` | in-memory only |
| `TranscriptSearch.kt`, `TranscriptSearchScreens.kt` | new files + header menu | store adapters |
| `ScheduledSkills.kt`, `ScheduledSkillRunner.kt`, `ScheduledSkillScreens.kt` | new files + WorkManager | one-shot chain |
| `ReplyNotifications.kt` | `AssistantService` + `SpontaneousNotifications` | foreground signal |
| `ScreenCapture.kt`, `ScreenTools.kt`, `ScreenAudit.kt`, `ScreenScreens.kt` | new files + MediaProjection | policy/approval as Linux |
| `DocumentText.kt`, `DocumentOcr.kt`, `DocumentTools.kt` | new files + SAF | no new dependency in v1 |
| `AudioEnvelope.kt` | new file + `AssistantServiceAudio` + `CelestialHud` | no Skiko shader |
| `AssistantServiceChat.kt` (Linux fixes) | same file | empty transcription; placeholders; tool contract |

## Definition of done for each stage

1. The Android build compiles and every new/changed behaviour has a test that fails before and
   passes after.
2. The Linux test named above is either ported or its absence is explained in the commit body.
3. Every new persisted field is defaulted, round-trips through a backup, and leaves an old backup
   decodable.
4. The user's live acceptance is recorded in the commit or the release note — the Android app is
   judged by running it, not by the build alone.
5. No new dependency without an explicit ask; no change to the upstream Linux tree (it stays
   read-only).
