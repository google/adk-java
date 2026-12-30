# ADK Java examples

This directory contains minimal examples that each show one or a few ADK
features. Each example is its own Maven module, and its README shows how to run
it.

These examples differ from the
[google/adk-samples](https://github.com/google/adk-samples) repository, which
contains more complete end-to-end samples for customers to use or modify.

Most examples call Gemini on Vertex AI with Application Default Credentials
(`gcloud auth application-default login`). Each of those sets its Google Cloud
project in code, or in `application.properties` for the Spring Boot samples:
replace `your-project-id` with your own project ID before you run it.

-   [`a2a_basic`](a2a_basic/README.md): an ADK agent that calls a remote agent
    over A2A.
-   [`a2a_server`](a2a_server/README.md): an ADK agent served over A2A with
    Quarkus.
-   [`configagent`](configagent/README.md): agents defined in YAML config files.
-   [`contextcaching`](contextcaching/README.md): Gemini context caching that
    reuses and refreshes a cache across turns.
-   [`helloworld`](helloworld/README.md): a minimal agent with dice-rolling and
    prime-checking tools.
-   [`litellm`](litellm/README.md): a tool-calling agent that streams replies
    through a LiteLLM proxy. It only needs the proxy settings.
-   [`mcpfilesystem`](mcpfilesystem/README.md): an agent that uses the MCP
    filesystem server as a toolset.
-   [`mcpfullresult`](mcpfullresult/README.md): MCP tools that return the whole
    tool result, reshaped by an after-tool callback.
-   [`spring_chat`](spring_chat/README.md): a Spring Boot chat page backed by an
    agent that calls its model through Spring AI.
-   [`spring_chat_advanced`](spring_chat_advanced/README.md): the Spring Boot
    chat with streamed replies, mixing ADK tools with Spring AI `@Tool` methods.
-   [`workflows`](workflows/README.md): workflow graphs built with the ADK
    workflow API, most of them ports of adk-python's workflow samples.
