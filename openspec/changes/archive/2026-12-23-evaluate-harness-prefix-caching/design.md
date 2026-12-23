# Design

## Context

最初源码核查基线为本地 upstream/main 的 5a90f3670。随后核对远端 main 已到 a8b1b2d66844cda437faabfb20c101d3be1b276c（多三个提交）。逐文件比对显示知识分组与布局未变；请求准备改用执行宿主调度，工作区采集新增读取快照及计时。基线和分支原型都从该远端提交或同一个经复核的更新提交派生，避免把队列或文件系统优化混入收益。[远端差异](https://github.com/agentscope-ai/agentscope-java/compare/5a90f3670...a8b1b2d66)

一次用户调用可能包含多次模型推理。工作区中间件在 system-prompt 阶段采集知识快照，最终编译器在各模型边界重新投影。当前常规顺序是 SYSTEM、技能目录、持久对话、待投递消息、状态、参考材料。即便两个请求收集到完全相同的知识，历史增长也使前一请求末尾的知识移出可复用的公共前缀。上游曾专门前移技能目录并保留尾部 assistant 的兼容分支。[布局和角色](https://github.com/agentscope-ai/agentscope-java/blob/5a90f3670/agentscope-harness/src/main/java/io/agentscope/harness/agent/context/HarnessContextBuilder.java#L455-L603) · [技能目录改动及回归用例](https://github.com/agentscope-ai/agentscope-java/pull/4248)

聚合裁剪默认保护最近约 40,000 个工具输出 token，候选旧大结果累计约 20,000 token 后才缩成预览。main 已跳过裁剪过的预览。默认超过 80,000 字符的单条结果卸载可在首次发送前发生，此时历史前缀尚未包含原文。todo 在更新后可能把旧 full 结果投影为短回执。三者会产生不同的请求轨迹，不能把任何一条的首次差异都归为“发生一次裁剪”。[聚合裁剪](https://github.com/agentscope-ai/agentscope-java/blob/5a90f3670/agentscope-harness/src/main/java/io/agentscope/harness/agent/memory/compaction/ConversationCompactor.java#L817-L901) · [卸载实现](https://github.com/agentscope-ai/agentscope-java/blob/5a90f3670/agentscope-harness/src/main/java/io/agentscope/harness/agent/middleware/ToolResultEvictionMiddleware.java#L191-L262) · [todo 投影](https://github.com/agentscope-ai/agentscope-java/blob/5a90f3670/agentscope-core/src/main/java/io/agentscope/core/middleware/TaskContextProjection.java#L61-L156)

## Goals / Non-Goals

第一项决策针对稳定、较大的知识参考材料。第二项独立决策针对长工具任务的旧结果裁剪。保持模型可见信息、引用权限、会话隔离、预算回退和工具协议可用。本提案以常规无状态历史重发为测量对象；远端 conversation ID、摘要专用请求、自定义中间件和显式缓存写入各自标记，避免混入主样本。商业效果以有真实在线用量的模型和服务为限。

## Decisions

### D1 同类实现与可移植边界

取样为公开仓库固定提交的实现，覆盖两个编码代理与两个通用框架。以下是源码核查，未在这些框架上跑横向性能测试。样本中的默认值适用于对应版本、组件和模型。

| 项目 | 已核实的实现与可借鉴之处 |
|---|---|
| Pi（earendil-works/pi） | 系统段按固定顺序装配，对已生效内容做差异比较，稳定段不会逐轮新发。支持会话中 system 消息的模型可保留旧前缀；兼容路径可能把变更折回头部。bash 在工具返回前限制输出，溢出时提供完整输出文件；上下文压力达到阈值后另走摘要。值得借鉴输出第一次进入历史时就决定表示，以及按 adapter 验证最终形态。Pi 的项目材料放进 system 的信任约定不宜移植到 Harness 的一般知识资料。[系统段顺序](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/coding-agent/src/core/system-prompt.ts#L127-L191) · [变更检测](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/coding-agent/src/core/agent-session.ts#L1826-L1847) · [adapter 差异](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/ai/src/utils/transcript.ts#L104-L119) · [bash 输出](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/coding-agent/src/core/tools/bash.ts#L280-L309) · [压缩时机](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/coding-agent/docs/compaction.md#L25-L49) |
| DSH（DeepSeek Harness） | 官方 base 组合同时配置 12,500 token 的首次结果卸载和压力阶段的旧工具结果裁剪。首次卸载成功时返回预览与 locator；压力阶段先裁旧结果、重新估算，足够腾出空间时省掉摘要。系统段变化才追加；todo 将全量状态记录在事件中，工具结果给计数，提醒机制可选。可作为 P1 实验和 todo 轻回执的对照；其日志能取回原始内容，直接复制裁剪策略前要核对 Harness 的实际检索能力。[默认组合](https://github.com/deepseek-ai/deepseek-harness/blob/841f76d3c51966375ebed9b25512ebce4ac02079/packages/bundle/base/cordis.patch.yml#L430-L462) · [首次卸载](https://github.com/deepseek-ai/deepseek-harness/blob/841f76d3c51966375ebed9b25512ebce4ac02079/packages/spill/spill-policy/src/index.ts#L91-L151) · [压力裁剪和重测](https://github.com/deepseek-ai/deepseek-harness/blob/841f76d3c51966375ebed9b25512ebce4ac02079/packages/compaction/compaction-basic/src/index.ts#L322-L395) · [系统段变更](https://github.com/deepseek-ai/deepseek-harness/blob/841f76d3c51966375ebed9b25512ebce4ac02079/packages/core/system-prompt/src/admission.ts#L87-L146) · [todo 回执](https://github.com/deepseek-ai/deepseek-harness/blob/841f76d3c51966375ebed9b25512ebce4ac02079/packages/todo/tool-todo/src/index.ts#L225-L245) |
| Spring AI（Java） | Anthropic 策略默认 NONE，缓存工具结果另行开启。多块 SYSTEM 可选标记倒数第二块，当末块易变时仍能复用前部；启用相应策略可标记最后一次工具响应的末块。SessionAdvisors 在同时配置触发条件和策略时于 turn 结束做压缩，窗口策略保留最近完整 turn。对 Harness 的意义是分别验证 provider 缓存提示和预算缩减时机，给已后移的知识加断点本身无法把它移回公共前缀。[默认配置](https://github.com/spring-projects/spring-ai/blob/6788cbe4343fd19c7d0f449eeb058b1d3c812a50/models/spring-ai-anthropic/src/main/java/org/springframework/ai/anthropic/AnthropicCacheOptions.java#L63-L80) · [系统块](https://github.com/spring-projects/spring-ai/blob/6788cbe4343fd19c7d0f449eeb058b1d3c812a50/models/spring-ai-anthropic/src/main/java/org/springframework/ai/anthropic/AnthropicChatModel.java#L791-L855) · [工具结果](https://github.com/spring-projects/spring-ai/blob/6788cbe4343fd19c7d0f449eeb058b1d3c812a50/models/spring-ai-anthropic/src/main/java/org/springframework/ai/anthropic/AnthropicChatModel.java#L946-L976) · [触发](https://github.com/spring-projects/spring-ai/blob/6788cbe4343fd19c7d0f449eeb058b1d3c812a50/advisors/spring-ai-session-advisor/src/main/java/org/springframework/ai/session/advisor/SessionAdvisors.java#L104-L110) · [窗口策略](https://github.com/spring-projects/spring-ai/blob/6788cbe4343fd19c7d0f449eeb058b1d3c812a50/spring-ai-session/src/main/java/org/springframework/ai/session/compaction/WindowCompactionStrategy.java#L100-L147) |
| LangChain（Python） | 可选 Anthropic middleware 同时处理系统、工具和顶层缓存设置；可选 ContextEditingMiddleware 里的 ClearToolUsesEdit 默认超过 100,000 token 才编辑已提供的消息并保护最近 3 个工具结果。write_todos 更新结构化状态，同时追加包含完整清单的 ToolMessage，与 DSH 短回执形成两种信息量取舍。Python OpenAI 集成对支持的模型还提供显式断点选项，是否生效需查模型能力。对 Harness 应分别评估请求视图、持久状态和服务端记账。[缓存提示](https://github.com/langchain-ai/langchain/blob/b76f7c31bd162f7b98552fddf58ee3ec3115a5ea/libs/partners/anthropic/langchain_anthropic/middleware/prompt_caching.py#L142-L163) · [编辑条件](https://github.com/langchain-ai/langchain/blob/b76f7c31bd162f7b98552fddf58ee3ec3115a5ea/libs/langchain_v1/langchain/agents/middleware/context_editing.py#L58-L153) · [todo](https://github.com/langchain-ai/langchain/blob/b76f7c31bd162f7b98552fddf58ee3ec3115a5ea/libs/langchain_v1/langchain/agents/middleware/todo.py#L140-L165) · [OpenAI 选项](https://github.com/langchain-ai/langchain/blob/b76f7c31bd162f7b98552fddf58ee3ec3115a5ea/libs/partners/openai/langchain_openai/chat_models/base.py#L3786-L3857) |

可移植的共同做法是给稳定材料确定顺序、在已知压力下权衡历史缩减。具体实现确有分歧，例如 DSH 的 todo 只回计数、LangChain 可返回整份清单；这些先例支持做对照实验，无法替代 AgentScope 工作负载上的收益数据。

Java 生态也有短回执先例。Spring AI 文档列出的社区扩展 TodoWriteTool 将完整清单交给回调，模型收到固定确认文本；完整清单仍可在调用参数中占用 token。Deep Agents 的文件系统中间件可在入历史前将过大文本替换为预览和路径。两者分别支持将 todo 的状态与回执拆开、保留现有首次卸载路径。[Spring AI Agent Utils](https://github.com/spring-ai-community/spring-ai-agent-utils/blob/3c9d5dc2349af94de9fa5e14d312aa7308eadd35/spring-ai-agent-utils/src/main/java/org/springaicommunity/agent/tools/TodoWriteTool.java#L245-L255) · [Deep Agents](https://github.com/langchain-ai/deepagents/blob/865eacb852b2a337b619d189bc7bd391e2eec069/libs/deepagents/deepagents/middleware/filesystem.py#L3876-L3922)

### D2 知识原型只改变一个变量

在 HarnessContextBuilder 的 withMaterials/materialKind 渲染分组中按稳定的 sourceId 拆出 workspace:knowledge，沿用 REFERENCE placement、USER 角色、来源标注、引用帧与 ContextRenderer 的关闭标签转义。运行时内部分组纳入重建过滤，重复编译只留一份。layout 在普通推理时把知识放到技能目录之后、首条持久对话之前；保留技能目录既有的位置例外。若前移知识会新暴露末尾 assistant，则保留必要的 USER 尾部材料，单独计为回退样本。用同一编译路径完成预算估算、压缩候选与最终投影；SUMMARY 等用途沿用既有选材。保留 manifest 的 source ID，历史序列化无需迁移。初版只在对照分支中切换，避免为了实验引入公共设置。

选择独立知识块，是因为 memory、additional files 和普通运行态的变更频率不同；也因为 SYSTEM 材料当前不可按普通预算策略省略。拒绝简单搬入 SYSTEM、把所有 references 一起前移、固定会话知识快照或缓存 Java 侧字符串作为这次候选。前两者改变权限或放大前部变动，后两者分别引入陈旧数据或无法改善模型输入顺序。在有限预算应用中，知识选入/淘汰的切换会使前缀提前分叉；需要用压力样本量化。

### D3 分别处理历史改写

| 场景 | 对照与决策 |
|---|---|
| 单结果卸载 | 对比首次出现在模型请求时的文字与下一轮文字。如果首次便是占位，记录输入节省，不计为旧前缀损失。检查重复订阅、已卸载标记、失败保留全文。优先复用现状。 |
| 聚合裁剪 | 实验 P0 为 main；P1 仅推迟已有裁剪到当前请求逼近预算时，保留旧结果保护、完整最终估算及超限回退；实验阈值可先设估计可用输入的 85%，做 75% / 95% 敏感性检查。固定知识位置与生成轨迹。记录第一次改写前、改写当次及之后各轮的累计成本，特别做“刚裁完即结束”和“继续十轮”两组。若出现溢出、额外摘要、工具重读或总成本上升，保留 P0。没有证据时不开实现 PR。 |
| todo | 同一 revision 连续请求、连续更新、清空、恢复会话四类分别归因。候选为首次就发稳定回执并只在必要时投影当前状态。只有带 todo 的代表任务呈现显著剩余损失时另立提案，要求模型始终可见最新完整清单，并验证 requirements、verification 和作用域。 |
| 参数、模式、技能及工具清单 | 打开可选参数截短、切换 PLAN/BUILD、切换技能或已激活工具组作为负面对照。首差在 SYSTEM 或工具 schema 时记录原因。维持权限与实际可用工具的一致性。 |

### D4 离线回放、在线验证、投入上限

采用固定脚本驱动假模型与确定性工具，逐次走完整 Harness 模型请求边界，并对目标适配器截获发送前的请求。使用合成知识（例如 3,278 字符正文加 8,568 字符清单）与固定目录排序；另设空知识、小知识、每轮更新、只在中途更新、预算淘汰再入选、跨会话与恢复。固定六轮工具轨迹及十轮长尾，定义 round 为一次实际模型请求。聚合裁剪数据用多条单独低于卸载阈值的输出，实测估算器跨过保护和触发门槛，另加一条超过单结果阈值的对照。记录实际触发、首差消息角色与来源，不能以输入长度推定 transform 已触发。

输出到外部计划目录的 evidence/<run-id>/：基线及候选 SHA、fixture 版本与 SHA-256、复现命令、模型修订/配置、seed、tokenizer/模板版本、预算及缓存配置、配对原始行和结论。逐请求记录 arm / session / round / purpose、tools 与角色顺序、各块内容摘要和长度、最长公共前缀、输入/缓存读/写/输出 token、TTFT、总时长、重试、裁剪/省略、错误和任务判定。默认只记录合成内容，线上采样用哈希及计数。usage 缺字段填 NA。离线只能对已知模板测 token 前缀；模板不可得时报结构首差/可见文本长度，归一化对象键序仅用于定位，禁止将原始 JSON 字节差换算为缓存命中。

先用固定轨迹离线归因。在线以支持缓存读取统计且能固定模型配置的一个服务起步，分别运行可控轨迹和模型自由决策的端到端任务。AB/BA 交错，每对相同题目、工具、区域、并发和配置；每个 arm 用等长、不同的合成任务前缀或独立缓存命名空间隔离预热，轮内保持不变，先确认用量确实区分冷/热。冷首轮单列，后续轮次按任务配对汇总，试跑 5 对检查噪声，再按预算补到每种主要场景至少 20 对。TTFT 从发出请求到首个有效模型内容，工具调用首 delta 和首段文本另记。报告配对差、95% bootstrap 区间、p50/p95、缓存读取比例和整任务延迟；小样本的 p95 仅作为异常线索。重试、排队与工具耗时保留原始数据。第二服务需要单独重做暖缓存验证。

建议评审阈值（首次实验前冻结，可由评审方调整）：正确性、隔离和协议用例全过；稳定大知识组至少 80% 的适用相邻请求包含完整知识公共前缀；真实配对任务累计未缓存输入下降至少 15%，同时整任务 p50 下降至少 5% 或按实际价格的单任务输入费用下降至少 10%。目标收益方向的配对区间应支持改善。小/空知识、易变知识、预算组单独检查单任务 p50 与费用，超过 5% 的可重复退化即收窄适用范围或停止。任务输出用固定断言核验知识引用、最新 todo 和工具结果检索；重复出现的正确性退化直接停止。无在线用量时只能通过结构门槛，交付“待线上验证”，不得据此改变默认值。区间不收敛时记录不确定性与下一批样本的预算，允许结案。

评估投入以可复现的测试和外部依赖为准。离线回放需要 Java 构建环境和固定数据，在线验证还需要可报告缓存用量的模型及调用预算。覆盖率用实际流量或明确假设估计。每日净收益可用每日符合条件的任务数乘以每任务配对节省金额，另列热轮等待时间改善。缓存写入单独计费时计入账单，避免将总输入和缓存读写重复相加。

## Risks / Trade-offs

- 服务商按模板、路由和 token 块复用，客户端顺序正确也可能没有真实命中。用 provider usage 检验，报告模型适用范围。
- 知识改动、淘汰或工具清单变化都可能使长历史失去复用。按变化频率分层，并核对输出所引用的是最新资料。
- 改变 USER 消息顺序可能改变模型注意力、适配器合并相邻角色的方式或触发 assistant prefill。以最终发送形态、工具配对和任务答案验收。
- 裁剪保留更久会增加窗口占用与未命中价格；摘要同样有成本。记录整任务所有请求，包含辅助模型调用及失败重试。

## Migration Plan

评审离线结果后选择关闭提案、继续单变量原型或限制到特定场景。达到线上门槛后再在 main 提交独立布局改动和中英文说明；聚合裁剪及 todo 独立评审。回滚仅需还原请求布局提交，同一会话下次重新编译，首轮可能冷启动，不需迁移已保存会话。
