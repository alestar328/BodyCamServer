# Evidence transcript — format v1

> **Copy.** The canonical version lives in `aeria-contracts/transcript-format.md`
> (with its `CHANGELOG.md`). Change it there first, then refresh this copy.

**Audience:** Nexus backend, and the two Android clients. Both `BodyCamServer`
(bodycam unit) and `AeriaNexusPrototype` (phone) produce **exactly this file**,
so the backend parses one format whichever device recorded the video.

Related: `upload-protocol.md` (how it is uploaded, `kind=transcript`),
`crypto-format.md` (FEVD v1, how it is encrypted) and `insights-schema.md`
(where the backend's own analysis, `source.provider: whisper`, will land).

---

## 1. What it is

A speech-to-text transcript of the audio of **one closed recording with audio**
— a video MP4 or an audio-only M4A (phone voice notes) — the same file that is
uploaded as `kind=evidence`. It is produced on the device that uploads that
evidence, when the recording closes (or, for imported media such as FalconOne
glasses videos, when it is imported), with **Whisper** (`whisper.cpp`), language
auto-detected.

It is a **separate file**. Nothing is burned into the video and the evidence is
not modified: the transcript points at the video by hash, never the other way.

It is **derived, not primary, evidence**: an automatic transcription that can be
wrong. The video is the evidence; the transcript is an index into it.

**Audio only, by design.** The device transcribes what is *said*; it does not
describe what is *seen*. The detailed account of the scene (people, objects,
actions) is the backend LLM's job, made from the video once — and only if — the
video is uploaded. This transcript is what the officer sees on the device, and
it is the first thing the backend gets about an incident.

## 2. File

- JSON, UTF-8, no BOM.
- Encrypted with FEVD v1 like the video, same recipients (`srv:<kid>`, `ks:`).
  What travels is `<base>.transcript.json.fev`, e.g.
  `36975_20260826_1731.transcript.json.fev` for the video
  `36975_20260826_1731.mp4.fev`.
- **Never uploaded in plaintext**, unlike the video. The video falls back to
  plaintext because losing evidence is worse; the transcript is derived and can
  always be regenerated, so if encryption fails the device keeps the job and
  retries it later. `encrypted` is always `true` for `kind=transcript`.

## 3. Schema

```json
{
  "schema": "falconone.transcript/1",
  "incident_id": "BWC-896E/INC_000009",
  "source": {
    "sha256_plain": "93aafe4b0f65…",
    "duration": 754.32,
    "recorded_at": "2026-10-02T09:14:05Z",
    "recorded_by": "bodycam"
  },
  "device": {
    "app": "bodycam",
    "unit_id": "BWC-896E",
    "device_model": "DSJ-ZXAN9A1"
  },
  "engine": {
    "name": "whisper.cpp",
    "version": "1.9.4",
    "model": "ggml-tiny-q5_1",
    "model_sha256": "818710568da3…"
  },
  "created_at": "2026-10-02T09:31:40Z",
  "processing_seconds": 811.4,
  "status": "complete",
  "error": null,
  "language": "es",
  "language_probability": 0.91,
  "text": "Policía, alto. Muéstreme las manos…",
  "segments": [
    { "id": 0, "start": 0.00, "end": 3.48, "text": "Policía, alto." },
    { "id": 1, "start": 3.48, "end": 6.10, "text": "Muéstreme las manos." }
  ]
}
```

| Field | Type | Notes |
|---|---|---|
| `schema` | string | Always `falconone.transcript/1`. A breaking change bumps the number; new optional fields do not. **Ignore fields you do not know.** |
| `incident_id` | string \| null | Same value as the `incident_id` upload metadata: `<unit>/<sequence>` on the bodycam, a UUID on the phone. Normally always present; `null` only on the phone, for a capture encrypted before its incident row existed — in that case the `incident_id` metadata key is omitted too, exactly as for evidence/proxy. |
| `source.sha256_plain` | 64 hex | SHA-256 of the **plaintext file** that was transcribed (MP4 or M4A) — the `sha256_plain` of the `kind=evidence` upload. This is the link to the evidence. |
| `source.duration` | number \| null | Seconds, of that file. `null` only with `status=failed` when the file could not even be read. |
| `source.recorded_at` | string | UTC, ISO-8601 with `Z`: wall-clock time of the **start** of the file — first frame of a video (pre-roll included on the bodycam), first sample of an audio note. Lets you place segments in absolute time. **Approximate when `recorded_by=falconone`**: it comes from the MP4 `creation_time`, i.e. the glasses' own clock, which is not synchronised. |
| `source.recorded_by` | string | Optional. Which device actually recorded the media: `bodycam` \| `phone` \| `falconone` (glasses video imported and uploaded by the phone). If absent, take `device.app`. `device` is who transcribed and uploaded; `recorded_by` is provenance. |
| `device.app` | string | `bodycam` \| `phone`. |
| `device.unit_id` | string | Bodycam only; absent on the phone. |
| `device.device_model` | string | `Build.MODEL`. |
| `engine.*` | strings | What produced it. `model` tells you the expected quality: `tiny` (bodycam) is noticeably worse than `base`/`small` (phone). |
| `created_at` | string | UTC, when transcription finished. |
| `processing_seconds` | number | Wall time spent transcribing. Informative. |
| `status` | string | See §4. |
| `error` | string \| null | Short reason when `status=failed`. |
| `language` | string \| null | **ISO 639-1** code as detected (`es`, `en`, `ca`…). `null` if nothing was detected. |
| `language_probability` | number \| null | 0–1, Whisper's confidence in `language`. Low values on short or noisy clips are normal — the language can be wrong, **even with a high value**: never use it to accept or reject a transcript. On the bodycam (change of 2026-11-29; installed on one unit; two results, not enough to show it improves detection) it is the average over up to three windows, weighted by how much speech each one has. |
| `text` | string | All segments joined by a space. Convenience for full-text search. |
| `segments[]` | array | In order, non-overlapping, may have gaps (silence). |
| `segments[].id` | int | 0-based, consecutive. |
| `segments[].start` / `.end` | number | **Seconds from the start of the file** (first frame / first sample), two decimals (Whisper's resolution is 10 ms). |
| `segments[].text` | string | Trimmed. Never empty. |

**Compatibility note.** `language`, `duration`, `text` and
`segments[{id,start,end,text}]` use the same names and units as OpenAI's
`verbose_json` transcription response, so a parser written for that reads the
core of this file. Two deliberate differences: `language` is an ISO 639-1 code
(not `"spanish"`), and `duration` lives in `source`.

## 4. Status

| `status` | Meaning | `segments` |
|---|---|---|
| `complete` | Whole audio transcribed. | ≥ 1 |
| `no_speech` | Whole audio processed, nothing recognised as speech. A valid result, not an error. | `[]` |
| `failed` | Could not transcribe (no audio track, decoder error, out of memory…). `error` says why. The device still uploads it so the backend knows it was attempted. | `[]` |

There is no `partial`: if the device is interrupted (a new recording starts,
the unit reboots) it retries the whole file later; it never uploads half.

## 5. Subtitles (SRT / WebVTT)

Not sent: they are a straight rendering of `segments`, so the backend generates
them when needed —

```
<id+1>
HH:MM:SS,mmm --> HH:MM:SS,mmm      (start, end; "." instead of "," for WebVTT)
<text>
```

## 6. When it arrives

**On its own, as soon as it is ready, and whether or not the video is ever
uploaded.** It never waits for the officer's answer. On the phone it goes before
the video; on the bodycam it may arrive after it (see "Bodycam" below). The
flow on the phone is:

1. The recording closes.
2. The device transcribes its audio (a loading indicator on screen).
3. The transcript is uploaded **immediately** (`kind=transcript`, a few KB),
   regardless of the officer's decision about the video. If there is no
   connection it is queued and sent as soon as there is, ahead of any video.
4. Only then the officer is asked whether to upload the video. If yes, the
   `manifest` / `proxy` / `evidence` pieces follow. If not, the video stays on
   the device and is uploaded later — when the unit connects or the officer
   decides — and is stored as evidence then.

**Bodycam (requested by the user 2026-11-29; coded, not installed).** Units
without this change keep the previous flow: the four steps above, with the
question shown after 90 s at most even if the transcript is not ready.

1. When the recording stops and the officer has to be asked, the question is
   shown **at once**. It does not wait for the video to be joined or for the
   transcript, and there is no "Transcribing…" screen. The officer has 30 s; no
   answer counts as "No", and so does starting another recording while the
   question is open. Stops that do not ask still upload on their own.
2. Once the video is joined, the transcript is made in the background. It is
   queued for upload as soon as it is ready, **whatever the answer**.
3. If the answer is "Yes", the video pieces are queued once the incident is
   closed, without waiting for the transcript. "No" means the same as in step 4
   above.

**Bodycam, "No" (decided by the user 2026-11-29; installed and partly tested on
one unit: see CHANGELOG).** On units that have it, this replaces what this section says about "No"
and about not waiting for the answer. Only for stops that ask. Phone recordings
and stops that do not ask do not change. Incidents recorded before it have no
mark and keep the previous rules.

1. **Nothing is uploaded without a "Yes".** The unit saves a private "do not
   upload" mark **before closing the incident and before showing the
   question**. "No", no answer, another recording or a power cut leave it in
   place. Only "Yes" or `UPLOAD_RESUME` remove it. If it cannot be removed,
   nothing is uploaded.
2. If the mark cannot be saved, the unit does not start closing the incident. It
   keeps everything, uploads nothing and says so on screen. Recovery is manual.
3. The mark stops the manifest, proxy, video **and transcript**: when they are
   queued, when uploads resume and just before each request that sends data.
   The transcript is still made and encrypted, and nothing is deleted. If the
   transcript is ready before the answer, it waits.
4. "Yes" and `UPLOAD_RESUME` remove the mark **first**. Then they queue the
   transcript if it is ready, and the video once the incident is closed. A
   transcript that finishes later checks the mark after it is encrypted, so it
   cannot be left behind. Queuing it twice must not upload it twice.
5. "No" now means **not uploaded until someone resumes it**. Connecting the
   unit, restarting it or opening the app does not resume it.
6. This mark is separate from the one of `UPLOAD_CANCEL`, which still does not
   stop the transcript. In `UPLOAD_LIST` both are reported as cancelled, with no
   new fields. `UPLOAD_RESUME` removes both. It must only be sent when the
   officer asks for it, never automatically.
7. The mark only stops uploads from the unit. The copy of the transcript that
   the phone gets over Bluetooth (§7) does not change: the phone shows it and
   must not upload it.

Transcription on the bodycam is slow (one measurement: 219 s for 89.5 s of
audio), so the transcript often arrives after the video. When pending uploads
resume, transcripts that are ready still go first.

Since 2026-11-29 the backend uses a valid transcript (`complete` or `no_speech`)
instead of paying for Video Indexer. It waits up to `TRANSCRIPT_WAIT_SECONDS`
(900 by default) after receiving a recording. A `failed` transcript ends the wait,
so devices must upload it too.

The backend must therefore accept:

- a transcript **with no evidence yet**, possibly for a long time or forever.
  `transcript_of` / `source.sha256_plain` is the SHA-256 of the plaintext of a
  video it may not have; when that video arrives, its `sha256_plain` matches.
  `incident_id`, when present, groups them as well;
- a transcript arriving after its evidence (usual on the bodycam, see above);
- an incident that never gets a transcript (older app version, or `failed`
  on a device that could not even upload it).

## 7. Bodycam → phone (between the two apps, not for the backend)

The officer reads transcripts **on the phone**, including those of bodycam
recordings: the unit's 3 cm screen only shows the video upload question (and,
on units without the 2026-11-29 change of §6, the loading indicator). So the bodycam also hands its transcript to the paired
phone, over the existing Bluetooth line protocol (`Protocol.kt` in BodyCamServer):

| Direction | Line | Meaning |
|---|---|---|
| unit → phone, unsolicited | `TRANSCRIPT_READY:INC_000032` | A transcript has just been made. Sent only if a phone is connected; otherwise the phone catches up through `UPLOAD_LIST`. |
| phone → unit | `TRANSCRIPT:INC_000032` | Ask for it. |
| unit → phone | `TRANSCRIPT:INC_000032:{…}` | The **plaintext** JSON of §3, minified on one line (no `\n` inside). The phone cannot open FEVD — the `ks:` key never leaves the unit — so the protection on this hop is the Bluetooth encrypted channel (pairing v2), under the same policy as every other command. |
| unit → phone | `TRANSCRIPT_ERROR:INC_000032:<reason>` | No transcript for that incident (not made yet, failed, or unknown id). Carries the id on purpose: the phone may ask for several in a row on reconnect, and a bare `ERROR:` could not be told apart from the error of another command crossing it. |

`UPLOAD_LIST` entries gain one field, `"transcript": "none" | "working" | "ready" | "failed"`,
so a phone that reconnects knows what to fetch. It is additive: ignore it if
unknown.

The incident ids on these lines are the short `INC_xxx`, which repeats across
units. The periodic `STATUS` JSON carries `"unit_id":"BWC-896E"` so the phone
can key what it stores by `<unit_id>/<INC_xxx>` — the same `incident_id` as in
the transcript JSON — and skip re-fetching what it already has after a
reconnect, even when one phone goes through several units.

The phone keeps what it fetched **only for display**. It does **not** upload
bodycam transcripts: the unit uploads its own, as in §6, with its own
`incident_id` (`<unit>/<sequence>`).
