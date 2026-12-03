# Tasks

## 1. Provider 实现与 SPI 注册

- [x] 1.1 新建 `agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai/src/main/java/io/agentscope/extensions/model/openai/compat/xai/XAIModelProvider.java`：实现 ModelProvider，prefix `xai:`，env `XAI_API_KEY`（resolveApiKey 注入模式），DEFAULT_BASE_URL `https://api.x.ai/v1`，复用 OpenAIChatFormatter，nativeStructuredOutput=true，supportsToolChoiceSpecific 条件化（officialEndpoint=true, custom=false, advanced option 可覆盖），不额外处理 contextWindowSize（builder 自动解析）。验证：编译通过 `mvn -T1C -pl agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai -am compile`
- [x] 1.2 在 `src/main/resources/META-INF/services/io.agentscope.core.model.spi.ModelProvider` 追加 `io.agentscope.extensions.model.openai.compat.xai.XAIModelProvider`。验证：`ModelRegistry.resolve("xai:grok-4.7", context)` 在测试中成功创建模型
- [x] 1.3 新建 `XAIModelProviderTest.java`（同模块 test 目录 compat/xai 包），用 fake HttpTransport 覆盖：supports 正反例、apiKey 缺失抛 IllegalStateException、env fallback（注入函数，非真实 env）、baseUrl 默认与 override、stream 默认 true 与 override、capability flags 断言（nativeStructuredOutput=true、supportsToolChoiceSpecific 条件化）、请求体捕获（model/messages/stream/tools/reasoning_effort/named tool_choice 形状/response_format json_schema 形状）、非流式响应解析（text+reasoning+tool_calls+usage）、流式 SSE 多 delta 拼接与 final usage chunk、工具结果续轮请求形状（role=tool, tool_call_id）、HTTP 429 错误传播、Reactor cancel 传播、SPI resolve 集成、contextWindowSize（grok-4.7→500000, unknown→0, explicit option→override）。验证：`mvn -T1C -pl agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai -am -Dtest=XAIModelProviderTest test` 全部通过

## 2. 文档行级更新

- [x] 2.1 在 `docs/dev/en/docs/building-blocks/model.md`：(a) Chat model provider 表加 xAI 行；(b) string model-id 示例区（约 L64-78）加 `"xai:grok-4.7"`；(c) 环境变量列表加 `XAI_API_KEY`。不新增 builder 示例段。验证：`cd docs && npm test && npm run validate` 通过
- [x] 2.2 在 `docs/dev/zh/docs/building-blocks/model.md` 对应位置加中文行、string-id 示例和 env 条目，保持 EN/ZH 对齐。验证：`cd docs && npm test && npm run validate && npm run broken-links` 通过

## 3. 集成验证

- [x] 3.1 运行 OpenAI 模块现有测试确认无回归：`mvn -T1C -pl agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai -am -Dtest='OpenAIChatModelTest,OpenAIClientTest,OpenAIResponseParserTest,OpenAIStreamingToolCallTest,OpenAIStreamTerminationTest,OpenAIChatModelStreamingRetryTest,OpenAIModelProviderTest,KimiModelProviderTest,DeepSeekModelProviderTest' test`
- [x] 3.2 格式检查：`mvn -T1C -pl agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai -am spotless:check`
- [x] 3.3 全量构建：`mvn -B -T1C clean verify`（跨模块 SPI 变更需全量）— 唯一失败为无关 durable-http RemoteSubagentAdapterTest 已知 flake，xAI 相关模块全绿

## 4. Live smoke 验证门槛

- [x] 4.1 对真实 `https://api.x.ai/v1/chat/completions` 执行三项验证（需用户授权和 XAI_API_KEY）— 无可用密钥，已在 design.md「验证缺口」节明确标记三项乐观假设未经证实：(a) 单独 response_format=json_schema；(b) json_schema + tools 同时存在；(c) named tool_choice `{"type":"function","function":{"name":"..."}}`。记录实际响应形状（reasoning_content、usage 字段名、stream_options.include_usage 接受情况）。若任一失败，调整 nativeStructuredOutput 或 supportsToolChoiceSpecific 并补回归测试。若无法执行 live smoke，在 design.md 明确标记验证缺口，不得将 REST 兼容性写成已证实事实。

## Workflow follow-up

- Archive the change after review requirements are satisfied and live smoke 门槛通过（或缺口已明确标记）。
