# Resumable evidence upload — client contract v1

**Audience:** Nexus backend. This is what the two Android clients already
implement and validate against a stub server, so that switching to the real
endpoint is a configuration change and nothing else.

**Apps:** `BodyCamServer` (bodycam unit) and `AeriaNexusPrototype` (phone). Both
speak the same protocol with the same code.

**Reference server:** `tools/tus_stub_server.py` in this repo — ~350 lines of
Python standard library, no dependencies. It is the executable version of this
document; if anything here is ambiguous, that file is the answer.

---

## 1. Why resumable

Today a closed incident is a single MP4 of up to ~2 GB, encrypted before it
leaves the device (`docs/CRYPTO-FORMAT.md`), and uploaded over mobile data. The
current endpoint takes the whole file in one `POST multipart/form-data`, so a
connection drop at 1.9 GB costs the full 1.9 GB again. Body-worn units lose
connectivity constantly; this is not an edge case.

The protocol below is **tus 1.0.0 — Core plus the Creation extension**, with one
small non-tus addition for integrity confirmation (§4). We chose tus because it
is a published spec with existing server implementations (tusd, and native
libraries for most frameworks), so **you do not have to implement it by hand** —
putting `tusd` in front of your existing ingestion with a `post-finish` hook is
a valid answer to this document, and probably the cheapest one.

We are **not** using the `tus-java-client` library on the device. Two reasons
worth knowing, because they shaped the wire behaviour in §3.

---

## 2. Vocabulary

| Term | Meaning |
|---|---|
| **Session** | One server-side upload in progress, addressed by its own URL |
| **Offset** | How many bytes of the file the server currently holds. The single source of truth for resumption — the client always asks, never assumes |
| **Fingerprint** | Client-side id of the *content*: `sha256` of the exact bytes being uploaded. Never sent as such; it is how the client remembers which session belongs to which file |

Every request carries `Tus-Resumable: 1.0.0`. Every response must echo it.

Every request carries `Authorization: Bearer <token>`. Today that token is a
stub constant — the officer login (AUTH-001) does not exist yet. The client
already sends the header, so wiring the real token later does not touch the
transport.

---

## 3. The four operations

### 3.1 Create — `POST /files/`

```
POST /files/ HTTP/1.1
Tus-Resumable: 1.0.0
Authorization: Bearer <token>
Upload-Length: 1073741824
Upload-Metadata: incident_id SU5DXzAwMDAwOQ==,filename ...,sha256_cipher ...
Content-Length: 0
```

`Upload-Metadata` is the tus format: comma-separated `key <base64(value)>`
pairs, values UTF-8. Keys we send are listed in §5.

**Expected response:**

```
HTTP/1.1 201 Created
Tus-Resumable: 1.0.0
Location: /files/b45f9df9176a4d709a17ba40523851ae
```

`Location` may be relative or absolute; the client resolves it against the base
URL. Its path is opaque to the client — any stable, unguessable id works.

**Same origin (2026-11-29).** The bearer token only goes to the origin of
`base_url`. The resolved URL must have the same scheme, host (case-insensitive)
and effective port (443 for `https`, 80 for `http` when not given), and no user
or password in it.

- It applies to the `Location` of the `POST`, to a stored session URL, and to
  every request of the session (`HEAD`, `PATCH` or its `POST` override, and
  `GET /status`). The client does not follow redirects.
- On a mismatch the client sends **neither the token nor any data** to that URL.
  A stored session of an **unfinished** upload with another origin is dropped
  and a new one is created at `base_url`. If a new `Location` has another origin, that attempt fails: the
  URL is not stored, nothing is marked as delivered, the token is not dropped,
  and the upload is retried later.
- If the piece is **already delivered** and its stored session URL has another
  origin, the client does not ask for `/status`, does not upload the piece
  again, and keeps both the local file and its upload record. Cost: after a
  change of domain, those files stay on the device without a receipt.
- A refused `/status` is not a missing answer: it never counts as delivered.
- The server must return a `Location` on the public origin the client uses.
  Nexus returns a relative one (`/files/<id>`), which always complies.

### 3.2 Ask — `HEAD <session>`

Sent **before every chunk**, not only after failures. After an aborted request
the server may hold part of a chunk the client never got acknowledged, so the
client's own count is not trustworthy.

```
HTTP/1.1 200 OK
Tus-Resumable: 1.0.0
Upload-Offset: 25165824
Upload-Length: 1073741824
```

`404` (or `410`) means the session no longer exists — expired, garbage
collected, server rebuilt. The client treats this as a normal outcome: it
forgets the stored URL and creates a new session. **Please return 404 rather
than a 500** when you drop old sessions.

### 3.3 Send — `PATCH <session>`

```
PATCH /files/b45f9df9... HTTP/1.1
Tus-Resumable: 1.0.0
Authorization: Bearer <token>
Upload-Offset: 25165824
Content-Type: application/offset+octet-stream
Content-Length: 8388608
```

```
HTTP/1.1 204 No Content
Tus-Resumable: 1.0.0
Upload-Offset: 33554432
```

Default chunk is **8 MiB**; it is configurable per device and you should not
depend on it. The last chunk is short. Each `204` is a resumption point that
survives a reboot of the unit and a reinstall of the app.

Two client behaviours that differ from the stock Java tus client, both
deliberate:

- **Every PATCH carries a real `Content-Length`.** `tus-java-client` uses
  `setChunkedStreamingMode(0)`, which sends `Transfer-Encoding: chunked` with no
  length and triggers `Expect: 100-continue`. That combination is what corporate
  proxies and WAFs break on. We know the chunk size in advance, so we declare
  it. **Your endpoint must accept a plain, length-delimited body.**
- **`X-HTTP-Method-Override: PATCH` on a `POST`** is used as a fallback where
  `PATCH` is unavailable or filtered. Accepting it is cheap; the stub does.

`409 Conflict` with an `Upload-Offset` header is the correct answer when the
client's offset does not match yours. The client re-reads the offset and
repositions instead of retrying blindly.

### 3.4 Confirm — `GET <session>/status`

**This is our addition, not part of tus.** See §4.

```json
{
  "id": "b45f9df9176a4d709a17ba40523851ae",
  "offset": 1073741824,
  "length": 1073741824,
  "complete": true,
  "verified": true,
  "sha256_received": "93aafe4b0f65…",
  "metadata": { "incident_id": "INC_000009", "…": "…" }
}
```

If you do not implement it, return `404` — the client logs that the server does
not verify and still marks the upload as delivered. Nothing breaks. But read §4
before deciding not to.

---

## 4. Integrity: why `verified` matters

The uploaded file is **AES-256-GCM encrypted evidence** (`.fev`,
`docs/CRYPTO-FORMAT.md`). You cannot inspect it, transcode it, or validate that
it is a playable video — by design, and without the private key you never will.

So the hash is the *only* thing the server can check, and it is exactly what
chain of custody needs: the client declares `sha256_cipher` in `Upload-Metadata`
at create time, you compute SHA-256 over the assembled bytes at finish time, and
`verified` says whether they match.

- `true` — stored bytes are byte-for-byte what left the device.
- `false` — **integrity incident, not a network failure.** The client keeps the
  local copy, writes it to the incident's receipt, and raises it in the log.
- `null` / endpoint absent — server does not verify; upload still counts as
  delivered.

This is also the gate for local retention (EVD-007): the unit cannot safely
delete its only copy of an incident until the server has confirmed the hash.

Note we do **not** use the tus `checksum` extension. Its Java client does not
implement it despite what the README suggests (verified against the 0.5.1
source: `Upload-Checksum` is never sent), and per-chunk checksums are not what
we need anyway — we need one hash over the finished file.

---

## 5. Metadata keys

Sent on create, same for both apps.

| Key | Example | Notes |
|---|---|---|
| `kind` | `evidence` \| `manifest` \| `proxy` \| `transcript` | Up to four uploads per incident, see §6 |
| `transcript_of` | 64 hex | `kind=transcript` only: `sha256_plain` of the transcribed original |
| `transcript_language` | `es` | `kind=transcript` only: ISO 639-1, empty if none detected |
| `transcript_status` | `complete` \| `no_speech` \| `failed` | `kind=transcript` only. Format: `docs/TRANSCRIPT-FORMAT.md` |
| `proxy_of` | 64 hex | `kind=proxy` only: `sha256_plain` of the original |
| `proxy_short_side` / `proxy_fps` | `720` / `15` | `kind=proxy` only |
| `incident_id` | `BWC-896E/INC_000009` | Bodycam: `<unit>/<sequence>` since 2026-09-28. The sequence is monotonic **per unit** and gaps are meaningful. The unit prefix is required because the bodycam uploads with the token of the agent's phone, so the session device is the phone: without it, `INC_000009` from two units used by the same agent would be grouped into one incident. Phone: a UUID |
| `unit_id` | `BWC-896E` | Bodycam only: the unit that recorded, whoever's token it uploads with |
| `filename` | `36975_20260826_1731.mp4.fev` | Officer badge, date, time |
| `sha256_cipher` | 64 hex | Of the uploaded bytes — what §4 verifies |
| `sha256_plain` | 64 hex | Of the original MP4, for chain of custody. Empty for manifests |
| `encrypted` | `true` | `false` means encryption failed on the device and the file is plaintext MP4 — worth flagging on your side |
| `crypto_format` | `FEVD1` \| `none` | |
| `officer_code` | `36975` | Badge. Stub identity today (no officer login yet) |
| `officer_name` | `John Smith` | Stub identity today |
| `officer_user_id` | `cmendez.aeriaone.com` | Bodycam only, since 2026-10-09: the AeriaOne principal of the officer who **recorded**, as signed in the pairing binding. It may differ from the officer of the uploading session — pending incidents go out with the token of the next officer who pairs the unit — so attribute by this key, not by the session (`iam-session.md` §9.4). Omitted when the incident was recorded with no officer bound |
| `device_id` | Android id | |
| `device_model` | | |
| `uploaded_at` | `2026-08-26T17:31:04Z` | |
| `latitude` / `longitude` | | Omitted when unknown, never sent as `0.0` |

Keep the header limit in mind: this is ~600 bytes, well under the usual 8 KB.

### 5.1 When the backend rejects the credential (since 2026-10-09)

A `401`/`403` on `POST`, `HEAD` or `PATCH` is read as "credential rejected", and
the reason is taken from the `X-Error-Code` header or, failing that, from `code`
in the JSON body (`iam-session.md` §5.7). `HEAD` has no body, hence the header.
With neither, the reason is `unauthorized`.

The unit keeps the evidence, writes the reason as `"rejected"` in the incident's
`upload.json`, and tells the paired phone, which is where the officer reads it:

| Direction | Line | Meaning |
|---|---|---|
| unit → phone, unsolicited | `UPLOAD_REJECTED:INC_000032:profile_suspended` | The upload of that incident has just been rejected for that reason. Sent only if a phone is connected. |
| unit → phone | `UPLOAD_LIST` entries gain `"rejected": "<reason>"` | Reason of the **last** attempt, `""` if it was not a rejection. Additive: ignore it if unknown. |

A rejection stops that upload at once, with no retries; the tus session is kept.
If the manifest or the proxy is rejected, the video is not attempted. The unit
drops the lent token when the backend names a reason other than
`insufficient_scope`, and then uploads nothing until the phone lends a new one;
meanwhile every undelivered incident shows that reason in `UPLOAD_LIST`.

The lent token survives a Bluetooth drop: it lives until it expires, the phone
sends `TOKEN_CLEAR`, the backend rejects it, or a different phone authenticates.

### 5.4 Upload progress: unit → phone (since 2026-12-02)

The officer asked to see, on the phone, which incident is uploading, how far it
is, and whether something went wrong. The unit's own screen shows one line for
the current upload. The full list stays on the phone.

| Direction | Line | Meaning |
|---|---|---|
| unit → phone, unsolicited | `UPLOAD_PROGRESS:INC_000032:45:uploading` | How the upload of that incident is going. Sent on every change of state, and every 5 points while uploading. Only if a phone is connected. |
| unit → phone, unsolicited | `UPLOAD_PROGRESS:INC_000032:45:retrying:network` | Same line, with a reason as the 5th field when there is one. |
| unit → phone, in `UPLOADS:[…]` | `"upload_state":"uploading","progress":45,"upload_error":""` | Three new fields in every `UPLOAD_LIST` entry. They give the same state for the incident being uploaded, or the last result since the app started. Otherwise they are `""`, `0` and `""`. Additive: ignore them if unknown. |

- `progress` is 0 to 100. It counts the **evidence video** (`kind=evidence`), which
  is almost all the weight. The manifest (and a proxy, if any) go first, at 0 %.
- States:

  | State | Meaning |
  |---|---|
  | `closing` | Since 2026-12-02. The incident is being closed on the unit (join, encrypt, manifest): nothing to upload yet. Always `0`. Followed by `uploading`, or by `failed` with `close_failed`. If the unit powers off while closing, it sends `closing` again on the next start; until then the phone keeps showing the last line, and `UPLOAD_LIST` on the next connection says where it is. |
  | `uploading` | The upload is running. |
  | `retrying` | An attempt failed and the unit is waiting before the next one. |
  | `paused` | The unit is giving the network to something else. |
  | `waiting_charge` | Since 2026-12-02. Battery below 25 % and not charging: the upload waits between chunks until the unit is plugged in or back at 30 %. Reason `low_battery`. The officer should charge the unit. |
  | `delivered` | The upload has finished. |
  | `cancelled` | The officer cancelled it (§5.3). |
  | `rejected` | The backend refused it, as in §5.2. `UPLOAD_REJECTED` is still sent. |
  | `failed` | The unit gave up for now. The video stays on the unit and goes out again on the next app start, token or boot. |

- A `paused` or `waiting_charge` upload resumes by itself, with no command. `upload_error` in `UPLOADS` is always the same value as the 5th field of the last `UPLOAD_PROGRESS` line for that incident, or `""` when that line had none.
- Reasons are lowercase `[a-z0-9_]`, 40 characters at most, and never contain `:`:

  | Reason | Meaning |
  |---|---|
  | `network` | Connection or timeout problem. |
  | `server_error` | The server answered `5xx`. |
  | `error` | Any other error. |
  | `retries_exhausted` | Only with `failed`. |
  | `integrity_failed` | Only with `failed`. |
  | `close_failed` | Only with `failed`, since 2026-12-02. The incident could not be closed on the unit (join or manifest failed, or the close was cut too many times). It stays on the unit for manual review and is not uploaded. |
  | `low_battery` | Only with `waiting_charge`, since 2026-12-02. |
  | `sos`, `ptt`, `live` | Only with `paused`: SOS video, push-to-talk on air, or the supervision live view. |
  | §5.2 codes | Only with `rejected`. |

  A phone must accept reasons it does not know.
- **SOS, PTT and the live view are never blocked by an upload.** They go through
  Agora on the same uplink, so the upload **pauses between chunks** while any of
  them is on, and resumes alone afterwards. Nothing is cancelled and nothing is
  lost: the tus session keeps what was sent. Recording a new incident does not
  pause anything, because it is local.
- The state lives in memory. After an app restart the phone only sees `""`
  until the next attempt. `pending` (§5.3) still says what is left to deliver.

---

## 6. The uploads of an incident

1. **`manifest.json`** (`kind=manifest`, a few KB) — segment timeline, pre-roll
   window, trigger offset, officer identity, both hashes, and the crypto block.
   It goes first on purpose: it is small, it arrives immediately, and it tells
   you what is coming and what hash to expect. Its `proxy` block describes the
   proxy below.
2. **The proxy** (`kind=proxy`, 720p short side, 15 fps, officer label burned in) —
   a lightweight copy for LLM processing. Not evidence; the unit deletes it once
   delivered. Linked to the original by `proxy_of`. Missing if it could not be
   made. Full contract: `docs/BACKEND-PROXY-AND-SOS.md` in the Nexus repo.
3. **The evidence file** (`kind=evidence`) — the `.fev`, or the plaintext MP4 if
   encryption failed. Since 2026-09-11 it is **not re-encoded**: no officer
   label, exactly what the camera wrote.

All are tied together by `incident_id`. An incident with a manifest and no
evidence is an upload still in flight — expected, not an error.

**The transcript** (`kind=transcript`, since 2026-10-02, both apps) is outside
that order. Each device transcribes the audio of its own recordings with Whisper
when they close, and uploads the FEVD-encrypted JSON **as soon as it is ready,
also when the officer declines to upload the video**. On the phone it goes
before the video. On the bodycam transcription is slow and often finishes after
the video has gone. It is linked to its recording by `transcript_of`, never by
order of arrival. **Since 2026-11-29 (installed and partly tested
on one unit: see CHANGELOG; units without it keep the previous rules):** when the
officer is asked, nothing of the incident (not even the transcript) is uploaded
without a "Yes" or `UPLOAD_RESUME`. Full contract: `docs/TRANSCRIPT-FORMAT.md` (§6).

---

## 7. Running the stub

```bash
python tools/tus_stub_server.py --dir ./uploads --port 1080

# reproduce a mid-upload connection drop, once per upload, to see the client resume:
python tools/tus_stub_server.py --fail-at 12582912
```

Point a device at it with `FalconOne/upload.conf` on the unit:

```
base_url=http://192.168.1.40:1080/files/
token=stub-token
```

`GET /files` lists everything received with its offset and verification result.

---

## 8. What we need from you

1. **Confirm the four operations above** — or tell us where yours differ. The
   transport layer is one class in each app; the queueing, resumption and
   verification logic sitting on top of it does not change either way.
2. **The real base URL**, and whether it is `tusd` in front of the existing
   ingestion or a native implementation. If `tusd`: the `post-finish` hook is
   where the manifest and the evidence get handed to the existing pipeline.
3. **Session lifetime.** How long an interrupted upload can be resumed. The
   client currently gives up on a stored session after 7 days.
4. **Whether you will implement `GET /status`** (§4). If not, we lose
   server-side integrity confirmation, and with it the precondition for deleting
   the local copy on the unit.
5. **Auth.** What the `Authorization` token should be once officer login exists,
   and whether it is per-device or per-officer.

Independently of this document, and going to cyber security rather than to
backend: we still need **the real Nexus public key** (RSA-2048 SPKI, DER or PEM,
plus a `kid`), generated on your infrastructure so the private key never leaves
it. Until it arrives, evidence is encrypted for a development key whose `kid`
starts with `dev-`, and anything encrypted for a `dev-` key is test material by
definition.
