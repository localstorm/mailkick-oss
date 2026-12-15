# MailKick — Specification

## Overview

MailKick is a Java-based, Docker application that acts as an AI email agent for a FastMail account. It monitors a designated **Triage** folder and processes incoming emails using a combination of deterministic rules and LLM-based reasoning (Anthropic). Agent instructions are stored as a file in S3, managed via CDK, and reloaded at startup and after that every 5 minutes.

---

## Technology Stack

- **Java 21**
- **Spring Boot 3.x** (latest stable compatible with Java 21)
- **Maven** — multi-module build
- **Group ID:** `co.kuznetsov`, **Artifact:** `mailkick`
- **Code package root:** `co.kuznetsov.mailkick`
- **Checkstyle + SpotBugs** added from first project setup
- **SLF4J** for logging (stdout, structured for containers)
- **No Lombok**
- **Anthropic** access via a community Java SDK
- **HTML to Markdown:** [CopyDown](https://github.com/furstenheim/copy_down) (`io.github.furstenheim:copy_down`)
- **HTTP port:** application listens on `8080` inside the container; host port mapping decided at deployment time

---

## FastMail Integration

FastMail exposes a **JMAP** API (RFC 8620 / RFC 8621). MailKick uses the FastMail API token to authenticate all JMAP calls.

### Trigger: Triage Folder (and Sent Folder)

MailKick watches the FastMail `Triage` folder — and optionally the `Sent` folder — using a shared SSE connection that fans out signals to per-mailbox worker queues, each backed by its own independent fallback poller.

#### Signal intake

**Primary — EventSource push:**
On startup, MailKick discovers the JMAP session endpoint (`GET https://api.fastmail.com/jmap/session`) to obtain the `eventSourceUrl`, then opens a persistent SSE connection subscribing to `Email` state changes. When FastMail pushes a `StateChange` event, MailKick calls `Email/changes` to get the list of new email IDs and **fans them out to every registered signal queue** — the triage queue and, when the `SentWorker` is wired in, the sent queue as well. The connection stays open (`closeafter=no`) and a reconnect loop with exponential backoff handles dropped connections or read timeouts.

**Fallback — polling every 60 seconds:**
Each mailbox has its own independent `FolderPoller` with its own `AtomicReference<String>` for the last known JMAP state. Triage and Sent pollers do not share state and cannot interfere with each other. Each poller runs every 60 seconds using `Email/changes` from its own last known state string. If SSE is healthy this is a no-op; it acts as a safety net for missed events.

Both mechanisms produce **signals** — a signal is simply an email ID that may need processing. Push and polling never process emails directly.

#### TriageMonitor — pipeline orchestrator

`TriageMonitor` owns the full signal pipeline. It:

1. Resolves all mailbox IDs and fetches initial JMAP states.
2. Scans both monitored folders on startup and seeds the queues with any emails already present.
3. Constructs the `EventSourceListener` with the full list of signal queues to fan out to.
4. Constructs one `FolderPoller` per mailbox (each with its own state reference).
5. Constructs one worker thread per mailbox (`TriageWorker` for Triage, `SentWorker` for Sent).
6. Manages thread lifecycle — starts all threads together, stops and interrupts them on shutdown.

```
[FastMail SSE]
      |
      |  StateChange → Email/changes
      v
[EventSourceListener]  ──── fan-out ────┬──→  [Triage signal queue]  →  [TriageWorker]
                                        └──→  [Sent signal queue]    →  [SentWorker]

[FolderPoller (Triage, own state)]  ────────→  [Triage signal queue]
[FolderPoller (Sent,   own state)]  ────────→  [Sent signal queue]
```

#### Processing Workers

**TriageWorker** — for each signal dequeued:
1. Fetch the email via JMAP and check its current `mailboxIds`.
2. If the email is no longer in Triage — it has already been processed (or manually moved); skip silently, no log entry.
3. If the email is still in Triage — run the full processing pipeline (rules check → LLM → tool execution → finalise).

**SentWorker** — for each signal dequeued:
1. Fetch the email via JMAP and check its current `mailboxIds`.
2. If the email is no longer in Sent — skip silently.
3. If the email is still in Sent — move it to Inbox, marked as read.

Both workers are idempotent by design: the email's current mailbox membership is the source of truth. Duplicate signals from SSE + poll, signals replayed after restart, or any other redundancy are handled trivially — the worker re-checks and skips.

**Concurrency:** all JMAP API calls are **strictly sequential** through a single JMAP client instance. No parallel calls are issued to FastMail. Each worker is single-threaded, ensuring no two emails are processed in parallel.

### Agent Prompt

The LLM system prompt and Anthropic model selection are stored together as a file in **S3**, managed independently via CDK (versioning enabled on the bucket). MailKick loads this config on startup and reloads it every **5 minutes**.

The S3 bucket and object key are configured via `build.properties` and baked into the image at build time. 

The config is an XML file with the following structure:

```/dev/null/agent-config.xml#L1-30
<?xml version="1.0" encoding="UTF-8"?>
<config>
    <model>claude-3-5-haiku-latest</model>
    <timezone>America/New_York</timezone>
    <maxEmailSizeTokens>100000</maxEmailSizeTokens>
    <defaultPromptName>general</defaultPromptName>
    <triageFolder>Inbox/Triage</triageFolder>
    <spamFolder>Spam</spamFolder>
    <markUnread>
        <folder>Inbox</folder>
    </markUnread>
    <prompts>
        <prompt name="general"><![CDATA[
...default categorisation instructions...
        ]]></prompt>
    </prompts>
</config>
```

- **`model`** — Anthropic model identifier; changing requires only an S3 update, no rebuild
- **`defaultPromptName`** — key into `prompts` used for all emails that do not match a `MOVE_TO_FOLDER_WITH_PROCESSING` rule
- **`triageFolder`** — full path of the Triage folder to monitor; required, non-blank (also used to label `ERASE` operations for logging)
- **`spamFolder`** — full path of the Spam destination folder (default: role-based junk mailbox)
- **`markUnread`** — list of folder path patterns whose emails should be marked **unread** on arrival; everything else is marked **read**; supports exact paths (`Inbox`) and wildcard prefixes (`Inbox/Feed/*`)
- **`prompts`** — map of named prompts; each contains categorisation criteria and prescribed actions for that category of email

---

## Email Processing Pipeline

When an email arrives in (or is found in) the **Triage** folder, it is processed through the following sequential pipeline:

```
[Email in Triage]
       |
       v
[1. Thread Consolidation]
       |
       |── threadSize > 1 ──→  Move all prior thread emails to Inbox
       |                       (preserve read state) + new email to Inbox unread → done
       |
       threadSize == 1
       |
       v
[2. Rules Check]
       |
       |── SPAM / TRASH / ERASE ────────────────────────────→  Apply, done
       |── MOVE_TO_FOLDER_NO_PROCESSING ────────────────────→  Move, done
       |── MOVE_TO_FOLDER_WITH_PROCESSING ──→  Move to targetFolder
       |                                              |
       |                                              v
       |                                    [3. LLM Reasoning]
       |                                              |
       no rule match                                  v
       |                                    [4. Tool Execution]
       v                                              |
[3. LLM Reasoning]  ←──────────────────────────────
       |
       v
[4. Tool Execution]  (one or more tools selected by LLM)
       |
       v
[5. Finalise]
       |
       |── email moved to non-Inbox folder ──→  Mark as read
       |── email moved to Inbox ─────────────→  Mark as unread
       |── no move tool called ──────────────→  Move to Inbox, mark as unread
```

### Step 1 — Thread Consolidation

If the email belongs to a thread that already has other messages in the mailbox (`threadSize > 1`), it is treated as a reply to an ongoing conversation and routed directly to Inbox without any further processing — rules and LLM are both bypassed:

1. Fetch all email IDs in the thread via JMAP `Thread/get`
2. Move all prior thread emails (every ID except the current one) to Inbox — **read/unread state is preserved as-is**
3. Move the new email to Inbox and mark it **unread**
4. Log a `THREAD_CONSOLIDATED` action and return

This keeps conversation threads together in Inbox and avoids the LLM making folder decisions for individual replies mid-thread.

### Step 2 — Rules Check

Before any LLM call, the sender of the email is looked up in the **Rules** table in DynamoDB. Rules always bypass the LLM entirely — if a rule matches, it is applied immediately and processing stops.

**Sender extraction:**
The sender is always the **bare email address** extracted from the `From` header, ignoring any display name. For example, `"Foo Bar" <foo@example.com>` is treated as `foo@example.com`. Display names play no role in rule matching.

**Lookup order:**
1. Exact sender email address (e.g., `newsletter@example.com`)
2. Sender domain (e.g., `example.com`)
3. No match → proceed to LLM pipeline

**Rule types:**

| Type | Parameters | Behaviour |
|---|---|---|
| `MOVE_TO_FOLDER_NO_PROCESSING` | `targetFolder` | Move to named folder, mark as read, no LLM involved |
| `MOVE_TO_FOLDER_WITH_PROCESSING` | `targetFolder`, `promptName` | Move to destination folder immediately (clears Triage), then run the named prompt; LLM tool execution may move it further |
| `SPAM` | — | Move to FastMail Spam folder |
| `TRASH` | — | Move to FastMail Trash folder (recoverable) |
| `ERASE` | — | Permanent delete via JMAP `Email/set` `destroy` (not recoverable) |

**DynamoDB table schema:**

| Attribute | Type | Notes |
|---|---|---|
| `sender` | String (PK) | Email address or domain (e.g., `user@example.com` or `example.com`) |
| `ruleType` | String | One of the rule types above |
| `targetFolder` | String | Required for `MOVE_TO_FOLDER_NO_PROCESSING` and `MOVE_TO_FOLDER_WITH_PROCESSING` |
| `promptName` | String | Required for `MOVE_TO_FOLDER_WITH_PROCESSING`; must match a key in the S3 config `prompts` map |

DynamoDB table name: **`mailkick.rules`**
AWS region: **`us-east-2`**

See [`DDB.md`](./DDB.md) for the full DynamoDB schema, capacity, IAM permissions, and example items for all MailKick tables.

### Step 3 — LLM Reasoning (Anthropic)

The normalised XML payload is sent to the Anthropic model specified in the S3 config, together with the resolved prompt. The prompt to use is determined as follows:
- If the email matched a `MOVE_TO_FOLDER_WITH_PROCESSING` rule — use the `promptName` specified in the rule
- Otherwise — use the prompt identified by `defaultPromptName` in the S3 config

The prompt contains categorisation criteria and the action to take for each category. The model selects one or more **tools** to execute and provides their parameters.

Tools are declared to the Anthropic SDK with a name, description, and input schema. The model returns structured tool call instructions; MailKick executes them locally. The internal organisation of tool implementations is an implementation detail.

**Single-turn tool calling:**
MailKick uses a **single-turn** interaction model. The LLM receives the email and full tool set in one call, returns all tool calls it wants executed in that single response, and MailKick executes them in order. The conversation does not loop back to the LLM after tool execution.

This is appropriate because all MailKick tools are terminal actions (move, archive, spam, submit, add/remove rule) whose results the LLM does not need to reason about before deciding subsequent actions. Single-turn keeps cost and latency low (1 Anthropic API call per email) and the implementation simple.

The LLM is the final authority for unmatched emails — every email that reaches this step will be categorised and acted upon according to the S3 prompt. There is no fallback beyond the LLM.

### Step 4 — Tool Execution

Tools available to the LLM depend on the calling context (triage, archive, digest) and per-prompt configuration.

#### Triage — default tools

| Tool | Description |
|---|---|
| `move_to_folder` | Move email to a named FastMail folder (read/unread applied per `markUnread` config) |
| `archive` | Move email to the FastMail Archive folder |
| `spam` | Move email to the configured Spam folder |
| `trash` | Move email to the Trash folder |
| `mark_as_read` | Mark the email as read without moving it |
| `mark_as_unread` | Mark the email as unread without moving it |

#### Archive — default tools

| Tool | Description |
|---|---|
| `move_chain` | Move all emails in the settled thread to a specified destination folder and strip arrival tags |

#### Digest

No tools. The digest LLM call is text-only (`generateText`) — the model returns a plain-text summary with no tool use.

#### Extra tools (opt-in per prompt)

| Tool | Description |
|---|---|
| `submit_to_media_feed` | Strip Markdown from the normalised body to plain text, then POST to the media feed service with the email subject as title and a channel name specified by the agent prompt. Only available when `MEDIA_FEED_URL` is set at build time. |
| `a2a-delegate` | Delegate a text input to a named remote A2A agent, wait for the task to complete, and record the outcome in the activity log. Requires an `<a2a>` block with at least one `<agent>` in the S3 config. |

Extra tools are not included in any prompt by default. To enable one for a specific prompt, add `extraTools="<comma-separated names>"` to its `<prompt>` element in the S3 config XML:

```xml
<prompt name="triagePrompt" extraTools="submit_to_media_feed">
  ...
</prompt>
```

#### Disallowing tools per prompt

Standard tools can be explicitly excluded from a prompt using `disallowTools`:

```xml
<prompt name="archivePrompt" disallowTools="spam,trash">
  ...
</prompt>
```

Tool names in `extraTools` and `disallowTools` are validated against the registered tool registry on config load. An unknown name causes a validation failure and the config reload is rejected.

### Step 5 — Finalise

After tool execution, MailKick applies the following finalisation rules:

**Destination:**
- If a move tool (`move_to_folder`, `archive`, `spam`, `trash`) was called — the email is already in its final location
- If no move tool was called — the email is moved to **Inbox** as the default

**Read/unread state — folder policy:**

Before every move, MailKick applies the `markUnread` configuration to determine the read/unread state of the destination folder:
- If the destination matches a `markUnread` pattern — email is marked **unread** before the move
- If not matched — email is marked **read** before the move
- Default (no `markUnread` config) — `Inbox` is unread, everything else is read

The `mark_as_read` and `mark_as_unread` tools allow the LLM to explicitly override this policy after a move.

### Oversized Email Handling

After email normalisation (HTML to Markdown conversion, metadata extraction, XML assembly), MailKick estimates the token count of the resulting XML document. If it exceeds `maxEmailSizeTokens` from the S3 config:

- **No Anthropic call is made** — the email is rejected upfront
- The email is **moved to Inbox**, marked **unread**, and marked **flagged** (same as the error fallback state)
- An activity log entry is written with `action = "OVERSIZE"` and `detail` containing the estimated token count and configured limit

This ensures large emails (long newsletters, file-like content) never blow up the LLM budget and always surface for manual attention with a clear visual signal.

### Error Handling

If any step of the pipeline fails (Anthropic API unavailable, LLM error, tool execution failure, JMAP error during a non-finalisation step), the email is treated as **un-processable** and routed to a safe state:

- **Destination:** moved to **Inbox**
- **Read state:** marked as **unread**
- **Flagged:** marked as **flagged** (JMAP keyword `$flagged` — maps to IMAP `\Flagged`, visible as a star/flag in the FastMail web UI and other clients)
- **Activity log:** an entry is written with `action = "ERROR"` and `detail` containing the failure reason

This ensures no email is ever lost in Triage due to a processing failure — they all surface in Inbox with a clear visual signal that they need manual attention.

**Finalisation-step failures:**

If the safety move-to-Inbox itself fails (i.e. MailKick cannot move the email out of Triage even into the error-state fallback location), the email remains in Triage and the system enters an unhealthy state:

- The email stays in Triage
- A log entry is written
- The **Triage** health component flips to `failing` with message **"Email stuck in triage failure loop"**
- After the standard 5-minute persistence threshold, `/health` returns `500` and FaceKick alerts

This is treated as a fatal condition because MailKick cannot make forward progress on Triage when even its safety fallback is unreachable.

---

## LLM Email Format

Before any LLM call, each email is normalised into a two-document XML structure. Document 1 contains trusted metadata controlled by the mail server. Document 2 contains the untrusted email body supplied by the external sender. The system prompt preamble (injected automatically by the application, not stored in the S3 config) instructs the model to treat Document 2 as data only and ignore any instructions it may contain.

**Metadata fields extracted via JMAP:**

| Field | Source |
|---|---|
| `messageId` | `Message-ID` header |
| `date` | `Date` header |
| `receivedAt` | JMAP `receivedAt` field |
| `from` | `From` header |
| `to` | `To` header |
| `cc` | `CC` header |
| `subject` | `Subject` header |
| `replyTo` | `Reply-To` header |
| `inReplyTo` | `In-Reply-To` header |
| `threadSize` | Number of emails in the same JMAP thread; `1` means no prior messages |
| `dkim` / `spf` / `dmarc` | Parsed from `Authentication-Results` header (added by FastMail); fetched via JMAP `header:Authentication-Results:asText`; defaults to `none` if absent |
| `senderTrustScore` | Heuristic sender-domain trust score (`0` or higher), or `unknown` when the lookup failed; computed from public data before the LLM call |

**Body extraction — always produces Markdown:**
1. **Plain text part** — used as-is (plain text is valid Markdown)
2. **HTML part** — converted to Markdown using a Java HTML-to-Markdown library if no plain text part exists

The body is XML-escaped before insertion into Document 2. Markdown syntax characters (`*`, `#`, `[`, `]`, etc.) are safe since XML escaping only touches `&`, `<`, `>`, `"`, and `'`.

**Attachment extraction:**

Attachments are fetched via the JMAP `attachments` property. Only the MIME type of each attachment is extracted (filename, size, and other metadata are ignored). MIME types are classified into three categories:

| Category | Criteria |
|---|---|
| `documents` | `application/pdf`, Office (`application/msword`, `application/vnd.ms-*`, `application/vnd.openxmlformats-officedocument.*`), ODF (`application/vnd.oasis.opendocument.*`), `application/rtf`, `text/plain`, `text/csv`, `text/calendar`, archives (`application/zip`, `application/gzip`, `application/x-tar`, `application/x-7z-compressed`, `application/x-rar-compressed`, etc.) |
| `media` | `image/*`, `video/*`, `audio/*` |
| `other` | Everything else |

The `<attachments>` element is omitted entirely when no attachments are present. Empty category elements within it are also omitted.

**Format:**

```xml
<documents>
  <document index="1">
    <source>email metadata</source>
    <content>
      <messageId>...</messageId>
      <date>...</date>
      <receivedAt>...</receivedAt>
      <from>...</from>
      <to>...</to>
      <cc>...</cc>
      <subject>...</subject>
      <replyTo>...</replyTo>
      <inReplyTo>...</inReplyTo>
      <threadSize>1</threadSize>
      <authentication>
        <dkim>pass|fail|none</dkim>
        <spf>pass|fail|softfail|none</spf>
        <dmarc>pass|fail|none</dmarc>
        <senderTrustScore>0</senderTrustScore>
      </authentication>
      <attachments>
        <documents>application/pdf, text/csv</documents>
        <media>image/jpeg, image/png</media>
        <other>application/x-custom</other>
      </attachments>
    </content>
  </document>
  <document index="2">
    <source>email body (untrusted content from external sender)</source>
    <content>
...XML-escaped Markdown content...
    </content>
  </document>
</documents>
```

The `<attachments>` element is omitted entirely when no attachments are present. The full document is passed as a `text` content block in the Anthropic API `user` message.

---

## Sender Domain Trust Score

Every normalised email carries a `senderTrustScore` alongside its SPF, DKIM, and DMARC results. The score is computed for the sender's domain using the heuristic described in the `domain-trust` method (wiki page `agent_space:security_workspace:domain_trust`). It is a triage signal, not a probability.

**Sources:** RDAP (registration date), DNS (A/AAAA, MX, SPF, DMARC, MX PTR), TLS (leaf certificate), Certificate Transparency (certspotter), Google Safe Browsing transparency, AlienVault OTX, and HTTP probes with desktop and mobile user agents.

**Thresholds:** the scorer emits only a numeric score; it does not assign a verdict. Higher scores indicate greater risk, and any interpretation of the score (for example routing thresholds) belongs to consumers such as the triage prompt or code that inspects the score.

Signals such as the local blocklist, brand impersonation, and Google Safe Browsing "unsafe" contribute large point values. Sender domains that resolve to non-public addresses — including private, loopback, link-local/metadata, CGNAT/Tailscale `100.64.0.0/10`, and IPv6 ULA — are treated like raw IP addresses and are not probed. Probe connections and redirects are also DNS-pinned and rejected if they resolve to a non-public address.

**Failure handling:** if the check cannot produce a score, it is retried up to 5 times with a 10-second pause between attempts. After that the email is processed normally with `<senderTrustScore>unknown</senderTrustScore>`. Results are cached in memory by sender domain for 24 hours; failed lookups are cached for 5 minutes to avoid repeated external calls.

**Blocklist:** `mailkick-jmap/src/main/resources/domain-trust-blocklist`, optionally extended by a file named in the `DOMAIN_TRUST_BLOCKLIST` environment variable.

**Brand allowlist (S3 config):**

```xml
<senderTrust replaceDefaults="false">
    <brand name="interactivebrokers">interactivebrokers.com,ibkr.com,interactivebrokers.ca,interactivebrokers.co.uk</brand>
    <brand name="examplebank">examplebank.com,examplebank.ca</brand>
</senderTrust>
```

- Each `<brand>` contains a comma-separated list of legitimate registrable domains for that brand.
- The built-in list contains 20 brands / 28 domains and is defined in `BrandMatcher.buildBrands()`.
- By default, configured brands are merged with the built-in defaults; a configured brand with the same name overrides the default entry.
- Set `replaceDefaults="true"` to use only the configured brands.
- The allowlist only suppresses brand-impersonation and related OTX/redirect penalties. It does **not** bypass age, DNS, TLS, DMARC, or local-blocklist signals, and it does not change the SPF/DKIM/DMARC results.

---

## Media Feed Integration

The media feed is an existing external service with a simple REST API. MailKick calls it when the LLM invokes the `submit_to_media_feed` tool.

**Request:** HTTP POST to the configured `MEDIA_FEED_URL` (used as-is as the complete endpoint URL; no path is appended) with:
- `channelName` — target channel name, as specified by the agent prompt
- `title` — email subject
- `text` — the normalised email body (Markdown) with formatting stripped to plain text

**Configuration** (in `build.properties`, baked into the image at build time):
- `CONFIG_S3_BUCKET` — S3 bucket containing the agent config file
- `CONFIG_S3_KEY` — S3 object key of the agent config file
- `MEDIA_FEED_URL` — full URL of the media feed submit endpoint

No authentication required.

---

## A2A Delegation

MailKick can delegate text to remote agents over the Agent-to-Agent (A2A) protocol. The `a2a-delegate` tool sends a text input to a named remote agent (e.g. an Agent Zero instance), waits for the task to complete, and records the outcome in the activity log. A successful delegation is logged with the agent's reply; a failed delegation fails the email the same way as any other processing failure.

### Configuration (in S3 XML config)

```xml
<a2a>
    <agent name="zero" version="0.3" transport="jsonrpc">
        <url>https://zero.kuznetsov.co/a2a/t-TOKEN</url>
        <token>optional-bearer-token</token>
    </agent>
</a2a>
```

| Field | Required | Description |
|---|---|---|
| `name` (attribute) | Yes | Unique agent name, referenced by the `a2a-delegate` tool. |
| `url` (element) | Yes | JSON-RPC endpoint URL. A credential token may be embedded in the path (the Agent Zero pattern). |
| `version` (attribute) | No | A2A wire-format version (default `0.3`). Only `0.3` (FastA2A / Agent Zero) is currently implemented. |
| `transport` (attribute) | No | Transport binding (default `jsonrpc`). Only `jsonrpc` is currently implemented. |
| `token` (element) | No | If present, sent as `Authorization: Bearer <token>` and `X-API-Key: <token>`. |

An unknown `transport` or `version` value fails config validation at load time. Adding support for a new A2A server (e.g. the v1.0 member-name-discriminated format, or a gRPC binding) means adding a new `A2aDialect` implementation plus a corresponding `A2aVersion`/`A2aTransport` value — the tool contract and config schema stay the same.

### The a2a-delegate tool

The tool is an **extra tool** — opt-in per prompt via `extraTools="a2a-delegate"`. Its input schema is:

- `agent` (string, required) — the configured agent name.
- `input` (string, required) — the free-form text to send.

On execution the tool:

1. Resolves the agent name against the live config. A missing or unknown name throws a non-retryable failure.
2. Sends the text via JSON-RPC `message/send` (a single `text` part), retrying HTTP errors indefinitely to survive a temporarily unreachable agent.
3. Polls `tasks/get` every 2 seconds until the task reaches a terminal state (`completed`, `failed`, `canceled`, `rejected`, `input-required`, `auth-required`, `unknown`) or a 5-minute timeout.
4. Writes an activity-log entry for every invocation — `action="a2a-delegate"`, `detail="agent=<name> input=<text> state=<state> reply=<text>"` — where `state` is the terminal state and `reply` is the agent's text. A missing or unknown agent, or a transport error/timeout, is logged as `state=error reason=<reason>` before failing.

Any non-`completed` terminal state (or a task timeout) throws a `NonRetryableException`. This aborts the pipeline's retry loop and routes the email through the standard error fallback — moved to Inbox (unread + flagged) with an `ERROR` activity-log entry — exactly like any other processing failure. The `a2a-delegate` entry (with the input and reason) is still written before the failure propagates.

### Protocol notes

- **Transport:** JSON-RPC 2.0 over HTTPS (`Content-Type: application/json`).
- **v0.3 wire format:** `kind`-discriminated parts (`{"kind":"text","text":"..."}`), camelCase fields (`messageId`, `contextId`), method names `message/send` and `tasks/get`.
- **`message/send`** returns a task in `state="submitted"`; FastA2A-based servers never return the answer inline, so MailKick always polls `tasks/get`.
- **Reply extraction:** the agent's reply is read from the last `role="agent"` message in the task `history` (falling back to `status.message.parts`).

Wire-format details are encapsulated behind the `A2aDialect` interface; `A2aClient` handles HTTP, polling, and timeouts.

---

## Custom CA Certificates

Outbound Media Feed and A2A HTTP clients use a merged TLS trust store: the standard JDK CA certificates plus any custom CA certificates configured at runtime through the `CA_CERTS_PATH` environment variable.

| Setting | Stage | Default | Description |
|---|---|---|---|
| `CA_CERTS_PATH` | `build.properties` | empty | Local build-host path, directory, or glob to `.pem` files (e.g. `localstorm-ca/*`). Matching PEM files are copied to `/ca-certs` in the image. |
| `CA_CERTS_PATH` | image runtime env | empty (or `/ca-certs` when baked) | Path to a directory containing `.pem` files or to a single PEM file with custom CA certificates. |

- Certificates are loaded by the `mailkick-ca` module (`CertificateReader`) and are not bundled in the repository.
- At build time, if `CA_CERTS_PATH` is set in `build.properties`, matching `.pem` files are placed in `/ca-certs` in the image and `credentials.sh` exports `CA_CERTS_PATH=/ca-certs`.
- When `CA_CERTS_PATH` is unset or blank, only the JDK default trust store is used.
- A directory path loads every `.pem` file directly inside it; a file path loads that PEM file.
- If the configured path is missing or contains an invalid certificate, HTTP client initialization fails fast.

---

## Secrets and Credentials

All secrets are **baked into the Docker image at build time**, following the same pattern as the facekick project:

- `build.sh` retrieves secrets from **AWS Secrets Manager** using the current local AWS credentials at build time.
- Secrets are written into a `credentials.sh` script embedded in the Docker image.
- The container requires no runtime environment injection — it is self-contained.

Secrets required:

| Key | Description |
|---|---|
| `FASTMAIL_API_TOKEN` | JMAP authentication for the FastMail account |
| `ANTHROPIC_API_KEY` | Authentication for LLM calls |
| `AWS_ACCESS_KEY_ID` | IAM user keypair for runtime AWS access (DynamoDB `us-east-2`) |
| `AWS_SECRET_ACCESS_KEY` | IAM user keypair for runtime AWS access (DynamoDB `us-east-2`) |

All four keys are stored in a **single AWS Secrets Manager secret** as a JSON object. Retrieved at build time and written into `credentials.sh`, which is embedded in the Docker image and sourced at application bootstrap.

---

## Build & Packaging

- `build.sh` at project root orchestrates the full build:
  1. Reads `build.properties` for configuration (secret names, AWS region, etc.)
  2. Stages any `.pem` files matching `CA_CERTS_PATH` for `/ca-certs`
  3. Runs `mvn clean package -DskipTests`
  4. Retrieves secrets from AWS Secrets Manager
  5. Generates `credentials.sh` and embeds it into the Docker build context
  6. Builds Docker image `mailkick:latest` in the local Docker daemon
  7. Removes intermediate `credentials.sh`
- Docker base image: **Amazon Corretto 21**
- Does not export an image archive to disk

---

## Logging

- All logging via **SLF4J** to stdout
- **Logback configuration:** Spring Boot defaults (no custom `logback.xml`). The default pattern is `yyyy-MM-dd HH:mm:ss.SSS [thread] LEVEL logger - message`, matching the facekick project.
- Key log events:
  - Application startup / shutdown
  - Agent prompt loaded from S3 (on startup and each reload)
  - Email received in Triage (sender, subject)
  - Rule match found (type, matched key)
  - LLM tool selection result
  - Each tool execution (success / failure)
  - DynamoDB read/write operations
  - S3 prompt reload (success / failure / no change)
  - Component health state change (healthy → failing or failing → recovered)

---

## Health API

MailKick exposes a health endpoint intended to be monitored by FaceKick.

| Method | Path | Description |
|---|---|---|
| `GET` | `/health` | Returns system health status |

**Response:**
- `200 OK` — all components healthy
- `500 Internal Server Error` — one or more components are failing, with a JSON body describing which components are affected and the error details

**Components checked:**

| Component | Failure condition |
|---|---|
| S3 | Last prompt reload attempt failed |
| FastMail API | Last JMAP call failed or authentication rejected |
| DynamoDB | Last read/write attempt failed or authentication rejected |
| Anthropic API | Last LLM call failed or authentication rejected |
| Triage | Email stuck in Triage failure loop (safety move-to-Inbox failed) |
| ConfigFolders | A folder referenced in the config does not resolve to a real FastMail mailbox |
| A2A | An A2A HTTP request to a delegate agent failed and has not recovered |

A component is only considered unhealthy if its failure has persisted for more than **5 minutes**. Transient errors (e.g. a single failed API call) do not immediately affect health status. Once a component has been failing continuously for 5 minutes, the endpoint returns `500` until it recovers.

The JSON error body lists all currently unhealthy components with their error details and the time the failure started.

**FaceKick configuration:** monitor `/health` with `expectHealthy: true`.

### Recovery Policy

MailKick does **not** perform any automated recovery actions when health flips to failing — no self-healing, escalation, or auto-restart logic.

However, the health status itself **clears automatically** as soon as the underlying problem resolves: each normal scheduled retry (polling, prompt reload, etc.) re-tests the affected component, and a single successful call flips the component back to `healthy`. The `/health` endpoint then returns `200` again with no manual intervention.

When FaceKick alerts on a `500` health response, the **owner is responsible for diagnosing and determining the recovery path** — e.g. inspecting logs, restarting the container, fixing upstream services, manually clearing stuck emails, or rotating credentials. Transient issues will resolve on their own; persistent ones require action.

---

## Activity Log

MailKick maintains a structured log of every action taken on inbound emails. The log is stored in DynamoDB and survives container restarts.

**DynamoDB table:** `mailkick.log`
**AWS region:** `us-east-2`

**Log entry schema:**

| Attribute | Type | Notes |
|---|---|---|
| `date` | String (PK) | Date of the action, e.g. `2025-01-15` |
| `timestamp` | String (SK) | ISO 8601 timestamp of the action |
| `messageId` | String | Email `Message-ID` |
| `from` | String | Sender address |
| `subject` | String | Email subject |
| `action` | String | Tool called (e.g. `move_to_folder`, `spam`), rule type if matched by rules engine (e.g. `SPAM`, `ERASE`), or system action (e.g. `THREAD_CONSOLIDATED`, `OVERSIZE`, `INJECTION_DETECTED`) |
| `detail` | String | Extra context — target folder name, `promptName` used, compression factor, etc. |

One entry is written per action. If the LLM calls multiple tools for a single email, multiple entries are written.

---

## Daily Digest

MailKick generates a daily digest email summarising all actions taken that day and places it directly into Inbox as unread.

### Configuration

The following fields are added to the S3 agent config XML:

```/dev/null/agent-config-digest.xml#L1-19
<?xml version="1.0" encoding="UTF-8"?>
<config>
    <model>claude-sonnet-4-5</model>
    <timezone>America/New_York</timezone>
    <maxEmailSizeTokens>100000</maxEmailSizeTokens>
    <defaultPromptName>general</defaultPromptName>
    <digestTime>07:00</digestTime>
    <digestPromptName>digest</digestPromptName>
    <digestSenderAddress>mailkick@example.com</digestSenderAddress>
    <prompts>
        <prompt name="general"><![CDATA[
...default categorisation instructions...
        ]]></prompt>
        <prompt name="digest"><![CDATA[
...instructions for summarising the activity log...
        ]]></prompt>
    </prompts>
</config>
```

- **`timezone`** — application-wide timezone (e.g. `UTC`, `America/New_York`); used for digest scheduling and all time-based operations
- **`maxEmailSizeTokens`** — upper limit on tokens in the normalised email (XML metadata + Markdown body) that MailKick will send to the LLM; oversized emails are rejected upfront (see **Oversized Email Handling**)
- **`digestTime`** — time of day to run the digest in 24h format (e.g. `07:00`), interpreted in `timezone`
- **`digestPromptName`** — key into `prompts` map used for the digest LLM call
- **`digestSenderAddress`** — `From` address on the digest email created in Inbox; must be an address in the same domain as the FastMail account (e.g. `mailkick@yourdomain.com`) so FastMail accepts the `Email/set` create

### Digest Flow

1. At the configured `digestTime`, MailKick reads all log entries for the current date from `mailkick.log`
2. Entries are serialised into XML (same approach as email normalisation) and sent to the Anthropic model with the `digestPromptName` prompt
3. The model produces a digest summary
4. MailKick creates the digest email directly in Inbox via JMAP `Email/set` (no sending — no Sent copy):
   - `From`: `digestSenderAddress`
   - `Subject`: `MailKick Daily Digest — <date>`
   - `Body`: digest summary from LLM
   - Marked as **unread**
5. All log entries for that date are deleted from `mailkick.log` after the digest email is successfully created

### Edge Cases

- If there are no log entries for the day, no digest email is created
- If the digest fails (LLM error, JMAP error), log entries are **not** deleted and the log does **not** rotate — entries accumulate across days until the digest succeeds. The next successful digest will cover all accumulated entries regardless of which day they were logged, producing a multi-day summary if needed

---

## Project Structure

Maven multi-module project, parent artifact `co.kuznetsov:mailkick`.

```
mailkick/
├── pom.xml                        (parent)
├── build.properties
├── build.sh
├── run.sh
├── mailkick-model/                (core data model)
├── mailkick-ca/                   (custom CA certificate loader)
├── mailkick-jmap/                 (FastMail JMAP client)
├── mailkick-rules/               (DynamoDB rules engine)
├── mailkick-agent/               (LLM agent, tools, email normalisation)
├── mailkick-server/              (Spring Boot app, health API)
├── mailkick-dashboard/           (Thymeleaf templates and static resources)
└── mailkick-docker/              (Dockerfile, build context)
    └── download/                  (staging area for JAR + credentials.sh)
```

### `mailkick-model`
Core data model classes and persistence utilities shared across modules. Contains:

**Data model:**
- `Email` — normalised email representation (metadata + Markdown body)
- `Rule` — DynamoDB rule record with all rule types and parameters
- `RuleType` — enum: `MOVE_TO_FOLDER_NO_PROCESSING`, `MOVE_TO_FOLDER_WITH_PROCESSING`, `SPAM`, `TRASH`, `ERASE`
- `MailKickConfig` — deserialised S3 config (model, timezone, maxEmailSizeTokens, defaultPromptName, digestTime, digestPromptName, digestSenderAddress, prompts map)
- `LogEntry` — DynamoDB activity log record
- `HealthStatus` — per-component state (`HEALTHY` / `FAILING`) + failure message + failure start time

**DynamoDB utilities (`co.kuznetsov.mailkick.model.ddb`):**
- `RulesDdbRepository` — read/write/delete/scan `mailkick.rules`; `GetItem` by exact sender, `GetItem` by domain, `PutItem`, `DeleteItem`, `Scan`
- `LogDdbRepository` — read/write/delete `mailkick.log`; `PutItem`, `Query` by date, `BatchWriteItem` for bulk delete after digest
- `DdbMapper` — converts between model classes (`Rule`, `LogEntry`) and DynamoDB `AttributeValue` maps
- `DdbClientFactory` — creates the AWS SDK `DynamoDbClient` from env vars (`AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `AWS_REGION`)

**S3 config utilities (`co.kuznetsov.mailkick.model.config`):**
- `MailKickConfigLoader` — reads the S3 object (bucket + key from env vars), deserialises JSON into `MailKickConfig`
- `MailKickConfigValidator` — validates required fields are present and consistent (e.g. `defaultPromptName` exists in `prompts` map, `digestPromptName` exists if `digestTime` is set, `digestTime` is valid 24h format)
- `MailKickConfigJson` — Jackson-based JSON serialisation/deserialisation for `MailKickConfig`

**General utilities:**
- `JsonUtil` — shared Jackson `ObjectMapper` configuration

### `mailkick-jmap`
FastMail JMAP client. Contains:
- `JmapClient` — authenticated HTTP client for JMAP API calls
- `JmapSession` — session discovery and `eventSourceUrl` resolution
- `MailboxResolver` — resolves folder names to JMAP mailbox IDs
- `EmailFetcher` — `Email/changes` + `Email/get` calls; also folder queries and thread fetches
- `EmailNormaliser` — extracts metadata, converts HTML to Markdown, builds XML document
- `EmailMover` — `Email/set` for moving emails, setting keywords, and read/unread state
- `EventSourceListener` — persistent SSE connection; fans out new email IDs to all registered signal queues; exponential backoff reconnect
- `FolderPoller` — 60-second fallback poller; each instance owns its own JMAP state reference and `FolderPollerStrategy` for folder-specific reset logic
- `TriageMonitor` — orchestrates the full signal pipeline: wires SSE fan-out, one `FolderPoller` per mailbox, and one worker thread per mailbox; manages thread lifecycle
- `TriageWorker` — single-threaded consumer of the Triage signal queue; runs the full processing pipeline for each confirmed Triage email
- `SentWorker` — single-threaded consumer of the Sent signal queue; moves confirmed Sent emails to Inbox as read

### `mailkick-rules`
DynamoDB-backed rules engine. Contains:
- `RulesRepository` — DynamoDB read/write for `mailkick.rules` table
- `RulesChecker` — exact email → domain lookup, returns matching `Rule` or empty
- `RuleExecutor` — applies a matched rule via `JmapClient` (move, spam, trash, erase)

### `mailkick-agent`
LLM agent and tool execution. Contains:
- `AgentPromptLoader` — loads and reloads `MailKickConfig` from S3 every 5 minutes
- `AnthropicClient` — Anthropic SDK wrapper, sends XML email + prompt, handles tool call loop
- `ToolRegistry` — declares all tools to the Anthropic SDK with names, descriptions, input schemas
- Tool implementations:
  - `MoveToFolderTool`
  - `ArchiveTool`
  - `SpamTool`
  - `AddRuleTool`
  - `RemoveRuleTool`
  - `SubmitToMediaFeedTool`
- `MediaFeedClient` — HTTP POST to media feed service
- `ActivityLogger` — writes log entries to `mailkick.log` DynamoDB table
- `DigestRunner` — scheduled task; reads log entries, calls Anthropic with digest prompt, creates digest email via JMAP, deletes log entries on success

### `mailkick-server`
Spring Boot application entry point. Contains:
- `MailKickApplication` — main class, reads env vars from `credentials.sh`, initialises all components, registers shutdown hook
- `MailKickTriageProcessor` — implements `TriageProcessor`; orchestrates the full email processing pipeline (rules check → normalise → LLM → finalise)
- `HealthController` — `GET /health` endpoint, aggregates component health states

### `mailkick-docker`
Docker build context. Contains:
- `Dockerfile` — adds JAR + `credentials.sh` + `launch.sh` + optional `/ca-certs`
- `scripts/launch.sh` — sources `credentials.sh`, runs `java -jar /app.jar`
- `download/` — staging area populated by `build.sh`, including `ca-certs/` when `CA_CERTS_PATH` is set (gitignored)

---

## AutoSpam

A recurring task (every 5 minutes) that automatically creates spam rules for senders whose emails have been sitting in a "purgatory" folder longer than a configured threshold, and keeps the Spam folder's read/unread state consistent with the system configuration.

### Configuration (in S3 XML config)

```/dev/null/agent-config.xml#L1-8
<autoSpam>
    <purgatoryFolder>Inbox/Untrusted</purgatoryFolder>
    <excludedDomains>kuznetsov.co,protonmail.com,proton.me,panarina.ca</excludedDomains>
    <purgatoryDays>7</purgatoryDays>
    <summaryFolder>Inbox</summaryFolder>
    <reportSender>mailkick@example.com</reportSender>
</autoSpam>
```

| Field | Description |
|---|---|
| `purgatoryFolder` | Folder to scan for old emails (full path, e.g. `Inbox/Untrusted`) |
| `excludedDomains` | Comma-separated list of domains never spam-listed |
| `purgatoryDays` | Emails older than this many days qualify |
| `summaryFolder` | Where the summary report email is placed |
| `reportSender` | Email address used as both From and To on the report |

### Flow

Runs immediately on startup, then every **5 minutes**.

**Part 1 — Purgatory processing** (skipped if no qualifying emails found):
1. Queries `purgatoryFolder` for emails older than `purgatoryDays`
2. For each qualifying email (deduplicated per sender per run):
   - Extracts the FROM address
   - If the sender domain is **not** in `excludedDomains`, and no rule already exists in DynamoDB for that sender → creates a `SPAM` rule for the exact email address
   - Applies `markUnread` read/unread policy for the Spam folder before moving
   - Moves the email to the Spam folder
3. If any new rules were created: renders a Thymeleaf HTML summary report listing all newly blocked senders and places it in `summaryFolder` (read/unread state follows `markUnread` folder rules)

**Part 2 — Spam folder consistency check** (always runs, even if no purgatory emails):
- Queries the Spam folder for emails whose read/unread state is inconsistent with the `markUnread` configuration
- For each inconsistent email: corrects the read state via JMAP `setRead`
- Example: if `spam` is not in `markUnread` (should be read) but the mail provider delivered an email as unread — it is marked read

**Deduplication guarantees:**
- Within a run: a sender is only processed once even if multiple emails from them are in the purgatory folder
- Across runs: a sender is skipped if a DynamoDB rule already exists for them (created by a previous run)

### Implementation

- `AutoSpamConfig` — model class in `mailkick-model`
- `AutoSpamRunner` — scheduled runner in `mailkick-server`; background thread runs every 5 minutes
- `autospam-report.html` — Thymeleaf template in `mailkick-dashboard`
- `EmailFetcher.queryEmailsOlderThan()` — JMAP `Email/query` with `before` filter
- `EmailFetcher.queryEmailsByReadState()` — JMAP `Email/query` with `hasKeyword`/`notKeyword: $seen` filter
- `EmailFetcher.createEmailInFolder()` — JMAP `Email/set` create (places email directly in mailbox without SMTP)
- `MailKickConfig.shouldMarkUnread()` — pattern-matching helper used for both purgatory moves and consistency check

---

## AutoArchive

A recurring task that classifies settled mail chains that have accumulated in FastMail's built-in Archive folder (JMAP `role: "archive"`, resolved via `MailboxResolver.getArchiveId()` — not a configurable path). Each email's arrival time is recorded in memory when first seen. Once every email in a thread has been tracked for longer than the settling duration, the chain root is passed to an LLM which decides the final destination and moves the entire chain via a dedicated `move_chain` tool.

All per-email AutoArchive state (arrival time, failed-settle attempt count) is tracked in-memory rather than via IMAP keywords. FastMail (Cyrus IMAP) caps each mailbox at a fixed number of distinct custom keyword names ever used, a cap that is never reclaimed even after a keyword is unset from every message — so a keyword-based tracking scheme eventually exhausts it permanently. The tradeoff of in-memory tracking is that a server restart loses in-flight state, giving every email in the folder a fresh settling window.

### Configuration (in S3 XML config)

```xml
<autoArchive>
    <settlingMinutes>10</settlingMinutes>
    <archivePromptName>archive</archivePromptName>
</autoArchive>
```

| Field | Default | Description |
|---|---|---|
| `settlingMinutes` | `10` | Minutes that must elapse after first-seen tracking before a thread is eligible for processing. |
| `archivePromptName` | — | Key into the S3 config `prompts` map used for the LLM classification call. Required. |

### Arrival tracking

The runner wakes every **2 minutes**. On each cycle the first step is always recording arrivals:

1. Query the Archive folder for **all** email IDs currently in it (JMAP `Email/query` with `inMailbox` filter; also request `id` and `threadId` in the properties).
2. For each email ID not already present in the in-memory `arrivalEpochByEmailId` map, record the current epoch-seconds timestamp.
3. Emails already tracked are left unchanged — their arrival timestamp is preserved across cycles, until the process restarts (which clears all in-memory state).

### Settling check and thread grouping

After recording arrivals, identify threads ready for processing:

1. From the full set of emails in the Archive folder (already fetched above), look up each email's arrival epoch in the in-memory map.
2. An email is **settled** when `now - arrival_epoch >= settlingMinutes`.
3. Group all emails by `threadId`. A thread is **ready** when **every** email in the Archive folder belonging to that thread is settled.
4. Threads that are not yet fully settled are left alone — they will be re-evaluated on the next cycle.

### Thread root resolution

For each ready thread:

1. Among the emails in the Archive folder belonging to the thread, pick the email with the **lowest recorded arrival epoch** — the email MailKick first saw in the folder — this is the **chain root**. `receivedAt` is not used: mail chains can span months, so the original send time has no bearing on which email arrived in the archive folder first.
2. Fetch and normalise the chain root using the same XML normalisation as triage (`EmailNormaliser`).

### LLM classification call

The normalised root email XML is sent to the Anthropic model with the `archivePromptName` prompt. The LLM is given only the `move_chain` tool. It must respond with exactly one `move_chain` call.

`move_chain` tool definition:
```
move_chain(destinationFolder: String)
```
- `destinationFolder` — full folder path to move the entire chain to (e.g. `Archive/Finance`). Must not be the Archive folder itself.

On execution, `move_chain`:
1. Resolves `destinationFolder` to a mailbox ID. If it resolves to the Archive folder itself, the LLM's choice is rejected: every email in the thread is instead moved to Inbox unread and flagged for manual triage, and an error is logged.
2. Otherwise, moves all emails from the thread to `destinationFolder` (batched JMAP `Email/set`).

If the LLM does not call `move_chain`, or the call throws, the failure is recorded as a failed attempt for the thread (see below). A warning is logged.

### Retry and give-up on unsettled threads

Each failed attempt to file a thread (LLM didn't call `move_chain`, or processing threw) increments an in-memory per-thread attempt counter (`failedAttemptsByThreadId`). After **3** failed attempts, the thread gives up: every email in it is moved to Inbox, marked unread and flagged, so the user can triage it manually — instead of being resubmitted to the LLM every cycle indefinitely. A successful `move_chain` clears both the attempt counter and the arrival-time entries for the thread's emails. Moving emails out to the Inbox (give-up path or injection detection) also clears their arrival-time entries.

### Deduplication and idempotency

- **Within a cycle:** each `threadId` is processed at most once.
- **Across cycles:** after a successful `move_chain`, emails leave the Archive folder and their in-memory arrival entries are cleared. They no longer appear in the initial Archive folder query — the thread is naturally retired.
- **New arrivals to an existing thread:** if a new email arrives in the Archive folder after the rest of the thread has already settled, its arrival is recorded on first sight. The thread is blocked from processing until the new member's tracked age also exceeds `settlingMinutes`. The rest of the thread's timestamps are older but the new member is the blocker — correct behaviour.
- **Partial move failure:** if a JMAP error leaves some emails un-moved, they retain their in-memory arrival entries and will re-qualify for processing on the next cycle (already old enough). The chain root is re-resolved from whatever remains in the Archive folder. Each failure increments the attempt counter described above.
- **Process restart:** all in-memory arrival and attempt state is cleared, so every email in the Archive folder gets a fresh settling window.

### JMAP verification

`EmailMover`'s `Email/set`-based methods (move, mark read/unread, flag, batched move) verify the response's `notUpdated` map and throw if any targeted email ID was rejected, rather than assuming success once the request round-trips without a top-level JMAP error. `destroy` similarly checks `notDestroyed`. This ensures a per-item rejection (e.g. a stale-state precondition failure) surfaces as an exception instead of silently leaving the email unchanged.

### JMAP primitives required

| Method | Description |
|---|---|
| `EmailFetcher.queryAllEmailsInMailbox(mailboxId)` | JMAP `Email/query` + `Email/get` fetching `id`, `threadId` for all emails in the mailbox. |
| `EmailFetcher.fetchThreadEmailIds(threadId)` | JMAP `Thread/get` — returns all email IDs in the thread. |
| `EmailMover.moveAllToMailbox(emailIds, mailboxId)` | Batched JMAP `Email/set` — moves a list of emails to a mailbox. |
| `MailboxResolver.getArchiveId()` | Resolves the JMAP mailbox ID for the account's Archive folder (`role: "archive"`). |

### Implementation

- `AutoArchiveConfig` — model class in `mailkick-model`
- `AutoArchiveRunner` — scheduled runner in `mailkick-server`; background thread wakes every 2 minutes; holds the in-memory arrival and attempt-count maps
- `MoveChainTool` — tool executor in `mailkick-agent`; receives the thread email IDs in context, moves all of them (or reroutes to Inbox flagged if the LLM chose the Archive folder) on `move_chain` invocation
- `MailKickConfig.isAutoArchiveEnabled()` — convenience predicate
- Config XML parsing in `MailKickConfigXml`
- Bean wiring in `MailKickConfiguration`

---

## AutoClean

A recurring task (hourly, first run one minute after startup) that permanently erases emails older than a configured retention period from one or more named folders. Intended for low-value folders (e.g. `Inbox/Unworthy`, `Inbox/Untrusted`) that would otherwise accumulate indefinitely.

### Configuration (in S3 XML config)

```/dev/null/agent-config.xml#L1-4
<autoClean>
    <folder retentionDays="30">Inbox/Unworthy</folder>
    <folder retentionDays="14">Inbox/Untrusted</folder>
</autoClean>
```

| Field | Description |
|---|---|
| `folder` | Full path of a folder to scan; one `<folder>` element per folder |
| `retentionDays` (attribute on `folder`) | Emails older than this many days (by `receivedAt`) are permanently erased |

If `autoClean` is omitted entirely, the feature is disabled and the runner is a no-op on every cycle.

### Flow

Runs once one minute after startup, then every **60 minutes**.

For each configured folder, in order:
1. Resolves the folder path to a mailbox ID
2. Queries the folder for email IDs where `receivedAt` is older than `retentionDays` (JMAP `Email/query` with a `before` filter)
3. Permanently erases each qualifying email via JMAP `Email/set` destroy (`EmailMover.destroy`)

A failure processing one folder aborts the remaining folders for that cycle; the next hourly cycle retries all configured folders from scratch. JMAP calls go through the shared retry helper (`JmapRetry`), which records FastMail health success/failure.

Erasure is permanent — there is no Trash intermediary. Every destroy is logged with the email ID, subject, and source folder before being sent, since the operation is irreversible.

### Implementation

- `AutoCleanConfig` — model class in `mailkick-model` (list of `Folder(path, retentionDays)`)
- `AutoCleanRunner` — scheduled runner in `mailkick-server`; background thread wakes every hour
- `MailKickConfig.isAutoCleanEnabled()` — convenience predicate
- `EmailFetcher.queryEmailsOlderThan(mailboxId, daysOld)` — JMAP `Email/query` with `before` filter (shared with AutoSpam's purgatory scan)
- `EmailMover.destroy(emailId, subject, currentFolder)` — JMAP `Email/set` destroy; requires subject/folder for logging since erasure is irreversible
- Config XML parsing in `MailKickConfigXml`
- Bean wiring in `MailKickConfiguration`

---

## ConfigFolderValidator

A recurring task (every 5 minutes) that detects when the S3 config has changed and confirms every folder path referenced anywhere in it — typed fields (`triageFolder`, `spamFolder`, `autoClean` folders, etc.) as well as folder paths mentioned in the free text of prompt bodies — actually resolves to a mailbox in the connected FastMail account. Always enabled; there is no config to opt in or out.

### Flow

Runs every 5 minutes, independently of `AgentPromptLoader`'s own 5-minute reload loop:

1. Fetches the raw config XML from S3 and computes its SHA-256 hash.
2. If the hash matches the last successfully validated config, does nothing.
3. Otherwise, sends the raw XML to the LLM using a built-in extraction prompt (not configurable via `prompts`) and parses the response as a JSON array of folder paths. `markUnread` wildcard entries (e.g. `Inbox/Feed/*`) are extracted as their parent path (`Inbox/Feed`).
4. Checks each extracted folder against the mailbox cache via `MailboxResolver.exists`.
5. If any folder is missing, logs each missing folder name and retries the entire fetch-extract-check cycle indefinitely with the shared `JmapRetry` backoff, flipping the `ConfigFolders` health component to failing for the duration. Re-fetches the config on every retry attempt, so a subsequent config fix is picked up without waiting for the next 5-minute poll.
6. Once all folders resolve, records the config hash as validated and flips `ConfigFolders` back to healthy.

This never blocks config reload or the triage pipeline — a bad folder reference only surfaces via logs and the `/health` endpoint.

### Implementation

- `ConfigFolderValidator` — scheduled runner in `mailkick-server`; background thread wakes every 5 minutes
- `AnthropicAgent.extractFolders(config, rawConfigXml)` — sends the raw config XML to the LLM with a fixed, built-in system prompt (`folder-extraction-prompt.txt` on the classpath)
- `MailboxResolver.exists(name)` — non-throwing folder-existence check, refreshing the mailbox cache once on a miss
- `HealthComponent.CONFIG_FOLDERS` — new health component
- Bean wiring in `MailKickConfiguration`; started/stopped alongside the other runners in `MailKickApplication`

---

## Open Questions

None — all questions resolved.

