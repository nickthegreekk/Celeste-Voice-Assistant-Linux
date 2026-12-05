# Locking down Ollama: server-side requirements

**Audience:** the agent (or administrator) configuring the Ollama hosts, after the client-side
change in this repository (commit `596bc4e`) and in the Android app (commit `ebe7cbc`).
**Status:** the application already sends the token on every Ollama path. Nothing in this guide
requires a code change in either client.

## 1. What the clients send, and when

A server entry in Settings → Servers → Ollama has three auth modes:

| Mode | Header |
|---|---|
| None | no `Authorization` header |
| Basic | `Authorization: Basic <base64 user:password>` |
| **Api key** | `Authorization: Bearer <key>` |

Only the **Api key** mode is this guide's subject. A blank key sends **no** header on purpose —
the server's own 401 is what the user sees, never an empty `Bearer `.

With Api key set, the header is attached to **every** request the app makes to that entry:

| Request | Used for |
|---|---|
| `GET /api/version` | Settings → Health "Check now" |
| `GET /api/tags` | model list (Settings refresh and startup fetch) |
| `GET /v1/models` | fallback probe when `/api/tags` is not an Ollama answer |
| `POST /api/show` | per-model capabilities/context length in the Models screen |
| `POST /api/chat` | streaming chat, spontaneous messages, scheduled skill runs, suggested replies, OCR and screen vision |

The Voice Gateway and the cloud providers are **separate entries with their own credentials**;
this guide does not apply to them. The RAG microservice keeps its own Basic auth.

Two client-side facts the proxy must accommodate:

- **`/api/chat` is streamed as NDJSON** and parsed line by line. A proxy that buffers the
  response makes the reply appear after a long pause, or time out mid-generation.
- **Generation can run for minutes** (model load, long context, thinking models). Timeouts
  shorter than the slowest answer surface as 504/stalls in the app.

## 2. Shape the server side

Ollama 0.40.19 (the version installed on the build host) has **no native API-key option**. Lock it
down with a reverse proxy that checks the header, while Ollama itself listens only on loopback.

Target topology:

```
LAN / Tailscale clients ── HTTPS or HTTP ──► proxy :11434 ──► Ollama 127.0.0.1:11434
                                             (checks Bearer)     (not reachable directly)
```

Requirements:

1. **Bind Ollama to loopback.** In the systemd drop-in
   (`/etc/systemd/system/ollama.service.d/override.conf`) set
   `Environment="OLLAMA_HOST=127.0.0.1:11434"`, then
   `systemctl daemon-reload && systemctl restart ollama`.
2. **Proxy listens on the reachable interface** and forwards to `127.0.0.1:11434`.
3. **Every request without the exact header is answered `401`.** Do not special-case `/api/version`
   or `/v1/models` — the app sends the header to both.
4. **Streaming is not buffered** (`flush_interval -1` in Caddy, `proxy_buffering off` in nginx).
5. **Read timeout ≥ 15 minutes**, connect timeout short (5–10 s).
6. **TLS is recommended but not required.** The app's pinned client prompts once to approve a
   self-signed certificate; a plain-HTTP LAN route also works. Do not put the token on an
   untrusted network without TLS.
7. **One token per Ollama instance**, generated randomly (≥ 32 bytes, e.g.
   `openssl rand -hex 32`). Each app server entry carries its own token. Store it root-only
   (`0600`), never in world-readable config or shell history; put it in a file and have the
   proxy read it if your proxy supports that.

### Caddy example

```caddyfile
:11434 {
    @unauthorized not header Authorization "Bearer REPLACE_WITH_TOKEN"
    respond @unauthorized 401

    reverse_proxy 127.0.0.1:11434 {
        flush_interval -1
    }
}
```

Caddy's default read timeout is no read timeout; if you add `timeouts`, keep
`read_body`/`write` well above the longest generation.

### nginx example

```nginx
server {
    listen 11434;
    # listen 443 ssl;  # preferred when reachable beyond a trusted LAN

    if ($http_authorization != "Bearer REPLACE_WITH_TOKEN") {
        return 401;
    }

    proxy_http_version 1.1;
    proxy_set_header Connection "";
    proxy_buffering off;
    proxy_read_timeout 3600s;
    proxy_send_timeout 3600s;

    location / {
        proxy_pass http://127.0.0.1:11434;
    }
}
```

`if` with a `return` is safe here; do not use `if` to proxy. An `Authorization` value may contain
characters special to your proxy's config language — a hex token avoids the problem entirely.

### Firewall

Only the proxy's port is reachable from the LAN; `11434` on the loopback interface is not exposed.
Restrict the proxy port to the trusted subnet or Tailscale interface. Verify from a second machine.

## 3. Verification

From a machine on the same network as the proxy (`HOST` = the proxy's address):

```sh
# Must be 401
curl -s -o /dev/null -w '%{http_code}\n' http://HOST:11434/api/version

# Must print {"version":"..."}
curl -s -H 'Authorization: Bearer TOKEN' http://HOST:11434/api/version

# Must print the model list
curl -s -H 'Authorization: Bearer TOKEN' http://HOST:11434/api/tags

# Must stream (lines arrive incrementally, not after a pause)
curl -sN -H 'Authorization: Bearer TOKEN' \
     -H 'Content-Type: application/json' \
     -d '{"model":"MODEL","messages":[{"role":"user","content":"Say hi"}],"stream":true}' \
     http://HOST:11434/api/chat
```

Then in the application:

1. Settings → Servers → Ollama → edit the entry → Authentication: **Api key** → paste the token.
2. **Test Connection** inside the dialog must succeed; the status dot and Settings → Health
   ("Check now") must show Online/OK.
3. Refresh the model list (↻ on the server row) and open the per-server **Models** screen.
4. Send one chat turn, and with a vision model attached, one image/OCR turn.

A 401 anywhere in steps 2–4 means the proxy is rejecting a request the app did send the header on;
check the token spelling (no trailing whitespace), the header name casing is irrelevant, and that
the proxy compares the whole `Bearer <token>` string.

## 4. Failure symptoms and their cause

| Symptom | Likely cause |
|---|---|
| Every path "Unauthorized" | token mismatch; or proxy stripping/rewriting `Authorization` |
| Chat works, model list/health fails | an older client; before `596bc4e`/`ebe7cbc` the list and catalog sent Basic only |
| Reply arrives all at once after a long pause | response buffering (missing `flush_interval -1` / `proxy_buffering off`) |
| 504 / stream cut mid-reply | proxy read timeout shorter than generation |
| `401` only on vision/OCR (Linux) or on the Models screen | same older-client cause: those paths were credential-less/Basic-only before `596bc4e` |

## 5. Client-side storage (read-only reference)

- Linux: the token lives in `~/.config/celeste-linux/settings.json`, mode `0600`; backups redact it
  (`BackupRedaction.kt`); it is never logged.
- Android: the entry is serialized in the app's encrypted preferences and redacted from exported
  backups the same way.
- Neither client discovers servers, sends the token to any other host, or can send it without the
  user having configured that entry.
