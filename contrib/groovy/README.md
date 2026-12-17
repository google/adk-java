# ADK Groovy Builder DSL (`google-adk-groovy`)

`google-adk-groovy` provides an Apache Groovy 5 global AST transformation that turns verbose Java builder chains into an idiomatic Groovy builder DSL for all `com.google.adk.*` (including both ADK for Java and `adk-kotlin`) and `com.google.genai.*` builder-backed classes—without modifying any existing ADK classes.

## Installation

Add `com.google.adk:google-adk-groovy` to your Groovy project alongside either `google-adk` or `google-adk-kotlin-core-jvm` (and `org.apache.groovy:groovy`). Because `google-adk` and `google-genai` are test-scoped in `google-adk-groovy`, `adk-kotlin` projects do not pull in `adk-java` transitively:

### Maven

```xml
<dependency>
  <groupId>com.google.adk</groupId>
  <artifactId>google-adk-groovy</artifactId>
  <version>2.0.1-SNAPSHOT</version>
</dependency>
```

### Gradle

```groovy
implementation 'com.google.adk:google-adk-groovy:2.0.1-SNAPSHOT'
```

Because the transformation is registered via `META-INF/services/org.codehaus.groovy.transform.ASTTransformation`, simply having the JAR on the compile/runtime classpath activates the DSL automatically.

## Before & After

**Standard Java builder syntax:**

```java
LlmAgent agent = LlmAgent.builder()
    .name("weather_agent")
    .model("gemini-4-hydrogen")
    .instruction("Answer weather questions concisely.")
    .generateContentConfig(
        GenerateContentConfig.builder()
            .temperature(0.2f)
            .thinkingConfig(
                ThinkingConfig.builder()
                    .includeThoughts(true)
                    .thinkingBudget(1024)
                    .build())
            .build())
    .build();
```

**With `google-adk-groovy`:**

```groovy
import com.google.adk.agents.LlmAgent

def agent = LlmAgent {
  name 'weather_agent'
  model 'gemini-4-hydrogen'
  instruction 'Answer weather questions concisely.'
  generateContentConfig {
    temperature 0.2f
    thinkingConfig {
      includeThoughts true
      thinkingBudget 1024
    }
  }
}
```

## Supported DSL Features

### Command expressions & property assignment

Both fluent command expressions and `=` property-assignment syntax work inside builder closures:

```groovy
def agent = LlmAgent {
  name = 'weather_agent'
  model = 'gemini-4-hydrogen'
  instruction 'Be helpful.'
}
```

Local variables and closure parameters are never shadowed (`def x = ...` and assignments to declared locals stay untouched).

### Nested property-closure sugar

When a single-argument builder method accepts another ADK or Google GenAI builder-backed type unambiguously, you can omit the inner class name:

```groovy
def app = App {
  name 'my_app'
  rootAgent LlmAgent {
    name 'root'
    model 'gemini-4-hydrogen'
  }
  resumabilityConfig {
    resumable true
  }
}
```

### Parameterized builders

Classes whose `builder(...)` factory accepts leading arguments take them before the trailing closure:

```groovy
def session = Session('session-123') {
  appName 'my_app'
  userId 'user-1'
}

def derived = RunConfig(existingConfig) {
  maxLlmCalls 25
}
```

### Nested classes, qualified calls, and `AgentExecutor`

- Nested classes: `Question.Choice { ... }` or `import com.google.adk.classifiers.Question.Choice` followed by `Choice { ... }`.
- Fully qualified calls: `com.google.adk.agents.LlmAgent { ... }`.
- Direct `Builder` fallback: classes like `AgentExecutor` (which expose a `public static class Builder` without a static `builder()` method) also work as `AgentExecutor { ... }`.

### Full `@CompileStatic` support

The AST transformation rewrites DSL calls into `<Target>.builder(...).tap { ... }.build()` during `CompilePhase.CANONICALIZATION`, prior to static type checking. As a result, `@CompileStatic` statically validates every builder setter and return type with zero runtime reflection overhead.

### ADK for Kotlin (`adk-kotlin`) support

`google-adk-groovy` works identically with `adk-kotlin`'s Java-interop builders under `com.google.adk.kt.*` (`@JvmStatic fun builder()` / `Builder.build()`) in both dynamic Groovy and `@CompileStatic`:

```groovy
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part

def agent = LlmAgent {
  name = 'kt_agent'
  model myKotlinModel
  instruction 'Be concise.'
  generateContentConfig {
    temperature = 0.2f
    systemInstruction new Content('system', [Part { text = 'Helpful assistant' }])
  }
}
```

### IntelliJ IDEA GDSL Support

`adk-builders.gdsl` is bundled at the root of the JAR to provide IDE autocomplete and type resolution for ADK/GenAI builder closures, property assignments, and nested property closures in IntelliJ IDEA.
