# Tasks

## 1. agentscope-core 工具回执、纯追加投影与引导文案

- [ ] 1.1 修改 `agentscope-core/src/main/java/io/agentscope/core/tool/builtin/TodoTools.java`：新增 `TodoTools.receipt(long revision, List<Task> tasks)`，使 `write(...)` 返回不可变短回执（`"Todo list updated (revision N; M open)."` / `"Todo list cleared (revision N)."`）与 `context.representation="receipt"` 元数据，同时保持 `todoWrite(...)` 返回完整渲染清单；更新并运行 `TodoToolsTest` 验证通过（`mvn -T1C -pl agentscope-core -Dtest=TodoToolsTest test`）。
- [ ] 1.2 修改 `agentscope-core/src/main/java/io/agentscope/core/middleware/TaskContextProjection.java`：删除旧 `full -> receipt` 中段改写分支，增加配对 `assistant` `ToolUseBlock`（`id` 匹配且 `todos` 为 `List`）+ `receipt` 校验与遗留 `full` 兼容判定，确保缺失/截断/过期时自动在尾部重建 `<TASK_STATE>`；更新并扩充 `TaskContextProjectionTest`（覆盖零中段改写、配对入参缺失/损坏触发重建、截断触发重建、遗留 `full` 兼容、外部 revision 推进触发重建），运行 `mvn -T1C -pl agentscope-core -Dtest=TaskContextProjectionTest test` 验证通过。
- [ ] 1.3 更新 `agentscope-core/src/main/java/io/agentscope/core/middleware/TaskReminderMiddleware.java` 中的 `GROUNDING` 文案，说明当前清单由最新 `todo_write` 工具调用/回执或 `<TASK_STATE>` 投影提供；运行 `mvn -T1C -pl agentscope-core test` 验证 core 全量单测通过。

## 2. agentscope-harness 约定文案、预算测试与中英文文档

- [ ] 2.1 更新 `agentscope-harness/src/main/resources/io/agentscope/harness/context-conventions.md` 与 `agentscope-harness/src/test/java/io/agentscope/harness/agent/context/HarnessContextBudgetTest.java`（在 `tokenTailKeepsReceiptWhenRemovingItWouldIncreaseProjectedCost` 中为 `todo_write` 提供配对 `todos` 入参），运行 `mvn -T1C -pl agentscope-harness -Dtest=HarnessContextBudgetTest,ContextPipelineV2Test,HarnessContextBuilderTest test` 验证通过。
- [ ] 2.2 同步更新中英文用户文档：`docs/dev/en/docs/harness/context.md`、`docs/dev/zh/docs/harness/context.md`、`docs/dev/en/docs/building-blocks/tool.md`、`docs/dev/zh/docs/building-blocks/tool.md`，并在 `docs/` 下运行 `npm test && npm run validate && npm run broken-links` 验证无断链或校验失败。

## 3. 全量格式、构建验证与 PR 交付

- [ ] 3.1 在实现分支 `perf/immutable-todo-write-receipt` 上执行 `mvn -T1C -pl agentscope-core,agentscope-harness -am spotless:apply` 与全量构建验证 `mvn -B -T1C clean verify`，确认所有模块编译、格式化与单测全部通过。
- [ ] 3.2 确认工作区不含 `openspec/` 或实验凭证，推送分支到 `origin/perf/immutable-todo-write-receipt`，并向 `agentscope-ai/agentscope-java` 发起关联 Issue `#4538`（PR 2）的 Pull Request，PR 正文中附上 Round-2 双模型（`qwen4-max`、`deepseek-v4.1-flash-1017`）与双负载（`heavy-audit`、`large-list-12`）下的 `baseline`（原版基准）vs `2A` vs `2B` vs `2C` 实测对比数据及复现口径说明。
