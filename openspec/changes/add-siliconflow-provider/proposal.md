# Proposal

## Why

硅基流动（SiliconFlow）是国内广泛使用的 OpenAI 兼容多模型托管平台，且在 2026 年 12 月密钥体系升级后开始签发新版 `pk-` 前缀 API Key（与存量 `sk-` 并存过渡，参考同生态 `agentscope-ai/QwenPaw` Issue #9253 / PR #9269）。当前 `agentscope-java`（基线 `main` `7078e2329`，已包含 `DeepSeek`、`GLM`、`Kimi`、`MiniMax`、`xAI` `#4600` 以及分支中的 `Volcengine Ark`）尚无 `siliconflow:` 内置 `ModelProvider`，用户必须手写 `OpenAIChatModel.builder().baseUrl(...)` 和 `additionalBodyParam("enable_thinking", ...)` 才能接入。

说明：Python 主仓库 `agentscope-ai/agentscope` 目前尚未内置独立的 `SiliconFlowChatModel` / `SiliconFlowCredential`；同组织 `agentscope-ai/QwenPaw` 已内置极薄的 `SiliconFlowProvider(OpenAIProvider)`（零 wire 协议覆写、不硬编码预设模型列表、同时放行 `pk-` 与 `sk-`）。本次在 Java 侧新增纯增量的 `siliconflow:` 一等入口，为用户提供开箱即用体验。

## What Changes

- 在现有 `agentscope-extensions-model-openai` 模块内新增 `io.agentscope.extensions.model.openai.compat.siliconflow.SiliconFlowModelProvider`（`providerId = "siliconflow"`，前缀 `siliconflow:`），通过 Java `ServiceLoader` 注册到 `META-INF/services/io.agentscope.core.model.spi.ModelProvider`：
  - 鉴权：`ModelCreationContext.apiKey` 优先，回退环境变量 `SILICONFLOW_API_KEY`（提供包内可注入 `Function<String, String>` 重载用于无侵入单测）；**不做密钥前缀校验**，同时兼容新版 `pk-` 与旧版 `sk-`；缺失时抛出 `IllegalStateException` 并明确指出 `SILICONFLOW_API_KEY`。
  - 端点：`ModelCreationContext.baseUrl` > 环境变量 `SILICONFLOW_BASE_URL` > 默认国内站 `https://api.siliconflow.cn/v1`（国际站 `https://api.siliconflow.com/v1` 通过 `SILICONFLOW_BASE_URL` 或 `context.baseUrl` 覆盖）；支持 `endpointPath` 覆盖；`stream` 默认 `true`。
  - 思考模式：`ModelCreationContext.enableThinking(true/false)` 映射为顶层请求体参数 `enable_thinking`（boolean），未设置时省略；通过 `GenerateOptions.mergeOptions(userOptions, siliconFlowDefaults)` 保证调用方显式 `additionalBodyParam("enable_thinking", ...)` 优先。`thinking_budget` 与 `reasoning_effort` 复用现有 `OpenAIChatFormatter` 透传。
  - 能力默认值：保守设置 `nativeStructuredOutput(false)` 和 `supportsToolChoiceSpecific(false)`（聚合平台托管异构模型且无默认 CI 线上回归），允许调用方通过 `ModelCreationContext` 选项显式开启。
  - 上下文窗口：不硬编码静态模型表，复用 `OpenAIChatModel.Builder.build()` -> `ModelContextWindows.resolve(modelName, OPENAI)`（已按 `/` 自动剥离命名空间并在全厂商表查找，如 `deepseek-ai/DeepSeek-V4-Flash`、`Qwen/Qwen3-32B`、`zai-org/GLM-5.2`），未知模型回退 `0` 且支持 `contextWindowSize` 显式覆盖。
- 新增最简 `SiliconFlowFormatter extends OpenAIChatFormatter`（仅 3 项低风险、模型无关的通用规则，不按模型名写特判分支，不改共享类，支持通过 `ModelCreationContext` 传入自定义 `Formatter` 如 `DeepSeekFormatter` 覆盖）：
  1. `supportsStrict()` 返回 `false`（省略工具定义中的 `strict` 字段，避免托管开源模型 HTTP 400）。
  2. 覆写 `convertMessage`：委托 `super` 后，对 `ASSISTANT` 轮次将全部非空 `ThinkingBlock` 按 `\n` 拼接写入 `reasoning_content`（对齐 `VolcengineFormatter`；无非空思考内容时不凭空补写）。
  3. 覆写 `applyMaxTokens`：当调用方仅设置 `maxCompletionTokens` 且未设置 `maxTokens` 时，回退映射为 `max_tokens` 并清空 `max_completion_tokens`（对齐硅基流动文档仅声明 `max_tokens` 的契约及 `GLMFormatter` 做法；两者同时设置时保留 `max_tokens` 并清空 `max_completion_tokens`）。
- 新增离线单元测试 `SiliconFlowFormatterTest` 与 `SiliconFlowModelProviderTest`（fake `HttpTransport` 捕获请求 JSON + 模拟 SSE，零网络依赖）。
- 新增中英文集成文档 `docs/dev/{en,zh}/integration/model/siliconflow.md`，并在 `docs/dev/{en,zh}/integration/model/index.md`、`docs/dev/{en,zh}/integration/overview.md`、`docs/dev/{en,zh}/docs/building-blocks/model.md` 与 `docs/docs.json`（dev EN/ZH 导航）追加增量条目。

Out of scope（显式排除）：
- 不新增 Maven 模块、不改 BOM/distribution/shade、不改 `agentscope-core`、不改共享 OpenAI DTO/converter/parser。
- 不新增 `SiliconFlowCredential`（遵循 `#2269` 先例）与独立 Spring Boot Starter。
- 不内置静态模型目录、不实现 `/v1/models` 模型发现、不做按模型名前缀的自动 Formatter 分发。
- 暂不新增 `SiliconFlowMultiAgentFormatter`（多智能体场景可通过 `ModelCreationContext` 传入 `OpenAIMultiAgentFormatter` / `DeepSeekMultiAgentFormatter`）。

## Capabilities

### New Capabilities
- `siliconflow-model-provider`: 通过 OpenAI 兼容 SPI 提供 `siliconflow:<model>` 一等模型解析与请求适配能力，涵盖无前缀限制鉴权（兼容 `pk-`/`sk-`）、国内默认端点与国际/自定义覆盖、`enable_thinking` 映射、最小化兼容 Formatter、保守能力默认值、自动上下文窗口解析及离线测试验证。

### Modified Capabilities
<!-- openspec/specs/ 为空；无现有 capability 需求变更。 -->

## Impact

- **代码**：仅 `agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai` 模块（新增 2 个主类、1 行 SPI 注册、2 个测试类）。
- **文档**：新增 `docs/dev/{en,zh}/integration/model/siliconflow.md`，增量更新 `docs/dev/{en,zh}/integration/model/index.md`、`docs/dev/{en,zh}/integration/overview.md`、`docs/dev/{en,zh}/docs/building-blocks/model.md` 与 `docs/docs.json`。
- **依赖与公开 API**：零新依赖；纯增量 SPI 能力（`ModelRegistry.resolve("siliconflow:<model>")`），不破坏现有构建器、接口或序列化状态。
- **基线**：`main` `7078e2329`（2026-12-23）。
