# Spring AI ChatClient Two-JVM Recovery Example

[简体中文](README.md) · [Back to overview](../../README.en.md)

This offline example demonstrates durable recovery for Spring AI 2.1 `ChatClient` using [`SpringAiChatClientAdapter`](../../../../agentscope-durable/durable-adapters/durable-adapter-harness-saa/src/main/java/io/agentscope/durable/saa/chatclient/SpringAiChatClientAdapter.java), `LocalBackend`, `WorkerRuntime`, and `DirectSandboxExecutor`, with zero `com.alibaba.cloud.ai.*` dependencies and a deterministic offline fake `ChatModel`.

`SpringAiChatClientExample` runs as two sequential Spring Boot processes (`start` and `resume`) sharing SQLite storage (`brain/durable.db` and `hands.db`) and a sandbox directory without sharing JVM state:

1. **`start` process**: invokes the fake model once to request `sandbox.exec`, launches a detached `DirectSandboxExecutor` script gated on a `continue` marker file, verifies that the Turn is `WAITING`, `launched` exists, the side-effect file `count` does not yet exist, and exits cleanly.
2. **`resume` process**: restarts on the same database directory, writes `continue`, reconnects Hands to the original `executionId` without re-executing the command, resumes the same Turn from the persisted `ChatClientCheckpoint`, runs the second model round with the recovered tool result, and confirms that `count` contains `once` strictly once with answer `Sandbox result applied: recovered`.

Because Spring AI 2.1 targets Spring Boot 4.2 / Spring Framework 7.1, this module locally overrides `<spring.boot.version>4.2.0</spring.boot.version>` and imports `spring-ai-bom:2.1.0`.

Run the offline two-process verification script:

```bash
bash agentscope-examples/durable/integrated/spring-ai-chatclient/run.sh
```
