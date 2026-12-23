# Proposal

## Why

Harness 在准备每次模型请求时，按消息和工具 Schema 的本地估算判断是否需要压缩。长会话里，即使模型已报告上次实际用量，历史内容的估算偏差仍会延续，可能让压缩过晚或过早触发。

## What Changes

- 在默认 Harness 推理路径中，使用最近一次可核验的单次模型调用用量，估算未被它覆盖的新增内容。每次成功调用都可替换旧样本。
- 让完整候选请求的压缩判断、最终预算校验和 ContextManifest 使用一致的计算规则。只对匹配的前缀复用数值，裁剪后的候选重新判断资格。
- 缺少可信用量、请求改写、工具或模型变化时，按现有规则完整估算。保持自定义估算器的行为。
- 用离线模型和固定输入验证误差、压缩边界、隔离及开销。将指纹核验成本计入性能评估。

## Capabilities

### New Capabilities

- `harness-context-token-estimation` 覆盖推理请求用量的采集、匹配、增量估算、失效回退与决策一致性。

### Modified Capabilities

无。当前项目没有已归档的相关能力规格。

## Impact

- 目标为 AgentScope Java 的 `agentscope-harness`，基于 `upstream/main@eac76b3fc`，执行目录为 `/Users/acerola/Documents/ChatGPT/agentscope-java`。原仓库的 `feat/durable-saa` 有未完成工作，请保留原状。
- 现有阈值、输出预留和溢出恢复策略不变。估值变动可能改变触发压缩的轮次，需同步中英文开发文档。
- 保持 `Model`、`ContextPolicy`、事件及持久化格式兼容。无需额外模型请求、Tokenizer、依赖或配置。本次独立于 #4831 第 10 项的 Model API、#4952 诊断及 #4803 字符权重调整。
