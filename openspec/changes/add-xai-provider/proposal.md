# Proposal

## Why

Python upstream 已通过 xai_sdk gRPC 客户端支持 xAI/Grok 聊天（文本、流式、reasoning、工具调用、usage）。Java 侧 `XAICredential` 自 v2 合并以来一直是占位符（`getChatModelClass()` 抛异常），无 SPI provider、无集成文档。用户必须手动拼装 `OpenAIChatModel.builder().baseUrl(...)` 才能接入 xAI，缺少与 DeepSeek/Kimi/GLM 同等的开箱体验。调研确认 xAI REST 端点与 OpenAI Chat Completions 协议同构，现有 Java OpenAI 栈已覆盖全部聊天字段，只需补齐 provider 注册和默认配置。

注意：xAI 官方已将 Chat Completions 标为 deprecated，推荐 Responses API。本 change 有意选择最小兼容路线（Chat Completions），因为现有 Java OpenAI 栈完整覆盖该协议，且 Responses API 适配是独立工作。

## What Changes

- 新增 `XAIModelProvider`（`compat/xai` 包），实现 `ModelProvider` SPI，prefix `xai:`，env `XAI_API_KEY`，default baseUrl `https://api.x.ai/v1`。
- 复用 `OpenAIChatFormatter`，不新建 formatter。
- `nativeStructuredOutput=true`（乐观，需 live smoke 验证 json_schema 和 json_schema+tools）。
- `supportsToolChoiceSpecific`：官方默认地址 true，自定义 baseUrl 保守 false，advanced option 可覆盖。
- contextWindowSize 由现有 builder 通过 `ModelContextWindows.resolve(modelName, OPENAI)` 自动解析（ALL 表含 GROK），provider 不额外处理。
- SPI services 文件追加注册行。
- `docs/dev` EN/ZH `model.md`：provider 表加行、string-id 示例加 `xai:grok-4.7`、env 列表加 `XAI_API_KEY`。不新增 builder 示例段。
- 新增 `XAIModelProviderTest`：fake HttpTransport 离线验证请求捕获、流式/非流式、工具续轮、usage、错误、取消、SPI resolve、capability flags。
- Live smoke 作为 tracked 完成门槛（或明确标记验证缺口）。

## Capabilities

### New Capabilities

- `xai-model-provider`: xAI/Grok 模型通过 OpenAI 兼容 SPI 自动发现与创建，包含鉴权、默认端点、模型名解析、条件化 capability flags 和离线测试验收。

### Modified Capabilities

（无现有 spec 需修改。）

## Impact

- **代码**：仅 `agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai` 模块（新增 provider + test + SPI 行）。Core 零改动。
- **依赖**：无新依赖。
- **公开 API**：纯增量。`ModelRegistry.resolve("xai:grok-4.7")` 新可用；现有 builder/credential 行为不变。
- **文档**：`docs/dev/en/docs/building-blocks/model.md` 和 zh 对应文件行级更新。
- **兼容性**：XAICredential 序列化不变（不加字段）；`getChatModelClass()` 仍 throw（与 DeepSeek/Kimi 一致）。
