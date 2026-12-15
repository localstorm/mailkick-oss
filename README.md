# MailKick

MailKick is a self-hosted AI email agent for FastMail. It monitors a designated **Triage** folder via the JMAP API and automatically routes each incoming email using a combination of deterministic sender rules and an Anthropic LLM. Actions include moving to folders, archiving, marking as spam, permanent deletion, and submitting content to an external media feed. A daily digest of all actions is composed by the LLM and delivered to your Inbox each morning.

It runs as a single Docker container with no external database beyond DynamoDB and S3.

Every email sent to the LLM includes SPF, DKIM, and DMARC results plus a `senderTrustScore` — a heuristic sender-domain trust score (higher values indicate greater risk; `unknown` when the lookup failed). The scorer emits only the numeric score, not a verdict. The brand allowlist used by the score is configurable in the S3 config via the `<senderTrust>` block. See [`SPEC/SPEC.md`](SPEC/SPEC.md#sender-domain-trust-score) for the scoring method.

For the full specification see [`SPEC/SPEC.md`](SPEC/SPEC.md). For the DynamoDB table definitions see [`SPEC/DDB.md`](SPEC/DDB.md).

## Tools

The set of tools available to the LLM depends on the calling context.

**Triage** (default tools, available to every triage prompt):

| Tool | Effect |
|---|---|
| `move_to_folder` | Move to a named folder |
| `archive` | Move to Archive |
| `spam` | Move to the configured Spam folder |
| `trash` | Move to Trash |
| `mark_as_read` | Mark as read without moving |
| `mark_as_unread` | Mark as unread without moving |

**Archive** (default tools, available to the archive prompt):

| Tool | Effect |
|---|---|
| `move_chain` | Move all emails in a settled thread to a destination folder |

**Digest**: no tools — the digest LLM call produces plain text only.

**Extra tools** (opt-in per prompt via `extraTools` attribute in the S3 config XML):

| Tool | Effect | Prerequisite |
|---|---|---|
| `submit_to_media_feed` | Strip Markdown from body, POST plain text + email subject as title to the media feed service; channel name provided by prompt | `MEDIA_FEED_URL` (full endpoint URL) set at build time |
| `a2a-delegate` | Send the provided text to a named A2A agent and log the reply; a failed delegation fails the email | `<a2a>` block in the S3 config with at least one `<agent>` |

To enable an extra tool for a prompt, add `extraTools="<name>"` to its `<prompt>` element. To block a standard tool from a prompt, add `disallowTools="<name>"`. Unknown tool names in either attribute cause a config validation failure. See [`SPEC/SPEC.md`](SPEC/SPEC.md) for details.

### A2A delegation

MailKick can delegate text to remote agents over the Agent-to-Agent (A2A) protocol. Agents are declared in the S3 config and addressed by name from the `a2a-delegate` extra tool:

```xml
<a2a>
    <agent name="zero" version="0.3" transport="jsonrpc">
        <url>https://zero.kuznetsov.co/a2a/t-TOKEN</url>
    </agent>
</a2a>
```

| Field | Required | Description |
|---|---|---|
| `name` (attribute) | Yes | Unique name referenced by the `a2a-delegate` tool |
| `url` (element) | Yes | JSON-RPC endpoint URL (a credential token may be embedded in the path) |
| `version` (attribute) | No | A2A wire-format version; only `0.3` (FastA2A / Agent Zero) is currently supported |
| `transport` (attribute) | No | Transport binding; only `jsonrpc` is currently supported |
| `token` (element) | No | If set, sent as `Authorization: Bearer` and `X-API-Key` headers |

The `a2a-delegate` tool sends the text and polls the remote task to completion. Every invocation writes an activity-log entry with the agent name, the input text, and the outcome — `agent=<name> input=<text> state=<state> reply=<text>` on a terminal state, or `state=error reason=<reason>` for a missing/unknown agent or transport error. HTTP errors are retried indefinitely (like JMAP calls). A missing or unknown agent, a task timeout, or a remote task state other than `completed` fails the email: it is moved to Inbox (unread + flagged) and an `ERROR` entry is logged, matching how other processing failures are handled.

---

## Background features

Beyond per-email triage, MailKick runs four independent scheduled tasks. AutoSpam, AutoArchive, and AutoClean are opt-in via their own S3 config XML block; ConfigFolderValidator always runs. See [`SPEC/SPEC.md`](SPEC/SPEC.md) for full configuration and flow details.

| Feature | Schedule | Purpose |
|---|---|---|
| **AutoSpam** | Every 5 minutes | Auto-creates spam rules for senders sitting in a "purgatory" folder past a configured age, then emails a summary report |
| **AutoArchive** | Every 2 minutes | Files settled mail chains out of the Archive staging folder into a permanent destination chosen by the LLM |
| **AutoClean** | Hourly | Permanently erases emails older than a configured retention period from one or more named folders |
| **ConfigFolderValidator** | Every 5 minutes (polls for change) | Detects config changes, asks the LLM to extract every folder path referenced in the config, and confirms each one resolves to a real FastMail mailbox |

---

## Infrastructure setup

Before running MailKick you need:

1. A FastMail account with an API token
2. An Anthropic API key
3. An AWS account with:
   - A DynamoDB table **`mailkick.rules`** and **`mailkick.log`** in `us-east-2` (see [`SPEC/DDB.md`](SPEC/DDB.md) for exact schemas and IAM requirements)
   - An S3 bucket and object for the agent config XML (see [`mailkick-config.xml.sample`](mailkick-config.xml.sample) for a starting template and [`SPEC/SPEC.md`](SPEC/SPEC.md) — *Agent Prompt* section for the full config format)
   - An AWS Secrets Manager secret holding all five credentials (see *Secrets* below)

### Generating a CDK package

The DynamoDB tables, S3 bucket, IAM user, and Secrets Manager secret can all be managed by a CDK stack. You can ask an AI assistant to generate a TypeScript CDK package for you — point it at [`SPEC/DDB.md`](SPEC/DDB.md) and [`SPEC/SPEC.md`](SPEC/SPEC.md) and ask it to:

- Create the two DynamoDB tables with the key schemas and `PAY_PER_REQUEST` billing described in `DDB.md`
- Create a versioned S3 bucket for the agent config file
- Create an IAM user with the exact DynamoDB permissions listed in `DDB.md` and read access to the S3 config bucket
- Store the IAM keypair and the other secrets (`FASTMAIL_API_TOKEN`, `ANTHROPIC_API_KEY`) in a Secrets Manager secret as a JSON object
- Optionally output the S3 bucket name and secret ARN as CloudFormation outputs for use in `build.properties`

---

## Building

### Prerequisites

- Java 21
- Maven 3.x
- Docker
- AWS CLI configured with credentials that can read from Secrets Manager

### 1. Configure `build.properties`

Copy the template and fill in your values:

```sh
cp build.properties.template build.properties
```

| Property | Description |
|---|---|
| `AWS_REGION` | AWS region for Secrets Manager lookup at build time and DynamoDB at runtime (default: `us-east-2`) |
| `MAILKICK_SECRET_NAME` | Name (or ARN) of the Secrets Manager secret containing all five MailKick credentials |
| `CONFIG_S3_BUCKET` | S3 bucket name where the agent config XML lives |
| `CONFIG_S3_KEY` | S3 object key of the agent config XML (e.g. `config/agent-config.xml`) |
| `MEDIA_FEED_URL` | *(optional)* Full URL of the media feed submit endpoint (used as-is, no path appended); required if `submit_to_media_feed` is enabled for any prompt via `extraTools` |
| `CA_CERTS_PATH` | *(optional)* Local build-host path, directory, or glob to CA certificate `.pem` files (e.g. `localstorm-ca/*`) to bake into `/ca-certs` in the image; sets the runtime `CA_CERTS_PATH=/ca-certs` env var. Leave empty to skip. |

### 2. Run the build

```sh
./build.sh
```

This will:
1. Run `mvn clean package -DskipTests`
2. Stage any CA certificates matching `CA_CERTS_PATH` for `/ca-certs`
3. Fetch secrets from Secrets Manager using your local AWS credentials
4. Generate a `credentials.sh` file and embed it into the Docker image (including `CA_CERTS_PATH=/ca-certs` when certificates were staged)
5. Build the image tagged `mailkick:latest` in the local Docker daemon
6. Remove the intermediate `credentials.sh`

The resulting `mailkick:latest` image is self-contained — no environment variables are needed at runtime. No image archive is exported to disk.

---

## Deploying

### Run the container

```sh
docker run -d \
  --name mailkick \
  --restart unless-stopped \
  -p 8080:8080 \
  mailkick:latest
```

The application listens on port `8080`. Map it to any host port you prefer.

### Health check

```sh
curl http://localhost:8080/health
```

Returns `200 OK` when all components (FastMail, Anthropic, DynamoDB, S3, Triage, ConfigFolders, A2A) are healthy. Returns `500` with a JSON body describing failing components if any have been continuously unhealthy for more than 5 minutes.

---

## Secrets

All credentials are stored as a single JSON object in AWS Secrets Manager. The secret is fetched once at build time and baked into the Docker image as a `credentials.sh` file — no environment variables are needed at container runtime.

### Secret JSON format

```json
{
  "FASTMAIL_API_TOKEN": "fmu1-...",
  "ANTHROPIC_API_KEY": "sk-ant-...",
  "AWS_ACCESS_KEY_ID": "AKIA...",
  "AWS_SECRET_ACCESS_KEY": "..."
}
```

### Field reference

| Key | Required | Description |
|---|---|---|
| `FASTMAIL_API_TOKEN` | Yes | FastMail API token used by the JMAP client to watch Triage and move emails |
| `ANTHROPIC_API_KEY` | Yes | Anthropic API key (`sk-ant-...`) for LLM calls |
| `AWS_ACCESS_KEY_ID` | Yes | IAM access key ID — must have DynamoDB read/write on `mailkick.rules` and `mailkick.log`, and S3 read on the config bucket (see [`SPEC/DDB.md`](SPEC/DDB.md) for exact IAM policy) |
| `AWS_SECRET_ACCESS_KEY` | Yes | IAM secret key corresponding to `AWS_ACCESS_KEY_ID` |

---

## Custom CA Certificates

By default, MailKick trusts the standard JDK CA certificates. To trust additional private CA certificates, set `CA_CERTS_PATH` in `build.properties` to a local directory, file, or glob of `.pem` files:

```properties
CA_CERTS_PATH=localstorm-ca/*
```

During `./build.sh`, the matching `.pem` files are copied to `/ca-certs` in the image and `CA_CERTS_PATH=/ca-certs` is set in the image's runtime environment. Leave it empty to skip baking certificates.

Alternatively, for a runtime-mounted certificate path without rebuilding, pass it to the container:

```sh
docker run -d \
  --name mailkick \
  --restart unless-stopped \
  -p 8080:8080 \
  -e CA_CERTS_PATH=/certs \
  -v /path/to/ca-certs:/certs:ro \
  mailkick:latest
```

- `CA_CERTS_PATH` may point to a directory containing `.pem` files or to a single PEM file.
- When unset or empty (the default), no custom certificates are loaded.
- Custom certificates are merged with the JDK default CAs for the Media Feed and A2A HTTP clients. No certificates are bundled in the repository.
