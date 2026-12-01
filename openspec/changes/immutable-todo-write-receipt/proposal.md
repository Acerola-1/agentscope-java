# Proposal

## Why

当前 `main`（`aeeb3fd18`）中，`TaskContextProjection.project()` 在每次 `todo_write` 推进任务 revision 后，会将对话历史中较早的 `full` `todo_write` 工具结果瞬态改写为短回执。由于现代 LLM 推理服务依赖逐字节一致的请求前缀命中 KV Cache，这一历史中段改写会导致其后的全部推理前缀失效，增加 TTFT 与未缓存输入成本（Issue #4538 PR 2）。

基于 Round-2 双模型（`qwen4-max`、`deepseek-v4.1-flash-1017`）在真实长步间负载（`heavy-audit`）与 12 项大清单（`large-list-12`）上的实测评估：
- `baseline`（现状）每趟发生 8–12 次中段缓存断裂；
- `2B`（短回执 + 每轮尾部重投影 `<TASK_STATE>`）在大清单下比现状更差（`large-list-12` 未缓存 `+0.6%` 至 `+8.8%`），且与 PR 3 显式 `cache_control` 尾部断点跳过相冲突；
- `2A`（保留历史完整清单不改写）在 `heavy-audit` 效果良好，但在 `large-list-12` 累积多份旧清单导致 0.2x 有效输入成本上升 `+6.4%`；
- **`2C`（首次即短回执 + 正常轮不追加尾部 `<TASK_STATE>` + 异常/压缩兜底重建）**在全部 4 组实测组合中全面最优：未缓存 prefill 削减 **29.8%–44.4%**，有效输入成本下降 **11.2%–23.4%（@0.1x）** / **5.3%–15.6%（@0.2x）**，峰值上下文不膨胀，且在两个模型共 10 次完整长任务运行中达到 **100% 准确率、0 报错、0 冗余 `todo_write`**。

## What Changes

- **BREAKING（工具消息文本契约）**：`@Tool` 方法 `TodoTools.write(...)` 首次即返回简洁且不可变的回执文本（`TodoTools.receipt(revision, tasks)` → `"Todo list updated (revision N; M open)."` 或清空时 `"Todo list cleared (revision N)."`），并附带 `context.state_key=tasksContext`、`context.state_revision=N`、`context.representation=receipt` 元数据，不再在工具结果文本中回显整份 Markdown 清单。
- 保留 `TodoTools.render(List<Task>)` 静态渲染工具，并保持兼容方法 `TodoTools.todoWrite(List<TodoItem>, AgentState)` 在成功时返回渲染清单（或错误文本）以维持现有 Java 调用方兼容。
- `TaskContextProjection.project()` 改为**纯只追加（append-only）**：彻底移除将历史旧 `full` `todo_write` 工具结果改写为 `receipt` 的分支。
- `TaskContextProjection.project()` 在判断最新状态是否已由历史消息可见（`visible`）时：
  - 支持新的 `"receipt"` 路径：要求存在最新 revision、状态非 `ERROR`、文本与 `TodoTools.receipt(revision, tasks)` 一致，且配对的 `assistant` `ToolUseBlock`（同 `id`、`name="todo_write"`、`input.get("todos") instanceof List<?>`）仍在当前输入消息列表中；
  - 兼容历史遗留的 `"full"` 路径（保障从 v2.0/早期 v2.1 持久状态恢复的会话继续平滑工作）；
  - 当 `visible == false`（如首次回执被压缩/截断/卸载、配对 `ToolUseBlock` 缺失或入参被改写、或外部调用推进了 `TaskContextState` revision）或启用了 `requirements` / `verifications` / `scope` 时，在尾部自动投影 `<TASK_STATE>`。
- 同步更新 `TaskReminderMiddleware.GROUNDING`、`context-conventions.md`、核心与 Harness 单测（`TodoToolsTest`、`TaskContextProjectionTest`、`HarnessContextBudgetTest`）以及 EN/ZH 文档（`harness/context.md`、`building-blocks/tool.md`）。

## Capabilities

### New Capabilities
- `core/immutable-todo-write-receipt`: 规定 `todo_write` 首次写入即生成不可变短回执、`TaskContextProjection` 不改写历史前缀、基于配对 `ToolUseBlock` 完整性的当前状态可见性判定，以及历史缺失/过期时的 `<TASK_STATE>` 自动兜底重建行为。

### Modified Capabilities
- （无既有规范条目，规划库 `openspec/specs/` 为空。）

## Impact

- **代码范围**：`agentscope-core`（`TodoTools`、`TaskContextProjection`、`TaskReminderMiddleware` 及对应单元测试）与 `agentscope-harness`（`context-conventions.md`、`HarnessContextBudgetTest`）。
- **文档范围**：`docs/dev/en/docs/harness/context.md`、`docs/dev/zh/docs/harness/context.md`、`docs/dev/en/docs/building-blocks/tool.md`、`docs/dev/zh/docs/building-blocks/tool.md`。
- **兼容性与状态存储**：不改动 `AgentState` / `TaskContextState` 序列化 schema；兼容从旧版本会话恢复的 `"full"` 工具结果；脱离 `TaskReminderMiddleware` / `HarnessContextBuilder` 独立注册 `TodoTools` 的场景，模型不再从工具返回值直接看到 Markdown 清单（Java 侧仍可通过 `TodoTools.todoWrite()` 或 `AgentState.getTasksContext()` 读取）。
