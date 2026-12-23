# core/immutable-todo-write-receipt Specification

## Purpose
约定内置任务列表工具在首次写入时返回简洁、不可变的确认回执，并且推理前投影绝不改写历史消息前缀，在保障模型仍能通过配对调用参数或兜底投影获取最新任务列表的前提下最大化前缀缓存命中率。

## Requirements

### Requirement: todo_write 工具调用首次写入即返回简洁不可变回执

The task-list tool SHALL return a short, immutable confirmation receipt containing only the resulting revision and open-task count when updating or clearing the task list, without echoing the full rendered checklist in the tool result text, while preserving rendered-list output for the legacy Java convenience API.

#### Scenario: 更新非空任务清单
- **WHEN** 模型以有效的 `todos` 列表调用 `todo_write`，其中包含至少 1 条任务且至多 1 条处于 `in_progress`
- **THEN** 工具更新任务状态并递增 revision，返回成功状态的短回执 `"Todo list updated (revision <rev>; <open> open)."`，附带 `context.state_key="tasksContext"`、`context.state_revision=<rev>` 与 `context.representation="receipt"` 元数据

#### Scenario: 清空任务清单
- **WHEN** 模型以空列表调用 `todo_write`
- **THEN** 工具清空任务状态并递增 revision，返回成功状态的短回执 `"Todo list cleared (revision <rev>)."` 与对应 `receipt` 元数据

#### Scenario: 非法输入不改变状态并返回错误
- **WHEN** 模型传入空条目、空白内容、非法状态或超过 1 条 `in_progress` 的列表
- **THEN** 工具返回错误状态与校验提示，且任务状态及 revision 保持不变

#### Scenario: 兼容 Java 文本接口保持清单渲染
- **WHEN** Java 调用方直接调用遗留文本入口 `todoWrite(todos, state)`
- **THEN** 成功时仍返回完整渲染后的任务清单文本，失败时返回错误信息，静态清单渲染辅助方法继续保持原有格式

### Requirement: 推理前投影绝不改写历史中的 todo_write 结果

The request-time task projection SHALL NOT rewrite or mutate any prior `todo_write` tool result messages (whether `receipt` or legacy `full`) in the conversation history across revision advances.

#### Scenario: 连续多次更新任务列表保持历史字节不变
- **WHEN** 对话历史中已包含第 1 次 `todo_write` 的调用与结果，随后又追加了中间工具交互以及第 2 次 `todo_write` 的调用与结果
- **THEN** 请求投影输出保留第 1 次与第 2 次 `todo_write` 的原始工具消息对象与文本字节完全不变，后续请求与先前请求在上一轮持久历史结束处之前逐字节一致

#### Scenario: 历史遗留 full 回执在升级后也不被改写
- **WHEN** 恢复的历史会话中包含旧版本写入的 `context.representation="full"` 工具结果，随后发生新的 `todo_write` 更新
- **THEN** 请求投影不将旧 `full` 结果降级改写为短回执，所有历史工具消息保持原样

### Requirement: 配对参数完整时在正常轮次省略重复的尾部 TASK_STATE

When the latest task state is already represented by an intact current `"receipt"` result paired with its `assistant` tool-use call carrying a `List` `todos` argument (or by an intact legacy `"full"` receipt matching current tasks), the projection SHALL omit redundant `<TASK_STATE>` todo rendering at the message tail unless requirements, verification evidence, or task scope require tail projection.

#### Scenario: 最新短回执与配对工具入参均完整
- **WHEN** 历史中同时包含最新 revision 的 `todo_write` 成功短回执，以及同 `id` 且 `todos` 参数为 `List` 的 `assistant` 工具调用，且未启用需求/验证/任务范围投影
- **THEN** 请求投影不向尾部追加 `<TASK_STATE>` 消息，输入列表中的持久消息保持只追加形态

#### Scenario: 仅存在扩展任务上下文但最新回执可见
- **WHEN** 最新短回执与配对调用均完整，同时任务上下文配置了任务范围、需求或验证结果投影
- **THEN** 尾部 `<TASK_STATE>` 仅渲染范围、需求或验证块，提示使用最新 `todo_write` 状态而不重复打印整份 todo 清单

### Requirement: 历史回执或配对参数缺失时自动重建 TASK_STATE

Whenever the current task state is non-empty (or revision > 0) and the latest `"receipt"` or its paired `assistant` `todos` argument is absent, truncated, evicted, errored, or superseded by an out-of-band state update, the projection SHALL append a synthetic `<TASK_STATE>` message containing the escaped current checklist.

#### Scenario: 历史压缩或上下文截断移除了最新回执或配对入参
- **WHEN** 会话历史经过摘要压缩或淘汰裁剪后，不再同时包含最新 revision 的成功短回执及其配对的 `List` 类型 `todos` 工具调用入参
- **THEN** 请求投影在尾部生成合成 `<TASK_STATE>` 消息并附带当前转义后的完整任务清单，且重复调用投影不会产生重复的 `<TASK_STATE>`

#### Scenario: 外部状态更新推进了 revision
- **WHEN** 应用代码直接修改任务上下文导致 `TaskContextState.getRevision()` 高于历史最新 `todo_write` 回执记录的 revision
- **THEN** 请求投影判定最新回执已过期并在尾部生成反映最新 revision 与最新列表的 `<TASK_STATE>`

#### Scenario: 工具结果被截断或占位替换
- **WHEN** 中间件将最新 `todo_write` 工具结果替换为裁剪或卸载占位文本（不再匹配预期回执文本）
- **THEN** 请求投影判定该回执已损坏并在尾部重新生成完整 `<TASK_STATE>`

### Requirement: 提示词引导与文档反映不可变回执契约

The built-in task-reminder grounding, Harness context conventions, and synchronized EN/ZH documentation SHALL accurately describe the immutable receipt and fallback `<TASK_STATE>` behavior.

#### Scenario: 提示词与约定文件保持一致
- **WHEN** 启用任务列表能力构建 `TaskReminderMiddleware` 或加载 Harness `context-conventions.md`
- **THEN** 引导文案说明最新 todo 列表来自最新的 `todo_write` 工具调用/回执或尾部 `<TASK_STATE>` 兜底投影，不再声称旧回执会被缩减改写

#### Scenario: 中英文文档同步更新
- **WHEN** 查阅英文与中文的 Harness 上下文文档及内置工具文档
- **THEN** 两套文档均准确描述不可变短回执、不改写历史前缀以及压缩/截断时自动重建 `<TASK_STATE>` 的行为
