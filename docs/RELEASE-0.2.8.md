# Celeste 0.2.8

Personas take their lorebooks into rooms, and the Live HUD becomes a desktop surface: window
memory, a host panel, an opt-in weather panel, a tray entry, and cinema mode.

## What changed

**Rooms carry persona context.** A room turn now uses the same injection point single chat and
voice use: each speaker brings its own enabled lorebooks (ALWAYS or keyword, against the user's
latest message and the last 50 transcript entries), and skill/lorebook text resolves `{{char}}`,
`{{user}}`, `{{cur_date}}` and the rest per persona. The room preamble still comes first, and the
injected block is counted by the same budget math. `AssistantServiceRoomTurns.kt` was deliberately
demoted COPY → PORT+ for one line to make this the same code path rather than a second one.
**Memory stays out** — `isSingleChat` is false in a room, which is M10's recorded exclusion — and
tools, screen vision and the Live HUD remain out of the room path by design.

**The Live HUD grows up.**
- The five controls are a centred cluster; the fifth opens the main window.
- The persona name in the top bar opens a persona switcher.
- An always-on-top toggle (off by default) persists.
- The HUD remembers its floating size and position in dp, saves them on close and on quit, and
  opens centred on the monitor under the cursor when nothing is saved or the saved monitor is
  gone.
- **Space** is push-to-talk; bare **M**, **H** and **S** toggle mute, hands-free and silence.
  F11/Esc keep their 0.2.7 meaning. A Space held while the window loses focus stops the capture.
- The tray gains a **Live HUD** item.
- **Cinema mode**: in fullscreen the top bar and controls fade after four idle seconds and the
  cursor hides; pointer movement or any key press restores both. Windowed mode always keeps its
  chrome.

**HOST panel.** Above the transcript, the HUD shows this machine's load and temperatures, read
locally from `/proc` and `/sys`:
`CPU 42% · 61°C` / `GPU 17% · 48°C · 9 W · 797 rpm` / `RAM 63% · LOAD 1.2 · SYS 34°C` /
`VRAM 6% (0.7/12.0 GB)` / `MODEL qwen3:8b`. Temperatures are amber from 75 °C and red from
85 °C. No helper process, no network, no new dependency. It is honest only about this machine:
Ollama exposes no remote host temperature, so the panel is labelled HOST and reports nothing for
a remote model.

**Weather panel.** Off by default. Select an MCP server in **Settings → Live HUD**, and the HUD
shows its current conditions and a short forecast, refreshed every 15 minutes while the window is
open (and not at all while minimised). The server's text is shown as written; today is skipped
when the forecast dates it, and the next two days are shown. A failed fetch keeps the last reading
and marks the header `STALE` after 30 minutes. The address is your MCP server configuration — no
URL is written into the application.

## Packages

| Package | Size | SHA-256 |
|---|---:|---|
| `celeste-linux-0.2.8-1-x86_64.pkg.tar.zst` (Arch) | 112,747,967 B | `b6e5f1a1b24d67f34f1f6ccf7dc8a0f7ab3fb1980800e2e6533154523f92d2f9` |
| `celeste-linux_0.2.8_amd64.deb` (Debian) | 100,914,092 B | `04c843cec0796e947b0dbc6bdd085426e94d141c3e315fe78f43e9c2a7eb9d32` |
| `celeste-linux-dbgsym_0.2.8_amd64.deb` | 1,451,236 B | `d051e5505eb56e6bc70353c90350b6077d705a651ce7b79e712d28ba1100bb03` |

Install:

```sh
# Arch
sudo pacman -U celeste-linux-0.2.8-1-x86_64.pkg.tar.zst

# Debian
sudo apt install ./celeste-linux_0.2.8_amd64.deb
```

The Debian package was built in the `packaging/debian/Containerfile` Debian 13 environment, so its
bundled runtime links Debian's glibc.

## Verification

- `./gradlew build` — green; 1,207 core tests and 109 platform tests, 0 failures.
- Both artefacts were extracted and searched: `core-0.2.8` and `platform-0.2.8` jars are present,
  along with `LiveHudKt`, `WeatherKt`, `SystemTelemetry`, `TrayKt`, `AppInfoKt` and
  `LinuxSystemTelemetry`; `APP_VERSION` reads `0.2.8`.
- `tools/sync-from-android.sh --check` — **no drift**; the pin matches upstream HEAD
  `99155cf4c84593c004d55966bec07d53d5ee2f1e`.
- `tools/network-audit.sh` — every URL literal is recorded in PLAN.md §5; the weather panel adds
  no literal because its address is the user's MCP server configuration.
- The weather endpoint was exercised live before packaging: it returned
  `Athens, Greece: 10.2°C, humidity 66%, wind 7.9 km/h, Clear sky` and a dated forecast. The HOST
  panel and the home control were exercised live in the same session.
- The room context slice is covered by `RoomContextInjectionTest` (ALWAYS/keyword, the memory
  exclusion and per-persona placeholders); a live room pass is still the user's to give.
- **Live acceptance, 2026-11-08: green.** The user confirmed weather, the HOST panel, the home
  control and cinema mode all work: fullscreen fades the top bar, controls and cursor after the
  idle window, and pointer movement restores them.
