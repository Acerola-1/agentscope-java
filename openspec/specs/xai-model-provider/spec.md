# xai-model-provider Specification

## Purpose
Enables xAI/Grok models to be discovered and created through the ModelProvider SPI using the existing OpenAI-compatible HTTP stack, giving users the same string-id resolution experience as DeepSeek, Kimi, and GLM.

## Requirements

### Requirement: SPI discovery and model-id parsing
The system SHALL register an xAI ModelProvider via Java ServiceLoader so that `ModelRegistry.resolve("xai:<model-name>")` creates a configured OpenAI-compatible chat model targeting the xAI REST endpoint.

#### Scenario: Resolve with explicit context
- **WHEN** a caller invokes `ModelRegistry.resolve("xai:grok-4.7", context)` with a ModelCreationContext containing an apiKey
- **THEN** the returned Model SHALL be an OpenAIChatModel configured with modelName "grok-4.7", the context apiKey, and baseUrl defaulting to `https://api.x.ai/v1`

#### Scenario: Resolve with environment fallback
- **WHEN** a caller invokes `ModelRegistry.resolve("xai:grok-4.7")` without explicit apiKey and the environment variable `XAI_API_KEY` is set
- **THEN** the provider SHALL use the environment value as apiKey

#### Scenario: Missing API key
- **WHEN** neither context apiKey nor `XAI_API_KEY` environment variable is available
- **THEN** the provider SHALL throw IllegalStateException with a message naming the missing variable

#### Scenario: Unsupported model-id prefix
- **WHEN** `supports("openai:gpt-4")` is called on the xAI provider
- **THEN** it SHALL return false

### Requirement: Default endpoint and overrides
The provider SHALL default baseUrl to `https://api.x.ai/v1` and SHALL allow context.baseUrl to override it. The endpointPath SHALL default to the standard OpenAI chat completions path and SHALL be overridable via context.endpointPath.

#### Scenario: Custom baseUrl override
- **WHEN** context.baseUrl is set to a proxy URL
- **THEN** the created model SHALL use that proxy URL instead of the xAI default

### Requirement: Streaming default
The provider SHALL default stream to true when context.stream is null, matching the DeepSeek/Kimi convention.

#### Scenario: Stream disabled via context
- **WHEN** context.stream is explicitly false
- **THEN** the created model SHALL use non-streaming mode

### Requirement: Conditional tool-choice capability flag
The provider SHALL set supportsToolChoiceSpecific=true when baseUrl equals the official default (`https://api.x.ai/v1`), and false when a custom baseUrl is supplied. An advanced option SHALL allow explicit override regardless of baseUrl.

#### Scenario: Official endpoint enables specific tool choice
- **WHEN** the model is created with the default baseUrl
- **THEN** supportsToolChoiceSpecific() SHALL return true

#### Scenario: Custom endpoint conservatively disables specific tool choice
- **WHEN** context.baseUrl is set to a proxy URL
- **THEN** supportsToolChoiceSpecific() SHALL return false

#### Scenario: Advanced option overrides
- **WHEN** context option "supportsToolChoiceSpecific" is explicitly true and baseUrl is custom
- **THEN** supportsToolChoiceSpecific() SHALL return true

### Requirement: Structured output capability flag
The provider SHALL set nativeStructuredOutput=true. This is an optimistic setting pending live smoke verification of json_schema and json_schema+tools on the Chat Completions endpoint.

#### Scenario: ReActAgent uses native structured output
- **WHEN** a ReActAgent requests structured output from the xAI model
- **THEN** the model SHALL report supportsNativeStructuredOutput()=true

### Requirement: Context window resolution
The provider SHALL NOT override contextWindowSize. The existing OpenAIChatModel.Builder.build() resolves via ModelContextWindows.resolve(modelName, OPENAI) which searches ALL tables including GROK.

#### Scenario: Known grok model
- **WHEN** model-id is "xai:grok-4.7" and no contextWindowSize option is set
- **THEN** the created model SHALL have contextWindowSize 500000

#### Scenario: Completely unknown model
- **WHEN** model-id is "xai:totally-unknown" and no contextWindowSize option is set
- **THEN** the created model SHALL have contextWindowSize 0

#### Scenario: Explicit option overrides
- **WHEN** context option "contextWindowSize" is set to 128000
- **THEN** the created model SHALL have contextWindowSize 128000 regardless of model name

### Requirement: Formatter reuse
The provider SHALL use the standard OpenAIChatFormatter without subclassing. No xAI-specific message transformation is required because the REST endpoint accepts OpenAI-format JSON.

#### Scenario: Tool result continuation round request shape
- **WHEN** a conversation history contains assistant tool_calls followed by tool-role results
- **THEN** the formatter SHALL produce standard OpenAI messages with role=tool and tool_call_id in the captured request body

### Requirement: Offline test coverage
The implementation SHALL include a provider test class using a fake HttpTransport that verifies request capture, capability flags, streaming and non-streaming response parsing, tool continuation, usage extraction, error propagation, cancellation, and SPI resolve without network access. Env fallback SHALL be tested via injected function, not real process environment modification.

#### Scenario: Request body capture
- **WHEN** the test creates a model via the provider and sends a message with tools and tool_choice
- **THEN** the captured HTTP request body SHALL contain the correct model name, messages array, stream flag, tools array, and named tool_choice shape `{"type":"function","function":{"name":"..."}}`

#### Scenario: Structured output request shape
- **WHEN** the test sends a request with responseFormat json_schema
- **THEN** the captured request body SHALL contain response_format with type "json_schema" and the schema object

#### Scenario: Streaming usage in final chunk
- **WHEN** the fake transport returns SSE chunks ending with a usage-bearing chunk and [DONE]
- **THEN** the accumulated ChatResponse SHALL contain inputTokens, outputTokens, and reasoningTokens from the final chunk

#### Scenario: Capability flag assertions
- **WHEN** the test creates models with default and custom baseUrl
- **THEN** it SHALL assert nativeStructuredOutput=true in both cases, supportsToolChoiceSpecific=true for default and false for custom
