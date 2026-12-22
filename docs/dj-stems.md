# Voice separation server

DJ mode on Android can play the voice of one song over the music of the next. The app does not separate voices itself: the user runs a server that does, and enters its address and key in the AI DJ settings. The feature is off by default, and no address is built in.

## API

Every request carries `Authorization: Bearer <key>` when a key is set. JSON field names are exact.

| Request | Answer |
| --- | --- |
| `GET /health` | `{"status": "ok", "model": "htdemucs", "device": "cuda"}` |
| `POST /v1/separate`, multipart field `file` | `{"id": "..."}`, with an id of letters, digits, `-` and `_` |
| `GET /v1/jobs/{id}` | `{"status": "queued"}`, where the status is `queued`, `running`, `done` or `error` |
| `GET /v1/jobs/{id}/vocals` and `/instrumental` | FLAC, 16-bit, 44.1 kHz stereo |
| `DELETE /v1/jobs/{id}` | Any success; the server drops the job and its audio, even while it runs |

A wrong key gets 401 or 403. Other fields are ignored. The app sends a 16-bit WAV of up to 65 seconds and no title. Each stem must have the length of what was sent and no offset from it, because the app lines them up by position alone.

## Behavior

- Both songs are sent before the first poll, so the server may queue them. The job is polled every second and deleted when the app has what it needs or gives up.
- The app stops waiting once the last phrase that could still be used has passed. It asks `/health` once per transition, and leaves a server that does not answer alone for three minutes. A clip that failed is not sent again in the session.
- Results stay in the app cache, up to 200 MB, and are dropped when `/health` reports another `model`.
- Plain HTTP is accepted only for addresses in the local network or in Tailscale's range. It uses a Ktor CIO client that only `DjStemClient` holds, because the network security configuration cannot name address ranges; it keeps forbidding cleartext for everything else. Redirects are not followed.
- The address and the key are in `secureSettingsKeys`. Diagnostics never contain the key.
