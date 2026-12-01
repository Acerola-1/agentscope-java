# Prefill 缓存失效调查 — 交接文档

分支：`exp/prefill-cache-investigation`（基于 main aeeb3fd18，fork: Acerola-1/agentscope-java）
日期：2026-12-01 ｜ 作者：Acerola + Qoder ｜ 状态：调查完成，待决策与后续实验

## 1. 这个分支是什么

社区群友报告：Harness 上下文组装每轮破坏模型服务端的前缀缓存（prefix caching），TTFT 随轮数增长。本分支包含该问题的完整调查：**机制核实报告、真模型 A/B 实验（2A/2B 方案）全部数据、可复现的实验代码**。

三个机制（均已在 main 代码核实）：
1. 工作区材料块（knowledge/KNOWLEDGE.md、MEMORY.md、目录清单等）每轮重新生成且排消息末尾，位置逐轮后移 → 公共前缀在尾部投影处断裂。
2. `todo_write` 状态变化把历史里旧的完整 todo 工具结果改写成短回执 → 历史中段字节变化，缓存自该处断裂。
3. `ToolResultEvictionMiddleware` 裁剪旧工具结果并写回持久历史 → 同为中段改写。

## 2. 分支内容地图

```
investigations/prefill-cache/
├── HANDOFF.md                                        ← 本文档
├── prefill-cache-invalidation-report-v1.0-2026-12-01.md  ← 给领导/其他 agent 的中立评估报告
├── ab-experiment-notes.md                            ← A/B 实验方法 + 完整结果 + 结论
├── run-ab.sh                                         ← 实验驱动（三档 × N 次）
├── analyze-ab.py                                     ← 结果聚合分析
└── ab-results/                                       ← 9 次真实运行原始数据（JSONL + 每次模型调用的请求体原文）

agentscope-core/.../tool/builtin/TodoTools.java        ← 实验开关：receipt 档返回短回执（2B）
agentscope-core/.../middleware/TaskContextProjection.java ← 实验开关：仅 baseline 档改写历史
agentscope-examples/documentation/.../exp/TodoAbExperiment.java ← 实验 runner（含 RecordingTransport）
```

实验代码通过系统属性 `agentscope.exp.todoMode` 切三档：`baseline`（现状）/ `keepFull`（2A：不改写、保留旧完整清单）/ `receipt`（2B：首次即短回执 + 尾部 TASK_STATE 单源呈现）。**实验代码仅供复现，不是 PR 形态**（固化 2B 见 §5）。

## 3. 核心结论（TL;DR）

- **2B 无行为回退**：9 次真实运行产物全部 6/6、todo_write 严格 7 次/任务、无"反复 write 确认"。
- **小工作负载下缓存收益有限**：命中率 87.4% → 88.3%（2A）/ 88.0%（2B），TTFT 中位 ~1.2s 三档相当。群友 −41.6% 的大收益场景（大知识块 + 长任务）本实验未覆盖，不否定其数据。
- **只修 todo 不够**：尾部投影每轮后移仍是三档共同的主导断点（LCP 均 ~52–56%）。机制 1（材料块）需单独处理。
- **机制证据确凿**：baseline 真实请求体 diff 显示旧完整清单被替换为 "Todo update recorded at revision N..."。
- 已有合并先例：PR #4248（skill catalog 移到历史前，2026-11-19 合并），证明"稳定内容进前缀"方向被接受。

## 4. 如何在家用电脑复现实验

前置：JDK 17、Maven 3.10、本分支已 clone/checkout。API key **不在仓库里**（安全设计），用你自己的阿里云 MaaS key。

```bash
# 1. 编译并安装依赖模块（首次几分钟）
mvn -T1C -pl agentscope-examples/documentation -am -DskipTests \
    -Dspotless.check.skip=true -Dmaven.javadoc.skip=true -Dmaven.source.skip=true install -q

# 2. 生成运行 classpath（供直接 java 运行）
mvn -q -pl agentscope-examples/documentation dependency:build-classpath \
    -Dmdep.outputFile=agentscope-examples/documentation/target/todo-ab-cp.txt

# 3. 跑实验（三档 × 3 次，约 15–25 分钟，真实 API 计费）
export EXP_API_KEY='<你的key>'
export EXP_BASE_URL='https://<你的workspace>.ap-southeast-1.maas.aliyuncs.com/compatible-mode/v1'
export EXP_MODEL='qwen3.8-max'   # 可选，默认就是它
bash investigations/prefill-cache/run-ab.sh 3

# 4. 分析（结果写在 ~/agentscope-3/docs/prefill-cache/ab-results/）
python3 investigations/prefill-cache/analyze-ab.py

# 如需分析本分支存档的 12-01 数据，先把它复制到分析脚本读取的位置：
mkdir -p ~/agentscope-3/docs/prefill-cache
cp -r investigations/prefill-cache/ab-results ~/agentscope-3/docs/prefill-cache/
python3 investigations/prefill-cache/analyze-ab.py
```

指标含义：每次模型调用一行 JSONL —— `ttftMs`（首个 SSE 数据行）、`cachedTokens`（服务端 `prompt_tokens_details.cached_tokens`，硬证据）、`lcp`（与上一请求的最长公共前缀字符数）、`promptTokens`/`completionTokens`。产物校验、todo_write 次数（按 tool_call_id 去重）见 summary 行与 analyze 输出。

## 5. 待办（按优先级）

1. **Round-2 大材料块实验**（用户确认后做）：workspace 放 ~12K 字符 KNOWLEDGE.md + 大目录清单，验证群友 knowledge→SYSTEM 方案在当前 main 的真实收益；也可顺便放大 todo 清单/历史长度看 2B 收益是否扩大。
2. **2B 固化成 PR**（需用户授权）：去掉实验开关、TodoTools 固定短回执、删除 TaskContextProjection 改写分支、重写 TaskContextProjectionTest 的 3 个方法（oldReceiptIsReducedWithoutChangingHistory / latestFullReceiptIsNotDuplicatedAndMissingReceiptIsRebuilt / truncatedReceiptDoesNotSuppressCurrentState）+ TodoToolsTest 的 1 个、更新 TaskReminderMiddleware.GROUNDING 文案与 docs/dev EN/ZH tool.md。PR 声明：小负载行为安全性证据 + 机制修复，性能收益随清单/历史/材料块规模增长。
3. **机制 1（材料块）与机制 3（eviction）的方案设计**：knowledge→SYSTEM 有 #4248 先例；MEMORY.md 动态内容不能直接进 SYSTEM（字节稳定性问题，见报告 §7）。
4. 中立报告如需更新：在 `prefill-cache-invalidation-report-*.md` 上升版本号（当前 v1.0；#4248 先例和本次 A/B 结果可并入 v1.1）。

## 6. 复现时的坑（已踩过）

- 框架在 SSE 末尾可能 cancel 流 → RecordingTransport 必须 `doOnCancel` 兜底，否则丢最后一次调用的指标。
- HarnessAgent 默认 maxIters=10，6 文件任务实际需要 14–24 次工具调用 → runner 已设 40。
- 产物写在 `<workspace>/<userId>/` 下（用户命名空间），不在 workspace 根。
- 默认 stateStore 会跨 JVM 恢复相同 sessionId 的会话：重复实验务必换 sessionId（runner 用 mode+runId 组合），否则会带着上一轮历史跑（12-01 的 r0 因此污染，已排除）。
- 请求体里 tool 消息没有 `name` 字段；统计 todo_write 次数要从 assistant 的 `tool_calls` 按 tool_call_id 去重。
- 总耗时受模型思考长度（completion tokens）随机性主导，不能作为 prefill 优化判据；看 TTFT 和 cachedTokens。

## 7. 安全说明

分支内不含任何 API key（已扫描）。请求体原文（bodies）只含 prompt/工具内容，不含 Authorization 头。真实 key 请通过环境变量传入，不要写进任何会提交的文件。
