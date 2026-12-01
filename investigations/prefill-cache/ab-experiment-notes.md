---
document_version: "1.0"
data_updated_at: "2026-12-01"
purpose: "todo_write 历史改写消除方案（2A/2B）的真模型 A/B 实验设置与结果"
---

# todo_write 2A/2B 真模型 A/B 实验记录

## 实验对象

- 基线：`main`（aeeb3fd18）现状 = `todo_write` 返回完整清单（full）+ `TaskContextProjection` 将旧 full 结果改写为短回执。
- 2A（keepFull）：工具返回不变（full），投影不再改写历史。
- 2B（receipt）：工具首次即返回短回执（`Todo list updated (revision N; M open). Current list is projected in <TASK_STATE>.`），投影不改写历史；完整清单每轮由尾部 `<TASK_STATE>` 呈现。

## 实现方式（实验代码，未提交）

- Worktree：`/private/tmp/agentscope-java-todo-ab`（分支 `exp/todo-receipt-ab`，基于 main）。
- 三档系统属性开关 `agentscope.exp.todoMode`（默认 baseline）：
  - `agentscope-core/.../tool/builtin/TodoTools.java`：`receipt` 档在 `write()` 返回处改短回执（metadata `context.representation=receipt`）。
  - `agentscope-core/.../middleware/TaskContextProjection.java`：仅 `baseline` 档执行 full→receipt 改写；`keepFull`/`receipt` 档跳过。
- Runner：`agentscope-examples/documentation/.../exp/TodoAbExperiment.java`
  - `HarnessAgent` + `enableTaskList()` + `maxIters(40)` + 关闭 memory tools/hooks（避免记忆抽取产生额外模型调用）。
  - 模型：`OpenAIChatModel`（stream=true）打阿里云 MaaS 工作空间 compatible-mode 端点，模型 `qwen3.8-max`。
  - 自定义 `RecordingTransport`（委托 `OkHttpTransport`）：每次模型调用记录请求体原文（落盘）、TTFT（首个 SSE 数据行）、总时长、usage（`prompt_tokens` / `prompt_tokens_details.cached_tokens` / `completion_tokens`）、与上一请求体的最长公共前缀（LCP）。

## 任务

固定 6 文件创建任务：先 `todo_write` 建 6 项清单，每写一个文件立即更新清单，全部完成后回复 DONE。产物校验 = 6 个文件内容匹配；工具调用次数按 tool_call_id 跨请求去重统计。

## 运行

- 驱动：`run-ab.sh 3` → 三档 × 3 次，按 baseline→keepFull→receipt 交错。
- 结果：`ab-results/<mode>-<run>.jsonl` + 每请求体 `ab-results/bodies-<mode>-<run>/NN.json`。
- 分析：`analyze-ab.py`。

## 冒烟发现（已修复/已标注）

1. 框架在 SSE 末尾会 cancel 流 → RecordingTransport 需 `doOnCancel` 兜底记录。
2. HarnessAgent 默认 maxIters=10 → 6 文件任务需要 ~14-24 次工具调用，调大到 40。
3. 产物实际写在 `<workspace>/<userId>/mod-N.txt`（用户命名空间）→ 校验用 Files.walk。
4. **baseline-r0 数据污染**：默认 stateStore 跨进程恢复了同 sessionId 的冒烟历史 → r0 不纳入统计，仅其请求体用于机制验证（旧 full→短回执改写 diff 铁证）。
5. 请求体 tool 消息无 `name` 字段，todo_write 次数须从 assistant `tool_calls` 统计并跨请求去重。

## 机制验证（冒烟即确认）

- baseline r0 seq6→seq7 首差 = 旧完整 todo 清单被改写为 "Todo update recorded at revision 7; use the current task state..."（历史中段字节变化实锤）。
- 首轮后尾部投影（RUNTIME_STATE / HARNESS_CONTEXT / TASK_STATE）每轮重新生成并后移，公共前缀在尾部投影处终止——三档共有，群友机制 1 的同款表现。
- 2A 最终请求：0 处改写、7 份完整清单原样保留；2B：全部短回执、每轮 TASK_STATE 携带清单。两档实现均确认生效。

## 完整结果（r1–r3，三档 × 3 次，交错；r0 污染已排除）

每次运行：固定 6 文件任务。三档产物全部 6/6、全部正常 DONE、无错误。

| 档位 | 总耗时（3 次） | 均值 | 模型调用均值 | todo_write 次数 | write_file 次数 |
|---|---|---|---|---|---|
| baseline | 76.2 / 85.2 / 76.0s | 79.1s | 15.0 | 7 / 7 / 7 | 6 / 6 / 6 |
| keepFull (2A) | 142.4 / 94.4 / 104.7s | 113.8s | 15.7 | 7 / 7 / 7 | 6 / 6 / 6 |
| receipt (2B) | 89.6 / 81.5 / 98.4s | 89.8s | 15.3 | 7 / 7 / 7 | 6 / 6 / 6 |

按次调用聚合（baseline 45 次、2A 47 次、2B 46 次模型调用）：

| 档位 | TTFT 均值 | TTFT 中位 | TTFT p90 | prompt tokens 总量 | cached tokens 总量 | 缓存命中率 | completion tokens 总量 |
|---|---|---|---|---|---|---|---|
| baseline | 1250ms | 1218ms | 1720ms | 375,785 | 328,320 | 87.4% | 8,533 |
| keepFull (2A) | 2004ms | 1372ms | 2506ms | 437,428 | 386,304 | 88.3% | 10,114 |
| receipt (2B) | 1348ms | 1210ms | 2160ms | 394,301 | 346,880 | 88.0% | 8,857 |

LCP/上一请求体：baseline 均值 55.1%、2A 56.1%、2B 52.3%（三档接近，见结论 3）。

## 结论

1. **行为无回退（2B 核心问题的答案）**：三档产物全部通过、流程遵守一致（todo_write 均严格 7 次 = 1 建清单 + 6 次更新），2B 未出现"看不到清单而反复 write 确认"或任务遗漏。模型调用数三档相当。在本任务上，2B 的工具输出契约变化未观察到行为代价。
2. **缓存改善方向符合、幅度有限**：2A/2B 缓存命中率较 baseline 高约 1 个百分点（87.4% → 88.3% / 88.0%）；TTFT 中位数三档接近（~1.2s），2A 的均值/p90 偏高为小样本波动。**未复现群友 −41.6% 级别收益**——本实验知识库为空、历史峰值 ~10K tokens、任务短，todo 清单仅 ~200 tokens/份，改写造成的绝对缓存损失本来就小。群友大收益依赖其 ~12K 字符知识块 + 829s 长任务，本实验未覆盖该场景，结论不否定其数据。
3. **单独消除 todo 改写不够**：三档 LCP/上一请求体都在 ~52–56%，因为尾部投影（RUNTIME_STATE / HARNESS_CONTEXT / TASK_STATE）每轮重新生成并后移仍是主导断点（群友机制 1）。todo 改写消除解决的是"首差前移至历史中段"，2A/2B 均已消除该现象（2A 最终请求 0 处改写、7 份完整清单保留；2B 全部短回执 + 每轮 TASK_STATE）。
4. **总耗时不可用作本指标判据**：总时长由 decode（思考）长度主导（completion tokens 8533 vs 10114 vs 8857，随机性大），prefill 差异被淹没。
5. **对 2B 决策的含义**：改动范围小（生产 3 文件、净删 ~30 行；测试集中 2 个 core 测试类）+ 本任务行为无回退 + 缓存方向为正 → 具备提 PR 的证据基础。PR 应声明：性能收益随清单大小/历史长度/材料块大小增长，本实验为小工作负载下的行为安全性证据，非大收益复现。

## 后续可选实验（未做）

- 大材料块场景：workspace 放置 ~12K 字符 KNOWLEDGE.md + 大目录清单，对比 knowledge→SYSTEM 放置（群友方案）在当前 main 上的收益。
- 长任务（30+ 次调用、大 todo 清单）下三档的缓存命中率差距是否扩大。
- 压缩/会话恢复场景下 2B 的 TASK_STATE 重建可靠性。
