# Tasks

> **Prerequisite**: Start implementation on a clean feature branch or worktree based on `main` (`7078e2329`) — do not implement on the dirty `feat/durable-saa` working tree.

## 1. Formatter 实现与单测

- [x] 1.1 在 `agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai/src/main/java/io/agentscope/extensions/model/openai/compat/siliconflow/SiliconFlowFormatter.java` 新建继承 `OpenAIChatFormatter` 的兼容 Formatter：覆写 `supportsStrict()` 返回 `false`；覆写 `convertMessage(Msg, boolean)` 委托 `super` 后将 `ASSISTANT` 轮次全部非空 `ThinkingBlock` 用 `"\n"` 拼接写入 `reasoning_content`（无非空思考内容时不补写）；覆写 `applyMaxTokens(...)`，仅设 `maxCompletionTokens` 时映射为 `max_tokens` 并清空 `max_completion_tokens`，两者同时存在时保留 `max_tokens` 并清空 `max_completion_tokens`。验证：`mvn -T1C -pl agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai -am test-compile` 编译通过。
- [x] 1.2 在同模块 test 目录 `compat/siliconflow/SiliconFlowFormatterTest.java` 新增单元测试，覆盖：`strict` 省略、多块/单块/空/无思考内容 `reasoning_content` 回放及 `tool_calls` 保留、仅 `maxCompletionTokens` / 仅 `maxTokens` / 两者同时设置三种情况、`thinking_budget` 与 `reasoning_effort` 透传。验证：`mvn -T1C -pl agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai -am -Dtest=SiliconFlowFormatterTest -Dsurefire.failIfNoSpecifiedTests=false test` 通过且确认该测试类已执行。

## 2. Provider 实现、SPI 注册与离线测试

- [x] 2.1 在 `agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai/src/main/java/io/agentscope/extensions/model/openai/compat/siliconflow/SiliconFlowModelProvider.java` 实现 `ModelProvider`：`providerId = "siliconflow"`，前缀 `siliconflow:`，`DEFAULT_BASE_URL = "https://api.siliconflow.cn/v1"`，提供包内可注入 `Function<String, String> env` 的 `create` 重载与 `resolveApiKey(...)`；密钥优先级 `context.apiKey` > `SILICONFLOW_API_KEY`（**不做前缀校验**，缺失抛含 `SILICONFLOW_API_KEY` 的 `IllegalStateException`）；端点优先级 `context.baseUrl` > `SILICONFLOW_BASE_URL` > 国内默认；`stream` 默认 `true`；`enableThinking` 映射为顶层布尔 `enable_thinking` 并通过 `GenerateOptions.mergeOptions(userOptions, siliconFlowDefaults)` 保证调用方优先；默认使用 `new SiliconFlowFormatter()` 且可被 context `Formatter` 覆盖；保守默认 `nativeStructuredOutput(false)` 与 `supportsToolChoiceSpecific(false)`；复用 `applyAdvancedOptions`。验证：`mvn -T1C -pl agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai -am test-compile` 编译通过。
- [x] 2.2 在 `agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai/src/main/resources/META-INF/services/io.agentscope.core.model.spi.ModelProvider` 追加 `io.agentscope.extensions.model.openai.compat.siliconflow.SiliconFlowModelProvider`。验证：测试断言 `ModelRegistry.canResolve("siliconflow:deepseek-ai/DeepSeek-V4-Flash")` 为 `true`。
- [x] 2.3 在同模块 test 目录 `compat/siliconflow/SiliconFlowModelProviderTest.java` 新增离线测试（fake `HttpTransport` 捕获请求 JSON + 模拟 SSE，不改真实进程环境变量），覆盖：`supports` 正反例（含带 `/` 命名空间、空/纯空白后缀、其他前缀）；`pk-` 与 `sk-` 密钥原样透传为 `Authorization: Bearer`；`SILICONFLOW_API_KEY` 回退、context 覆盖及缺失报错；`baseUrl` 优先级（context > `SILICONFLOW_BASE_URL` > 国内默认，含国际站 `https://api.siliconflow.com/v1` 及 `endpointPath` 覆盖）；`stream` 默认 `true` 与 `false` 覆盖；`enableThinking` true/false/unset/调用方覆盖；端到端验证 `SiliconFlowFormatter` 已接线（`strict` 省略、多思考块拼接、`maxCompletionTokens -> max_tokens`）及自定义 `Formatter` 覆盖；保守能力默认值 `false` 及 context option 开启 `true`；非流式与流式 SSE 解析（`reasoning_content`、`content`、分片 `tool_calls`、`stream_options.include_usage=true`、纯 usage 尾块吸收、无 usage 返回 null）；多轮 `tool` 结果回放（`tool_call_id`）；HTTP 429 错误与 Reactor 取消传播；`ModelRegistry` SPI 解析；`contextWindowSize` 自动解析（`deepseek-ai/DeepSeek-V4-Flash` -> `1000000`、`Qwen/Qwen3-32B` -> `131072`、未知模型 -> `0`、显式 option 覆盖）。验证：`mvn -T1C -pl agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai -am -Dtest=SiliconFlowModelProviderTest -Dsurefire.failIfNoSpecifiedTests=false test` 通过且确认该测试类已执行。

## 3. 中英文文档更新（`docs/dev/`）

- [x] 3.1 新增 `docs/dev/en/integration/model/siliconflow.md` 和 `docs/dev/zh/integration/model/siliconflow.md`（包含正确 `en_link`/`zh_link` frontmatter、依赖说明、`siliconflow:<model>` 示例、`SILICONFLOW_API_KEY` 且明确说明同时支持 `pk-` 与 `sk-`、国内默认端点与国际站 `SILICONFLOW_BASE_URL`/`baseUrl` 覆盖、`enableThinking`/`thinkingBudget`/`reasoningEffort`、默认 Formatter 行为及 `DeepSeekFormatter` 覆盖方式、保守能力开关 opt-in、以及明确 out-of-scope 说明）。验证：两份文档存在且中英文结构/内容对齐。
- [x] 3.2 增量更新 `docs/dev/{en,zh}/integration/model/index.md`、`docs/dev/{en,zh}/integration/overview.md`、`docs/dev/{en,zh}/docs/building-blocks/model.md`（字符串 model id 示例与环境变量列表）以及 `docs/docs.json`（仅更新 `dev` EN/ZH 的 `Model Providers` 导航组）。验证：`cd docs && npm test && npm run validate && npm run broken-links` 全部通过。

## 4. 集成验证与可选真实端点冒烟

- [x] 4.1 运行 OpenAI 模型扩展模块全量测试与格式检查。验证：`mvn -T1C -pl agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai -am test` 和 `mvn -T1C -pl agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai -am spotless:check` 均通过。
- [x] 4.2 运行全量构建验证（涉及 SPI 与用户可见行为变更）。验证：`mvn -B -T1C clean verify` 及 `cd docs && npm test` 通过（如有无关模块既知 flake 须在结果中如实记录）。
- [x] 4.3 审查完整 diff（`git status` / `git diff`），确认严格满足纯增量边界：无 `agentscope-core`、BOM、distribution、共享 OpenAI DTO/converter/parser 改动，无无关文件或密钥泄漏。
- [x] 4.4 可选 live smoke（仅在用户提供并授权真实 `pk-` `SILICONFLOW_API_KEY` 时执行）：针对 `https://api.siliconflow.cn/v1` 实测 `pk-` 鉴权、`enable_thinking`、`reasoning_content` 流式 delta、`stream_options.include_usage`、`max_tokens` 与无 `strict` 工具调用；若无可用密钥，必须在 apply 汇总中明确记录未执行的线上验证缺口，不得将线上兼容性写成已证实。

## Workflow follow-up

- 在实现验证与审查完成后，按用户指令归档该 OpenSpec change（`openspec-archive-change`）。
- 若未执行真实 `pk-` Key 冒烟测试，在 PR 描述与归档说明中保留验证缺口记录。

## Verification & PR Status

- **PR**: `agentscope-ai/agentscope-java#5130` (`Acerola-1:feat/siliconflow-provider`, commit `456eef6ed`, base `main` `7078e2329`, reviewer `@jujn`).
- **GPT Review Fixes (2× P3)**:
  - Fixed Unicode whitespace-only handling (e.g. `\u3000`) in `SiliconFlowModelProvider` using `stripToNull` (`isBlank()` + `strip()`).
  - Clarified `SiliconFlowModelProvider.create(...)` (`IllegalStateException`) vs. `ModelRegistry.resolve(...)` (`IllegalArgumentException` wrapping `IllegalStateException`) in `specs/siliconflow-model-provider/spec.md` and added regression tests.
- **Offline & Docs Checks**:
  - `SiliconFlowFormatterTest` (10/10) and `SiliconFlowModelProviderTest` (32/32) passed (0 failures, 0 errors, 0 skipped).
  - `mvn -T1C -pl agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai -am spotless:check` and `test` passed (`725` run, `0` failures, `0` errors, `11` pre-existing skipped).
  - `mvn -B -T4 clean verify` (full reactor, before the small Unicode-blank P3 follow-up) succeeded across all modules; an earlier `-T1C` run hit a 10s timeout flake in unrelated `AnthropicChatModelCacheControlTest.customFormatterStillCallsBothPublicHooks` (passed on rerun and in `-T4`).
  - Docs: `npm test` (26/26), `check-docs.mjs` (2899 pages, 1086 redirects), `mint validate`, and `mint broken-links` all passed.
- **Live Smoke (Task 4.4)**:
  - Verified against `https://api.siliconflow.cn/v1` with a real `pk-` key (passed via env var only, never stored or logged).
  - `/v1/models?type=text`: HTTP 200 (74 models).
  - Both `Qwen/Qwen3-8B` and `deepseek-ai/DeepSeek-V4-Flash` passed streaming `enable_thinking=true` (`maxCompletionTokens=512 -> max_tokens`, `thinkingBudget=256`, `reasoning_content` deltas, non-null `usage`), streaming `enable_thinking=false`, tool calling with `strict=true` omitted + multi-round replay (thinking on and off), and non-streaming `stream=false`.
