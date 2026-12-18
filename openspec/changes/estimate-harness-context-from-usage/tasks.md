# Tasks

执行目录为 `/Users/acerola/Documents/ChatGPT/agentscope-java`。先读根目录 `AGENTS.md`、本变更的 proposal、design 和 spec。只实现这一个 Harness 变更。按组运行测试，核对 Surefire 报告后逐项勾选。不要操作 `feat/durable-saa`，不要自动提交、推送、创建 PR 或归档。

## 1. 锁定原行为与回归样例

- [x] 1.1 用 `git status -sb` 和 `git log -1 --oneline` 核对工作树。在干净的 main 上从当前基线新建独立分支，如 `perf/harness-usage-estimation`。确认没有带入其他模块的本地修改。
- [x] 1.2 在 Harness context 测试包准备离线假模型，记录每次收到的消息、工具和预设单次用量。通过现有 HarnessAgent 构建路径重现一次工具迭代和下一轮用户输入。用清单观察器证明旧算法未利用输入 8500、输出 200 的样本，保留能在基线失败的断言。
- [x] 1.3 固定冷启动、缺失用量和自定义估算器的基线。运行 `mvn -T1C -pl agentscope-harness -am test -Dtest=ContextTokenEstimatorTest,HarnessContextBudgetTest,HarnessContextBuilderTest`，记录原有失败并检查三个类实际执行。

## 2. 捕获单次推理与隔离样本

- [x] 2.1 接入默认估算器的内部识别和最终准备结果。用输入被 middleware 与 Harness 分别修改的测试确认摘要对应最终请求。自定义估算器跳过采集，保留原有方法名和 exact。
- [x] 2.2 按调用 ID 配对开始、结束和正常完成。用 StepVerifier 测试乱序、重复结束、缺失统计、部分输出后取消、错误、重试、切换备用模型及 SUMMARY，确保无错配、无残留、无新增事件。
- [x] 2.3 实现有界样本存储与并发代次保护。交错同一 Agent 的不同用户、会话、线程及相同键请求，覆盖迟到完成、淘汰和重启。验证不会串用，日志、清单和持久化内容无新增原文或缓存记录。

## 3. 核验前缀与增量计算

- [x] 3.1 实现请求条件和有序输入前缀核验。用参数化测试覆盖同名不同路由、工具增删或重排、同名 Schema 变化、system 改写、同 ID 同长度内容替换、结构化输出、投影变化与媒体无法核验。逐例对比原本地估值。
- [x] 3.2 实现完整回放和仅输入可复用两条路径。单测验证 `8500 + 200 + 2000 = 10700` 及下一次替换样本得到 `10800 + 100 + 40 = 10940`。覆盖缓存读写、工具输入子集、隐藏推理、分块文本和工具参数、助手改写及非负 long 算术。用真实消息夹具时把消息结构开销计入后缀。
- [x] 3.3 用可控计数器验证命中后仅对未覆盖部分计价，不读取媒体文件或额外调用模型。验证同一准备中的消息复用，候选次数增加时工具 Schema 编码次数不随之线性增加。

## 4. 接入预算和用户可见行为

- [x] 4.1 在 HarnessContextBuilder 复用一次准备的样本和候选结果。打通可选材料取舍、完整请求的压缩触发、最终限额和 ContextManifest。用 8240、10700、10000 的边界用例验证发生压缩，分别覆盖压缩后可发送、仍超限拒绝、阈值相等、关闭压缩及本地高估纠偏。
- [x] 4.2 验证固定成本只扣一次，局部尾部、单工具裁剪和摘要收益判断仍采用原有口径。运行 HarnessContextBudgetTest 的工具计价及候选缓存用例，并补充历史裁剪、卸载、摘要替换和原生溢出恢复测试，确保失效后能建立新样本。
- [x] 4.3 同一离线会话分别跑 `call()` 和 `streamEvents()`，断言至少一次工具循环命中和一次跨调用命中，最终消息、调用次数、实际用量及预算决策一致。确认稳定前缀的估算与服务端样例偏差小于旧算法。
- [x] 4.4 同步更新 `docs/dev/en/docs/harness/context.md` 与 `docs/dev/zh/docs/harness/context.md` 的预算段落，说明命中、回退、非精确性和自定义估算器行为。核对双语示例与测试，执行 `cd docs && npm test && npm run validate && npm run broken-links`。

## 5. 集成验证和交付

- [x] 5.1 对照基线与实现，以相同 JVM、固定 40 个工具、450 条消息进行预热和重复测量，分别覆盖稳定追加及历史改写。记录估值误差、消息计价数、Schema 序列化数、摘要扫描量及准备耗时中位数和 P95。报告稳定路径收益与失配开销，说明任何退化。按仓库规定将评估记录放在 `~/agentscope-3/docs`。
- [x] 5.2 运行 `mvn -T1C -pl agentscope-harness -am test` 和 `mvn -T1C -pl agentscope-harness -am spotless:check`。核对新增及既有预算、结构化输出、重试、上下文流水线测试的执行数。若改动跨模块或公共契约，按仓库要求执行 `mvn -B -T1C clean verify`。
- [ ] 5.3 运行 `git diff --check`、`git status --short`、`git diff --stat` 和 `openspec validate estimate-harness-context-from-usage --strict`。交付变更清单、验证结果、跳过项和已知限制，确保无计划文件、基准数据、生成物或无关修改进入产品差异。
