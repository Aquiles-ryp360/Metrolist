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

A wrong key gets 401 or 403; `/health` may skip that check. Other fields are ignored. The app sends a 16-bit WAV of the chosen part, usually 10 to 30 seconds, and no title. Each stem must have the length of what was sent and no offset from it, because the app lines them up by position alone.

## Behavior

- `DjAcapellaPlanner` works in the background while the playlist goes on, because a home computer can need minutes per phrase. It measures up to ten upcoming songs, finds the pairs whose tempos can meet, those in the same key first, and sends their timed lyrics to the user's AI, which picks at most three phrases and the lines that answer them. Songs without timed lyrics can only be the music, not the voice.
- The songs of a planned mix are held back: other songs of the queue play first, and the DJ's own ordering only moves those. Nothing depends on how long the server takes.
- A finished mix gets its turn after at least three other songs, while another one is finished too. Without that reserve it waits for up to five songs, or until no others are left. Then its voice song moves to the next place and its partner right behind it. As soon as the partner is loaded the mix takes its place in the voice song, before anything else is measured. The voice song ends on the chosen phrase.
- With less than two mixes planned, more are planned, asking the AI once per song at most. A plan lasts as long as both of its songs are still to come, also when the same playlist is started again from another song. Another playlist drops it, deletes its jobs and starts over.
- Every planned pair is measured before anything is separated. One whose beat, bars or tempo turn out not to be certain is dropped then, and another takes its place.
- The voice is separated first, and what is heard in it decides where the mix goes. The next song follows only if the voice can be used. Among the bars to drop on, those after a pause of the singer come first. If there is no pause, the voice is cut at the drop and its echo rings out.
- Only the bars of the mix are separated, with the bar in which its music fades and one more to spare around the voice. When the timed lyrics show that nobody sings in the next song before the drop, that song is not sent at all.
- A mix counts as finished only after it was laid out once with the separated audio, so a stretch without a voice or an unreadable file is found out while other songs play. When a finished mix does not play after all, the diagnostics say why.
- One clip is sent at a time. Its job is polled every second, after half a minute every five, and deleted when the app has what it needs or gives up.
- Short network failures are waited out, for about a minute while a job runs. After a longer one the mix is kept and tried again later, three times at most. The job is then left on the server and its id is remembered, so the next try only asks for the result; a 404 for a job means that it is gone, and the audio is sent again. Jobs left behind by dropped mixes are deleted when the server is next reachable, after two hours; those of mixes still planned are kept however long the server was away. `/health` is asked before each round of work, one a minute at most. A clip that the server reports as an error is not sent again in the session.
- The plans, finished or not, are written to one file in the app cache, so they survive when the app is closed. It holds song ids, times, measurements and the names of the stems, no lyrics. A mix is taken out once it plays or one of its songs leaves the queue, and the file is ignored after three days.
- The music under the voice changes its speed by up to 6 percent to meet the tempo of the voice. If that is not enough, both come half of the way, up to 12 percent in all: the voice is stretched with its pitch kept, see `fittedVoice`, and the hats that otherwise announce the next song are left out. Songs further apart, or whose tempo reads differently at the start and in the phrase, are not mixed this way. Where the bars start has to be clear in one place of the song or the same in two.
- The voice always keeps its pitch, because moving it is heard. When its notes clash with the music of the next song (`singsInKey`), only the rhythm of that music plays under it, for 16 beats instead of up to 32, and the drop brings the rest.
- Voice and music are brought to a fixed share of the loudness of the songs they come from, see `balanced`. In the bar before the music of the next song comes in, the music of the current song fades away under its voice. The separated voice is part of the track, so the singing itself goes on unchanged through that bar, while it slowly reaches its new level. It is stretched, if at all, only after the bar.
- The debug build can force acapellas in **Force a mix style**, without asking the AI. **Acapella** starts with the pairs that fit best in key and in how certain their bars are. **Voice alone** is for judging the separation: up to 24 seconds of the voice play in their place in the song exactly as the server returned them, with nothing under them, and then the next song drops. Both leave one song between two mixes. Another choice counts at once and drops the mixes planned for the one before, except the one at the end of the current song.
- Results stay in the app cache, up to 200 MB, and are dropped when `/health` reports another `model`.
- Plain HTTP is accepted only for addresses in the local network or in Tailscale's range. It uses a Ktor CIO client that only `DjStemClient` holds, because the network security configuration cannot name address ranges; it keeps forbidding cleartext for everything else. Redirects are not followed.
- The address and the key are in `secureSettingsKeys`. Diagnostics never contain the key.
