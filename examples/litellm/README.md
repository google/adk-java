# Stream an ADK agent through LiteLLM Proxy

[LiteLlmAgent](src/main/java/com/example/litellm/LiteLlmAgent.java) asks how
many pencils are in stock. The model requests the local `lookupStock` tool,
ADK sends its result back to the proxy, and the agent streams the answer.
The sample inventory contains 12 pencils.

The example adapts ADK's `ChatCompletionsHttpClient` to `BaseLlm`. The proxy
receives the model alias unchanged, including any slashes. The client handles
both regular responses and server-sent events. Live audio sessions are unsupported.

## Test locally

Use Java 17+ and Maven 3.9+ from the repository root. Build against this
checkout to pick up the streaming tool-call handling in ADK core.

```sh
mvn -pl examples/litellm -am -Dtest=LiteLlmAgentTest -Dsurefire.failIfNoSpecifiedTests=false test
```

The tests start a loopback HTTP server on a free port. They exercise a streamed
tool call with split arguments, a non-streaming response, and an HTTP error.
They need no running proxy, model access, or API key.

## Run with a proxy

Choose a [LiteLLM Proxy](https://docs.litellm.ai/docs/proxy/quick_start)
model alias that supports Chat Completions, streaming, and function calling.
Replace `inventory-model` with that alias and adjust the base URL for your proxy.
ADK appends `/chat/completions` to the base URL. Use HTTPS for a remote proxy.

```sh
export LITELLM_PROXY_API_BASE=http://127.0.0.1:4000/v1
export LITELLM_MODEL=inventory-model
```

If the proxy requires authentication, supply `LITELLM_PROXY_API_KEY` through
your environment. Leave it unset for a local proxy without authentication.
The proxy manages the upstream provider credentials.

Run from the repository root. This sends requests to your configured model
and may incur provider charges.

```sh
mvn -pl examples/litellm -am -DskipTests install
mvn -f examples/litellm/pom.xml exec:java
```
