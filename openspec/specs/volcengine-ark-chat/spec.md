# volcengine-ark-chat Specification

## Purpose
Defines the observable contract for reaching Volcengine Ark / Doubao chat models through a first-class `volcengine:` model id, covering resolution, endpoint and credential conventions, thinking-mode and reasoning request mapping, history replay parity, usage reporting, and conservative capability defaults.

## Requirements

### Requirement: Volcengine model id resolution
The system SHALL resolve a model id of the form `volcengine:<model>` to an OpenAI-compatible chat model, strip the `volcengine:` prefix, and send the bare `<model>` string as the request `model` field without further validation. Ids with an empty model part or a different prefix SHALL be rejected by this provider.

#### Scenario: Resolve a versioned Doubao model id
- **WHEN** a caller resolves `volcengine:doubao-seed-2-1-pro-260628`
- **THEN** the created model sends `model` equal to `doubao-seed-2-1-pro-260628` in the chat request body

#### Scenario: Reject empty or foreign prefix
- **WHEN** a caller resolves `volcengine:` or `openai:gpt-4`
- **THEN** this provider does not create a model and signals an unsupported/invalid id

### Requirement: Default Ark endpoint and credential convention
The system SHALL default the base URL to `https://ark.cn-beijing.volces.com/api/v3` and the request URL to `https://ark.cn-beijing.volces.com/api/v3/chat/completions`, authenticate via `Authorization: Bearer <key>`, and fall back to `VOLCENGINE_API_KEY` when no key is supplied. `ModelCreationContext.apiKey`, `baseUrl`, and `endpointPath` SHALL override these defaults; with no key from either source resolution SHALL fail naming the missing variable.

#### Scenario: Default endpoint join and auth
- **WHEN** a model is resolved with a supplied key and no base URL override
- **THEN** the captured request URL ends with `/api/v3/chat/completions` and the `Authorization` header is `Bearer <key>`

#### Scenario: Environment key fallback
- **WHEN** no key is supplied in context and `VOLCENGINE_API_KEY` is set
- **THEN** the request uses that environment value as the bearer key

#### Scenario: Missing key fails clearly
- **WHEN** neither a context key nor `VOLCENGINE_API_KEY` is available
- **THEN** resolution fails with an error message containing `VOLCENGINE_API_KEY`

#### Scenario: Caller override of endpoint
- **WHEN** a caller supplies `ModelCreationContext.baseUrl` and `endpointPath`
- **THEN** the request URL reflects the supplied base URL and endpoint path instead of the Ark defaults

### Requirement: Thinking mode request mapping
When the creation context sets `enableThinking` to true or false, the system SHALL include a top-level `thinking` body parameter with `type` equal to `enabled` or `disabled` respectively. When `enableThinking` is unset, the system SHALL omit `thinking` so the provider default applies. A caller-supplied `thinking` body parameter SHALL take precedence by whole-object replacement: it replaces the derived object entirely, without inner-field merging.

#### Scenario: Enable thinking
- **WHEN** a model is created with `enableThinking` true
- **THEN** the request body contains `thinking` equal to `{"type":"enabled"}`

#### Scenario: Disable thinking
- **WHEN** a model is created with `enableThinking` false
- **THEN** the request body contains `thinking` equal to `{"type":"disabled"}`

#### Scenario: Unset thinking preserves provider default
- **WHEN** a model is created without `enableThinking` and without a caller `thinking` parameter
- **THEN** the request body contains no `thinking` field

#### Scenario: Caller thinking parameter wins
- **WHEN** `enableThinking` is true but the caller supplies `thinking` equal to `{"type":"disabled"}`
- **THEN** the request body contains `thinking` equal to `{"type":"disabled"}`

#### Scenario: Caller partial thinking object replaces default
- **WHEN** `enableThinking` is true and the caller supplies `thinking` equal to `{"budget_tokens":1024}` with no `type`
- **THEN** the request body `thinking` equals `{"budget_tokens":1024}` by whole-object replacement, and the derived `type` is not retained

### Requirement: Reasoning effort passthrough
The system SHALL forward a caller-supplied reasoning effort option as the top-level `reasoning_effort` request field, independent of the `thinking` parameter. When no reasoning effort is supplied, the field SHALL be omitted.

#### Scenario: Forward reasoning effort
- **WHEN** a caller supplies reasoning effort `low`
- **THEN** the request body contains `reasoning_effort` equal to `low`

#### Scenario: Omit when unset
- **WHEN** no reasoning effort is supplied
- **THEN** the request body contains no `reasoning_effort` field

### Requirement: Multi-block reasoning history replay
When replaying an assistant history turn that contains more than one thinking block, the system SHALL join the text of all thinking blocks in order into a single `reasoning_content` field on the assistant message. A turn with a single thinking block SHALL replay that block's text. A turn with no thinking content SHALL omit `reasoning_content`.

#### Scenario: Join multiple thinking blocks
- **WHEN** an assistant history turn contains thinking blocks `A` and `B` followed by a tool call
- **THEN** the replayed assistant message carries `reasoning_content` equal to `A` and `B` joined by a newline, alongside the tool call

#### Scenario: Omit reasoning when absent
- **WHEN** an assistant history turn contains only text
- **THEN** the replayed assistant message has no `reasoning_content` field

### Requirement: Ark audio input conversion
The system SHALL convert audio media blocks into Ark `input_audio` content parts: a base64 source maps to `{data, format}` and a remote URL source maps to `{url, format}`, with `format` derived from MIME for mp3/wav/aac/m4a. A `file://` URL source SHALL be read and base64-encoded into `{data, format}`. Audio MIME outside the supported set SHALL NOT be silently mislabeled as `mp3`.

#### Scenario: Remote URL audio passthrough
- **WHEN** a user turn contains an audio block with a remote `https://` URL and MIME `audio/mpeg`
- **THEN** the captured request content part is `input_audio` with `url` equal to the source URL and `format` `mp3`, and no text placeholder

#### Scenario: Base64 AAC/M4A format mapping
- **WHEN** a user turn contains base64 audio with MIME `audio/aac` or `audio/mp4`
- **THEN** the `input_audio` part carries `data` and `format` `aac` or `m4a` respectively

#### Scenario: Local file audio encoded
- **WHEN** a user turn contains an audio block with a `file://` URL pointing to a local fixture
- **THEN** the `input_audio` part carries base64 `data` read from that file and the MIME-derived `format`

#### Scenario: Unsupported audio MIME not mislabeled
- **WHEN** an audio block has a MIME outside mp3/wav/aac/m4a
- **THEN** the formatter does not emit it as `format: mp3` (it is rejected or skipped, not silently mislabeled)

### Requirement: Streaming usage reporting
For streaming Ark chat calls the system SHALL request usage via `stream_options.include_usage` set to true, SHALL absorb a trailing usage-only chunk (empty choices) into the accumulated usage without emitting an extra content message, and SHALL leave usage absent (null) when the provider returns no usage object rather than fabricating zero counts.

#### Scenario: Usage-only tail absorbed
- **WHEN** a stream emits a text delta followed by a chunk with empty choices and a usage object
- **THEN** the final accumulated response carries that usage and no additional content message is produced for the tail chunk

#### Scenario: Compatible endpoint omits usage
- **WHEN** a stream completes without any usage object
- **THEN** the accumulated response usage is null

#### Scenario: Include usage requested
- **WHEN** a streaming call is made
- **THEN** the captured request body contains `stream_options` with `include_usage` true

### Requirement: Tool call and multi-round result replay
The system SHALL serialize supplied tool schemas into the request `tools` field, parse returned `tool_calls` (including streamed argument fragments) into tool-use content, and replay a subsequent tool-result turn as a `tool` role message carrying the matching `tool_call_id`.

#### Scenario: Tool schema and call round-trip
- **WHEN** a caller supplies a tool schema and the response returns a `tool_calls` entry
- **THEN** the request body contains the tool definition and the parsed response contains a tool-use block with the returned id, name and arguments

#### Scenario: Tool result replay
- **WHEN** history contains an assistant tool call followed by a tool result for the same id
- **THEN** the replayed request contains an assistant message with `tool_calls` and a `tool` role message with the matching `tool_call_id`

#### Scenario: Streamed argument fragments accumulate
- **WHEN** a stream emits a first `tool_calls` fragment carrying id, name and partial arguments, then a subsequent fragment carrying only arguments
- **THEN** the accumulated response contains a single tool-use block with the original id and name and the complete arguments, without duplication

### Requirement: Conservative capability defaults
The system SHALL NOT assume native structured output or specific named `tool_choice` support for Ark by default, so the agent uses fallback strategies until a caller explicitly opts in. A caller SHALL be able to override these capability flags through creation context options.

#### Scenario: Defaults are conservative
- **WHEN** a model is resolved without capability overrides
- **THEN** native structured output and specific tool-choice support are both reported as unsupported

#### Scenario: Caller opts in
- **WHEN** a caller supplies context options enabling native structured output and specific tool choice
- **THEN** the created model reports those capabilities as supported
