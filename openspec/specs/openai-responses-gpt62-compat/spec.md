# openai-responses-gpt62-compat Specification

## Purpose
Ensures the OpenAI Official Responses integration supports GPT-6.2 multi-turn stateless workflows by preserving and replaying assistant message phases, exposing `text.verbosity` alongside structured outputs, verifying extended reasoning effort tiers, and documenting GPT-6.2 usage constraints.

## Requirements

### Requirement: Assistant message phase preservation
The system SHALL preserve non-empty `phase` values (`commentary`, `final_answer`, or future string values) emitted on assistant output messages in JSON-compatible response metadata across both non-streaming and streaming terminal responses.

#### Scenario: Single phased message in non-streaming and streaming responses
- **WHEN** a response or streaming terminal event contains one text-bearing assistant output message carrying a non-blank `phase` (such as `commentary` or `final_answer`)
- **THEN** response metadata records `openai.message.phase` with that phase string and omits `openai.response.messages`

#### Scenario: Multiple phased messages in a single response
- **WHEN** a response contains multiple text-bearing assistant output messages where at least one message carries a `phase`
- **THEN** response metadata records the last non-blank phase in `openai.message.phase` and records all text-bearing messages in order under `openai.response.messages` using JSON-compatible map entries (`text` and optional `phase`)

#### Scenario: Messages without phase
- **WHEN** none of the assistant output messages in a response carry a `phase`
- **THEN** response metadata adds neither `openai.message.phase` nor `openai.response.messages`

### Requirement: Assistant message phase history replay
The system SHALL replay preserved assistant message phase metadata onto outgoing assistant history messages in subsequent Responses API requests without rejecting unknown future phase strings.

#### Scenario: Single assistant message replay
- **WHEN** conversation history contains an assistant message carrying `openai.message.phase` (`commentary`, `final_answer`, or an unrecognized future phase value)
- **THEN** the outgoing Responses input emits an assistant message carrying that exact `phase` value without client-side enum validation failures

#### Scenario: Multi-message phase replay with unmodified text
- **WHEN** an assistant history message carries `openai.response.messages` whose concatenated `text` entries match the assistant message's rendered text
- **THEN** the outgoing Responses input emits one assistant message item per entry in order, preserving each entry's individual `phase`

#### Scenario: Multi-message phase replay after text modification
- **WHEN** an assistant history message's rendered text differs from the concatenated text in `openai.response.messages` (for example after middleware or caller text edits)
- **THEN** the system falls back to emitting a single assistant message using the current rendered text and `openai.message.phase` instead of replaying stale segment text

#### Scenario: Multi-agent encrypted reasoning passthrough
- **WHEN** the multi-agent formatter passes through an assistant message carrying encrypted reasoning content and `openai.message.phase`
- **THEN** the outgoing Responses input retains both the reasoning item and the assistant message's `phase`

### Requirement: Responses text verbosity configuration
The system SHALL accept `text.verbosity` (`low`, `medium`, `high`) via `GenerateOptions.additionalBodyParams`, validate it against supported values, and apply it without clobbering structured output `responseFormat` settings.

#### Scenario: Valid text verbosity without structured output format
- **WHEN** `additionalBodyParams` contains `text.verbosity` set to `low`, `medium`, or `high` and no JSON format is configured
- **THEN** the outgoing request populates `text.verbosity` with the requested value and leaves `text.format` unset

#### Scenario: Text verbosity coexists with responseFormat
- **WHEN** `additionalBodyParams` sets `text.verbosity` alongside `ResponseFormat.text()`, `ResponseFormat.jsonObject()`, or `ResponseFormat.jsonSchema(...)`
- **THEN** the outgoing request emits a single `text` configuration containing both `verbosity` and any configured JSON format (including `strict` settings)

#### Scenario: Invalid text verbosity rejected fail-fast
- **WHEN** `additionalBodyParams` sets `text.verbosity` to an unsupported value
- **THEN** request mapping fails fast with a runtime validation exception before sending an HTTP request

### Requirement: GPT-6.2 reasoning effort and parameter pass-through contract
The system SHALL support `xhigh` and `max` `reasoningEffort` values and continue forwarding configured sampling and tier parameters without model-name-specific stripping.

#### Scenario: Extended reasoning effort levels accepted
- **WHEN** `GenerateOptions.reasoningEffort` is set to `xhigh` or `max`
- **THEN** request mapping succeeds and populates `reasoning.effort` accordingly

#### Scenario: Sampling parameters remain pass-through
- **WHEN** `temperature` or `topP` is explicitly configured by the caller
- **THEN** the request forwards the configured values unchanged regardless of model name

### Requirement: Bilingual OpenAI and OpenAI Official documentation
The system SHALL provide aligned English and Chinese integration documentation covering GPT-6.2 usage, Responses API requirements, reasoning effort tiers, `text.verbosity`, and assistant `phase` replay.

#### Scenario: Documentation alignment and link validation
- **WHEN** users consult the English or Chinese `openai` or `openai-official` integration guides
- **THEN** the `openai` docs clarify that GPT-6.2 tool calling requires `openai-official` and note sampling parameter pass-through, while the `openai-official` docs list all seven `reasoningEffort` levels, `text.verbosity`, `openai.message.phase` replay, and GPT-6.2 constraints with passing Mintlify build and link checks
