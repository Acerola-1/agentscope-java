# Spring AI ChatClient 双 JVM 恢复示例

[English](README.en.md) · [返回总览](../../README.md)

本示例演示如何使用 [`SpringAiChatClientAdapter`](../../../../agentscope-durable/durable-adapters/durable-adapter-harness-saa/src/main/java/io/agentscope/durable/saa/chatclient/SpringAiChatClientAdapter.java)
在不引入任何 `com.alibaba.cloud.ai.*` 依赖、且不访问在线模型的前提下，完成 Spring AI `ChatClient` + `LocalBackend` + `DirectSandboxExecutor` 的跨进程崩溃恢复。

`SpringAiChatClientExample` 依次运行 `start` 与 `resume` 两个独立的 Spring Boot 进程，共享同一份 Brain SQLite（`brain/durable.db`）、Hands SQLite（`hands.db`）和沙箱目录，但**不共享 JVM 内存对象**：

1. **`start` 进程**：通过确定性 Fake `ChatModel` 生成 `sandbox.exec` 工具调用，经 Durable Hands 路由启动受 `continue` 文件门控的 `DirectSandboxExecutor` 后台命令，在 Turn 进入 `WAITING`、沙箱脚本写入 `launched` 但尚未产生 `count` 副作用、且模型只被调用 1 次时退出 JVM。
2. **`resume` 进程**：新起 JVM 进程以相同的会话/请求标识接入，写入 `continue` 放行仍在运行的原后台命令，`WorkerRuntime` 重连原 `executionId` 回收结果，Brain 直接复用已提交的检查点继续第 2 轮推理，确认受控文件 `count` 仅写入一次 `once`、模型总调用次数为 2、且最终回答为 `Sandbox result applied: recovered`。

由于 Spring AI 2.1 基于 Spring Boot 4.2 / Spring Framework 7.1，本模块 `pom.xml` 局部覆盖了 `<spring.boot.version>4.2.0</spring.boot.version>` 与 `spring-ai-bom:2.1.0`，不改变仓库其他模块的版本。

运行离线双进程验证脚本：

```bash
bash agentscope-examples/durable/integrated/spring-ai-chatclient/run.sh
```
