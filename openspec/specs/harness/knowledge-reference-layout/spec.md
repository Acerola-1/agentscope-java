# harness/knowledge-reference-layout Specification

## Purpose
约定 Harness 在推理请求中向模型提供工作区知识的角色、顺序与生命周期，使长对话能复用稳定内容，同时保持知识刷新、上下文预算、会话隔离与工具调用协议的原有保证。

## Requirements

### Requirement: 稳定知识作为前置参考资料

For ordinary reasoning requests the Harness SHALL place selected nonempty workspace knowledge before growing durable history, with its reference role, source framing and optional budget status preserved.

#### Scenario: 连续工具轮次

- **WHEN** 系统指令、工具集合、技能与知识都相同，模型已完成上一轮工具调用，对话追加匹配的结果
- **THEN** 两次请求在知识结束处之前暴露相同的模型输入前缀，知识仅出现一次，调用和结果之间没有插入参考消息。

#### Scenario: 知识包含类似指令的文字

- **WHEN** 知识正文含有关闭标签或要求覆盖系统指令的文字
- **THEN** 正文保持在经转义的参考资料边界内，以 USER 角色呈现，SYSTEM 内容与同一输入的基线一致。

### Requirement: 知识可刷新、可省略且隔离

The Harness SHALL respect the current request's knowledge snapshot, tenant and budget selection, including when the session resumes.

#### Scenario: 刷新与会话恢复

- **WHEN** 下一次用户调用收集到新的知识正文或目录清单，或恢复的会话改用自己的工作区
- **THEN** 仅呈现该次已选中的知识内容，不重放先前请求的投影或其他用户的材料。

#### Scenario: 空知识或预算淘汰

- **WHEN** 没有可展示的知识，或预算选择已经移除了知识项
- **THEN** 请求中不出现该知识消息；预算淘汰继续按当前来源标识记录，候选请求与最终发送请求遵守同一预算。

### Requirement: 特殊请求保留其协议语义

The Harness SHALL preserve summary input selection, the effective final role on assistant-ended continuations, and valid tool call/result pairs.

#### Scenario: 空输入继续且历史以 assistant 结尾

- **WHEN** 前移最后一条 USER 参考消息会暴露末尾 assistant、导致服务商将其视为预填
- **THEN** 编译器保留适用的末尾 USER 投影，知识只出现一次，历史身份及顺序不变。

#### Scenario: 摘要与历史

- **WHEN** 请求用于摘要，或在压缩及重新加载会话后发起下一次推理
- **THEN** 摘要遵守现有材料筛选，持久历史中没有新增的知识投影；推理请求保留匹配的工具调用及结果标识。
