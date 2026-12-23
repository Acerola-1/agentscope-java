# Design

## Context

本变更对应 Issue #4538 的 **PR 2**，基于 `main`（`aeeb3fd18`）。动机与实测归因见 [proposal.md](proposal.md)，行为契约见 [spec.md](specs/core/immutable-todo-write-receipt/spec.md)。

关联 PR 关系：
- PR 1（#4541）：`workspace:knowledge` 前移到持久对话前。
- **PR 2（本变更）**：消除 `todo_write` 历史中段改写。
- PR 3（`fix/harness-explicit-cache-control`）：`HarnessContextBuilder.layout()` 为尾部投影（含 `todo_state`）标记 `MessageMetadataKeys.CACHE_CONTROL = false`，并让各模型 Formatter 将显式缓存断点放到最后一条持久消息上。
- PR 4（#4540）：工具 schema 确定性排序。
- PR 5：高水位触发的聚合工具结果裁剪。

## Goals / Non-Goals

**Goals:**
- 使 `todo_write` 对话历史在多轮推理中**严格只追加、零中段字节改写**，同时保持上下文窗口不膨胀。
- 正常轮次不往消息尾部重复投影 `<TASK_STATE>`，与 PR 3 显式断点完美协同。
- 为压缩、卸载、截断及外部状态修改保留完整 `<TASK_STATE>` 自动兜底重建能力。
- 通过保持 `TodoTools.todoWrite()` 返回渲染清单来维护 Java 侧兼容。

**Non-Goals:**
- 不修改 `AgentState` / `TaskContextState` 持久化 JSON schema。
- 不修改 `todo_write` 工具入参 schema（仍保持全量替换语义 `todos: List<TodoItem>`）。
- 不在本 PR 中调整 `ConversationCompactor.pruneToolResults()` 或 `HarnessContextBuilder` 布局（分别由 PR 5 和 PR 1/PR 3 负责）。

## Decisions

### D1：为什么选择 2C（`receiptNoTail`），而不是 `baseline`、2A 或 2B

在隔离工作树中针对 **`qwen4-max`**（旗舰模型）和 **`deepseek-v4.1-flash-1017`**（高性价比模型）跑了 `heavy-audit`（6 模块重审计，36 个事实，每轮读 ~15KB 文件，每组 3 轮）和 `large-list-12`（12 项大清单、13 次 `todo_write`、38 轮调用，每组 2 轮；其中 `qwen4-max` `large-list-12` `receipt` 因网关 HTTP/2 断连留 1 组完整样本），完整分析见外部报告 `/Users/acerola/agentscope-3/docs/prefill-cache/round2-eval/evaluation-report.md`（以下均为剔除冷启动 `seq 1` 后 `seq >= 2` 有效复用轮次汇总）：

| 场景 & 模型 | 方案 | 命中率 | 均未缓存 tok / run (vs baseline) | 有效输入成本/run (@0.1x / @0.2x) | 峰值上下文 | 事实正确率 / 冗余写 |
|---|---|---:|---:|---:|---:|---|
| `heavy-audit`<br>`deepseek-v4.1-flash-1017` | `baseline`<br>2A (`keepFull`)<br>2B (`receipt`)<br>**2C (`receiptNoTail`)** | 89.00%<br>94.13%<br>93.26%<br>**94.32%** | 45,373<br>26,485 (-41.6%)<br>30,419 (-33.0%)<br>**26,028 (-42.6%)** | 82,066 / 118,760<br>**68,951** / **111,417**<br>72,535 / 114,651<br>69,237 / 112,445 | 28,907<br>28,436<br>28,825<br>28,538 | 36/36 · 0<br>36/36 · 0<br>36/36 · 0<br>**36/36 · 0** |
| `heavy-audit`<br>`qwen4-max` | `baseline`<br>2A (`keepFull`)<br>2B (`receipt`)<br>**2C (`receiptNoTail`)** | 89.44%<br>93.86%<br>92.44%<br>**93.92%** | 48,335<br>28,643 (-40.7%)<br>34,823 (-28.0%)<br>**26,889 (-44.4%)** | 89,252 / 130,170<br>72,419 / 116,195<br>77,413 / 120,003<br>**68,395** / **109,901** | 28,639<br>30,508<br>29,115<br>**28,085** | 36/36 · 0<br>36/36 · 0<br>36/36 · 0<br>**36/36 · 0** |
| `large-list-12`<br>`deepseek-v4.1-flash-1017` | `baseline`<br>2A (`keepFull`)<br>2B (`receipt`)<br>**2C (`receiptNoTail`)** | 93.57%<br>95.66%<br>93.49%<br>**95.79%** | 33,859<br>26,064 (-23.0%)<br>34,051 (+0.6%)<br>**22,562 (-33.4%)** | 83,158 / 132,457<br>83,472 / 140,880 (+6.4%)<br>82,979 / 131,907<br>**73,870** / **125,179** | 21,180<br>25,490<br>20,857<br>21,822 | 24/24 · 0<br>24/24 · 0<br>24/24 · 0<br>**24/24 · 0** |
| `large-list-12`<br>`qwen4-max` | `baseline`<br>2A (`keepFull`)<br>2B (`receipt`)<br>**2C (`receiptNoTail`)** | 93.10%<br>**95.18%**<br>92.70%<br>95.14% | 36,120<br>28,760 (-20.4%)<br>39,299 (+8.8%)<br>**25,352 (-29.8%)** | 84,862 / 133,605<br>85,489 / 142,219 (+6.4%)<br>89,168 / 139,037<br>**74,978** / **124,603** | 21,147<br>25,158<br>21,783<br>21,293 | 24/24 · 0<br>24/24 · 0<br>24/24 · 0<br>**24/24 · 0** |

结论对比：
- **淘汰 2B**：每轮在尾部重复发送未缓存的 `<TASK_STATE>`，在 `large-list-12` 上比 `baseline` 更耗 token（`+0.6%` 到 `+8.8%` 未缓存），且与 PR 3 尾部 `CACHE_CONTROL = false` 叠加后永远吃不到显式缓存。
- **2A vs 2C**：2A 胜在完全不改 `TodoTools` 返回格式，但在 `large-list-12` 因历史堆叠 13 份完整 Markdown 导致峰值窗口 `+4K` 且 0.2x 费用高 `+6.4%`；**2C 兼具 2A 的零尾部损耗与 2B 的紧凑历史窗口，全维度最优，且业界（DeepSeek Harness、Spring AI `TodoWriteTool`）已有成熟先例**。

### D2：`TodoTools` 回执格式与兼容层设计

- 新增静态方法 `TodoTools.receipt(long revision, List<Task> tasks)`：
  - `tasks.isEmpty()` → `"Todo list cleared (revision " + revision + ")."`
  - 否则统计 `open = tasks.stream().filter(t -> t.getState() != Task.State.COMPLETED).count()`，返回 `"Todo list updated (revision " + revision + "; " + open + " open)."`
- `TodoTools.write(...)` 返回 `ToolResultBlock.of(TextBlock.builder().text(receipt(ctx.getRevision(), rebuilt)).build(), Map.of("context.state_key", "tasksContext", "context.state_revision", ctx.getRevision(), "context.representation", "receipt")).withState(ToolResultState.SUCCESS)`。
- 保留 `TodoTools.render(List<Task>)` 供 `TaskContextProjection`（兜底 `<TASK_STATE>` 时）和 `TodoTools.todoWrite(...)` 使用。
- `TodoTools.todoWrite(List<TodoItem> todos, AgentState state)` 兼容入口：调用 `write(todos, state)`，若成功则返回 `render(state.getTasksContext().getTasks())`，若失败则返回 `write(...)` 的错误文本。这样既让 `@Tool todo_write` 对模型返回不可变短回执，又保持 Java 直接调用者的向后兼容。

### D3：`TaskContextProjection` 纯追加判定与配对 `ToolUseBlock` 完整性防线

1. **移除中段改写循环**：`TaskContextProjection.project()` 遍历 `input` 时，仅过滤掉旧的合成 `"todo_state"` 消息，**不再改写任何 `ToolResultBlock`**（即每条持久历史消息按原引用透传）。
2. **两阶段扫描可见性（`visible`）**：
   - 先收集 `input` 中所有满足 `ToolUseBlock` 为 `"todo_write"` 且 `tu.getInput() != null && tu.getInput().get("todos") instanceof List<?>` 的 `callId` 集合 `intactTodoCallIds`；
   - 再扫描 `ToolResultBlock`：
     - **新路径（`receipt`）**：`tracked(result)` && `result.getState() != ToolResultState.ERROR` && `"receipt".equals(meta.get("context.representation"))` && `meta.get("context.state_revision") instanceof Number rev && rev.longValue() == state.getRevision()` && 文本精确等于 `TodoTools.receipt(state.getRevision(), state.getTasks())` && `(result.getId() != null && intactTodoCallIds.contains(result.getId()))`。
     - **遗留兼容路径（`full`）**：保留原 `current(result, state, rendered)` 判定（`"full".equals(meta.get("context.representation"))` && revision 匹配 && 文本等于 `rendered`），确保从 v2.0/早期 v2.1 持久状态恢复的会话在尚未再次调用 `todo_write` 前也能平稳过渡。
3. **与 `ConversationCompactor.truncateArgs()` 交互**：核查 `ConversationCompactor.truncateToolUseBlock()`（`ConversationCompactor.java:1036-1041`），它只截断 `entry.getValue() instanceof String` 的参数，因此 `todos`（`List`）天然不会被 `truncateArgs()` 截断；即便外部自定义中间件或反序列化丢失/篡改了 `assistant` 的 `todos` 入参，上述 `intactTodoCallIds` 校验也会自动置 `visible = false` 并在尾部重建 `<TASK_STATE>`。

### D4：与 `HarnessContextBudgetTest` 及 `TaskReminderMiddleware` 的对齐

- `HarnessContextBudgetTest#tokenTailKeepsReceiptWhenRemovingItWouldIncreaseProjectedCost` 构造了一个带完整 `ToolUseBlock`（目前测试里 `toolCall("todo", "todo_write")` 传的是 `Map.of()` 空入参）与 `todoReceipt(...)` 的历史来测试“保留历史回执避免尾部重投影额外成本”。
  - 在 2C 下，`toolCall` 需传入真实 `todos`（例如 `Map.of("todos", List.of(Map.of("content", subject, "status", "pending")))`）以符合真实运行时配对契约；当移除 `todo_write` 工具对会使尾部重建出更大的 `<TASK_STATE>` 时，预算尾部保留逻辑依然成立并被验证。
- `TaskReminderMiddleware.GROUNDING` 与 `context-conventions.md` 更新文案：说明最新清单由最近的 `todo_write` 调用与回执维护，或在需要时以 `<TASK_STATE>` 投影呈现。

### D5：测试与 PR 交付方案

- 单元测试覆盖：`TodoToolsTest`、`TaskContextProjectionTest`、`HarnessContextBudgetTest`；
- 构建与格式校验：`mvn -T1C -pl agentscope-core,agentscope-harness -am spotless:apply`、`mvn -B -T1C clean verify`、以及 `cd docs && npm test && npm run validate && npm run broken-links`；
- 提 PR 时直接引用并附上 Round-2 实测对比数据（覆盖 `baseline` 原版基准、`2A`、`2B`、`2C` 在 `qwen4-max` 与 `deepseek-v4.1-flash-1017` 两个模型上的数据，无任何凭证信息）。

## Risks / Trade-offs

- **[模型工具返回值契约变更]** → 独立使用 `TodoTools`（不挂载 `TaskReminderMiddleware` 和 `HarnessContextBuilder`）时，模型调用 `todo_write` 仅收到短回执；但模型自己发出的 `assistant` `tool_calls` 中已包含完整 `todos` 参数，且 Java 调用入口 `todoWrite()` 仍保留完整文本渲染。
- **[单靠测试中的 `ToolResultBlock` 无配对 `ToolUseBlock`]** → 若某些历史测试仅构造了孤立的 `MsgRole.TOOL` 而没放配对 `assistant` `ToolUseBlock`，2C 会稳妥判定 `visible = false` 并附带 `<TASK_STATE>` 兜底（宁可多兜底也不让模型失明）；相关测试应构造真实配对消息或显式验证兜底行为。
- **[回滚成本]** → 本变更不修改持久存储格式与序列化字段，回滚只需 `git revert` 单次提交，无需任何数据迁移。
