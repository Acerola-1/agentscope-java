---
document_version: "1.0"
data_updated_at: "2026-12-01"
source: "社区用户群内反馈（2026-12-01 转发）"
repo_ref: "agentscope-java f8930aa49（引用文件与 upstream/main 比对无差异，2026-12-01）"
scope: "Harness 上下文组装与前缀缓存命中问题：反馈归纳 + 代码事实核对 + 待评估问题"
---

# Harness 上下文组装导致前缀缓存失效问题 — 反馈汇总

## 1. 摘要

2026-12-01 有社区用户在群内反馈：AgentScope Java Harness 的上下文组装方式使模型服务端的前缀缓存（prefix caching）几乎每轮失效，首 token 延迟（TTFT）随对话轮数增长。反馈涉及三个机制：工作区材料块每轮重生成且位置后移、todo 状态变化改写历史工具结果、工具结果裁剪改写历史。反馈者在 2.0.5 与 2.1 beta 上均观察到该现象，并在 2.1 上做了单点修改（知识块移入 SYSTEM 消息）后测得整任务耗时下降 41.6%。三个机制在当前 main 分支代码中均存在（见 §4 代码事实）。反馈者的性能数字为外部测量，本仓库未独立复现。

## 2. 来源与口径

- 反馈者：社区群用户（非本仓库贡献者身份未知），2026-12-01 群内消息，原文见附录 A。
- 反馈者测试版本：2.0.5 与 2.1 beta；其修改实验在 2.1 上进行。
- 本文档区分三类内容并分别标注：
  - **反馈者声称**：来自群消息的描述与测量，未独立验证；
  - **代码事实**：在当前仓库代码中直接观察到的行为，附 path:line；
  - **机制推断**：基于前缀缓存公开工作原理的解释性说明。
- 代码事实核对基线：本地检出 f8930aa49（feat/gemini-interactions），所引用文件与 upstream/main 逐一比对无差异（2026-12-01）。

## 3. 技术背景（公开行业事实）

- 模型推理分两阶段：prefill（并行处理全部输入 token，生成 KV cache，决定 TTFT）与 decode（逐 token 生成）。
- 前缀缓存是业界推理服务的常见优化：请求与先前请求的公共前缀逐字节相同时，复用已计算的 KV，仅计算新增部分。OpenAI、DeepSeek、Gemini 为服务端自动前缀匹配；vLLM、SGLang 等推理引擎提供 automatic prefix caching；Anthropic 需显式 `cache_control` 标记，但同样要求标记前内容逐字节稳定。
- 该能力对框架侧无 API 适配要求；其生效前提是请求前缀稳定、历史只追加不修改。请求中段任何字节变化（含内容不变但位置移动）会使该位置之后的缓存全部失效。
- Agent 循环每轮重发全部历史，因此上下文组装是否"前缀稳定"直接决定每轮 prefill 成本是增量还是接近全量。

## 4. 反馈涉及的三个机制

### 4.1 工作区材料块每轮重生成、固定排末尾

**反馈者声称**：`HarnessContextBuilder.layout()` 把 `workspace_materials` 固定排在末尾；组装前把上一轮该消息从历史过滤掉再重新生成；每轮材料位置后移，从该位置往后全部重新 prefill。实测请求体首差位置落在上一轮 `<HARNESS_CONTEXT>` 处（24,851 / 50,379 字符）。

**代码事实**（当前 main）：
- `layout()` 将 `workspace_materials` 类消息归入 references，追加在 deliveries、state 之后，即消息列表末尾（`agentscope-harness/src/main/java/io/agentscope/harness/agent/context/HarnessContextBuilder.java:586,591-593`）。
- 材料每轮重新收集生成：读 AGENTS.md、MEMORY.md、KNOWLEDGE.md、目录清单等并注册为 ContextItem（`agentscope-harness/src/main/java/io/agentscope/harness/agent/middleware/WorkspaceContextMiddleware.java:233-291`）；其中 `workspace:knowledge` 为普通 ContextItem，非 SYSTEM 放置（同文件 :288）。
- 投影消息为 synthetic 且不进入持久历史，每轮请求时重新生成（`agentscope-core/src/main/java/io/agentscope/core/message/Msg.java:588-596` `isRequestProjection`）。
- state 段包含每轮解析的当前日期文本（`WorkspaceContextMiddleware.java:590-599`），同样位于对话历史之后。

**机制推断**：上一轮请求为 `[system][历史N][材料N]`，本轮为 `[system][历史N][新增消息][材料N+1]`，公共前缀终止于上一轮材料块起点；材料块（反馈者场景约 1.2 万字符）即使内容不变，因位置后移每轮重新 prefill。反馈者的首差位置测量与此推断一致。

### 4.2 todo 状态变化改写历史工具结果

**反馈者声称**："todowrite 居然会改写历史上下文"，状态改变同样触发缓存失效。

**代码事实**（当前 main）：
- `TaskContextProjection.project()` 在 todo revision 变化后，将历史中所有非最新 revision 的 `todo_write` 完整工具结果改写为短回执文本（"Todo update recorded at revision X; use the current task state..."），通过 `message.withContent()` 替换原内容（`agentscope-core/src/main/java/io/agentscope/core/middleware/TaskContextProjection.java:90-119`）。
- 同时在末尾追加 synthetic 的 `<TASK_STATE>` 消息（同文件 :121-156）。
- 该类 javadoc 标注 "Pure, transient projection. Never appends reminders to durable conversation history."（同文件 :31）：改写是请求时的瞬态投影，不落持久历史；但发送给模型的请求字节在历史中段发生变化。

**机制推断**：改写发生在对话历史中段（旧工具结果所在位置），缓存自该处断裂，其后全部历史重新 prefill；影响范围大于 4.1 的末尾块。该设计以缩减历史 token 为目的（回执替换完整 todo 列表），与前缀缓存友好性存在权衡，属设计取舍而非实现疏漏的可能性存在，见 §6。

### 4.3 工具结果裁剪（eviction）改写历史

**反馈者声称**：工具返回值裁剪同样导致 prefill 失效。

**代码事实**（当前 main）：
- `ToolResultEvictionMiddleware.prepare()` 将旧的大工具结果替换（内容卸载到文件系统），并将改写后的历史写回持久状态 `state.contextMutable()`（`agentscope-harness/src/main/java/io/agentscope/harness/agent/middleware/ToolResultEvictionMiddleware.java:102-114`）。

**机制推断**：与 4.2 同为历史中段字节变化；区别在于此改写同时落持久历史。

### 4.4 反馈者对压缩（compaction）的区分

**反馈者声称**：上下文压缩是可以接受的——一次性改变，成本可摊销；上述三个机制几乎每轮触发，缓存无法保持命中。

## 5. 反馈者的量化数据（外部测量，未独立复现）

修改内容：仅将 `workspace:knowledge`（KNOWLEDGE.md 3,278 字符 + 目录清单 8,568 字符）改为 SYSTEM 放置，其余不变；在 2.1 上修改。

| 指标 | 修改前 | 修改后 |
|---|---|---|
| 同一题 6 轮 TTFT（s） | 4.0 / 5.6 / 6.8 / 6.7 / 7.0 / 7.5 | 7.6 / 2.2 / 6.6 / 0.3 / 0.4 / 0.6 |
| 整题耗时（s） | 44.7 | 23.9 |
| 完整冷量任务耗时（s） | 829.6 | 484.7（−41.6%） |
| TTFT 占总耗时比例 | 75.9% | 49.0% |
| 请求体首差位置（字符） | 24,851 / 50,379 | 未提供 |

测量条件（模型、服务商、硬件、任务内容、"冷量任务"定义）反馈者未提供。修改后首轮 TTFT 上升（4.0→7.6s）与"SYSTEM 前缀首轮全量 prefill、后续轮次命中"的机制推断一致。

## 6. 未验证项与待确认差异

1. 反馈者版本为 2.0.5 / 2.1 beta；本文代码事实基于当前 main。三个机制在 main 上均存在，但各版本间行为细节（如 layout 顺序、投影过滤方式）未逐版本比对。
2. 全部性能数字为反馈者单方测量，本仓库无对应基准测试，未复现。
3. 测量环境（模型/服务商/任务）未知，数字的可迁移性无法评估。
4. 4.2 的改写行为有明确设计意图标注（瞬态投影、缩减历史 token），其是否应视为缺陷、还是缓存友好性与 token 成本之间的既有权衡，需设计层面确认。
5. `ContextItem.Placement.SYSTEM` 放置能力已存在（`agentscope-harness/src/main/java/io/agentscope/harness/agent/context/ContextSelectionPolicy.java:30-32` 对 SYSTEM 放置有独立处理）；知识块移入 SYSTEM 的语义影响（如与 eviction 选择策略、system 编译逻辑的交互）未评估。

## 7. 评估时可关注的问题（开放问题，非结论）

1. 稳定内容（知识、规则类材料）是否应进入字节稳定的 SYSTEM 前缀，变动内容（日期、会话状态）保留在尾部？现有 layout 注释为 "Stable layout: system, skills, conversation, pending deliveries, state, references"（`HarnessContextBuilder.java:540`），"stable" 的实际含义与缓存友好性的关系值得对齐。
2. todo 历史回执化（4.2）与工具结果裁剪（4.3）的"改写式"更新，是否存在"追加式"或"缓存断点对齐"的替代设计？各自的 token 成本与缓存收益如何量化？
3. 是否需要在仓库内建立 TTFT / 前缀缓存命中的可复现基准，以便评估此类反馈与后续改动？
4. 该反馈是否立 issue 跟踪、归属哪个模块（现象涉及 agentscope-harness 的 context/middleware 与 agentscope-core 的 TaskContextProjection），由评估方决定。

## 附录 A：群消息原文（2026-12-01 转发，逐字保留）

> @Acerola 码： HarnessContextBuilder.layout()  把  workspace_materials  固定排在末尾；组装前又把上一轮的该消息从历史过滤掉再重新生成。于是每轮材料位置后移，从该位置往后全部重新 prefill。实测请求体首差位置正好落在上一轮  <HARNESS_CONTEXT>  处（24,851 / 50,379）。
>
> 量化验证：把  workspace:knowledge （KNOWLEDGE.md 3,278 字符 + 目录清单 8,568 字符）改为 SYSTEM 放置后，同一题 6 轮 TTFT 从 4.0/5.6/6.8/6.7/7.0/7.5s 变为 7.6/2.2/6.6/0.3/0.4/0.6s，整题 44.7s → 23.9s；完整冷量任务 829.6s → 484.7s（-41.6%），TTFT 占比 75.9% → 49.0%。我用的是2.1bate那个版本,2.0.5应该也是同样问题，我在2.0.5同样问题，我切了2.1没有改善，所以在2.1优化的,还有todo write状态改变也会触发这个问题,有三个问题对prefill致命打击，1 知识模块。2 todowrite居然会改写历史上下文。3 工具返回值裁剪。上下文压缩是可以接受的改变一次性的。其他都会导致prefill失效。
