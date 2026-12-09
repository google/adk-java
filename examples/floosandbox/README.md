# Floo Sandbox Code Execution Sample

This sample shows an agent whose code execution runs in an isolated
[Floo](https://getfloo.com) sandbox instead of on the host: the agent is a
normal `LlmAgent`, wired with
`com.google.adk.codeexecutors.FlooCodeExecutor` from ADK core. Floo runs
isolated code-execution sandboxes through its API: a sandbox's files live in a
workspace, and a micro-VM attaches only while a command runs.

## Prerequisites

-   Java 17+
-   Maven 3.9+
-   A Floo API key in the environment:

    ```bash
    export FLOO_KEY=<your Floo API key>
    ```

    (`FLOO_API_KEY`, the name Floo's Python SDK uses, is also accepted. Set
    `FLOO_ORG_ID` when a person's key must act in a specific org.)

## Project Layout

```
├── FlooSandboxAgent.java  // Agent definition, wired with FlooCodeExecutor
├── FlooSandboxRun.java    // Console runner entry point
├── pom.xml                // Maven configuration and exec main class
└── README.md              // This file
```

`FlooSandboxAgent` is a normal `LlmAgent` whose only Floo-specific line is
`.codeExecutor(new FlooCodeExecutor())`. Each execution creates a fresh
sandbox on Floo (default image: Debian slim with Python 3.12, a compiler, pip,
wheel and uv), writes any input files into it, runs `python3 -c <code>`,
collects stdout/stderr, and terminates the sandbox. Executions share no
state; use `setExecutionTimeoutSeconds(long)` on the executor to change the
60 second per-execution limit.

## Build and Run

```bash
mvn clean compile exec:java
```

The runner asks a question that needs computation (`What is the sum of the
first 100 prime numbers?`). The agent's code block is executed in the Floo
sandbox and the printed result comes back as the code execution result.

## Notes

-   The executor speaks the sandbox wire protocol of Floo's Python SDK
    (`floo-sandbox` 0.2.0 on PyPI): `POST {apiUrl}/v1/sandbox/<call>` with a
    `Bearer` key, a `Floo-Sandbox-Wire: 1` header, and a body of one JSON line
    plus payload bytes. It uses only the JDK HTTP client, so it needs no new
    dependency.
-   Live verification needs a real Floo key: with `FLOO_KEY` set, run any
    agent built as above and confirm the sandbox's printed output returns as
    the execution result.
