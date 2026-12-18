# Changelog

## [2.0.1](https://github.com/google/adk-java/compare/v2.0.0...v2.0.1) (2026-12-18)


### Bug Fixes

* **models:** warn when the stream aggregator drops a different call ([467437a](https://github.com/google/adk-java/commit/467437a06c9cd3b18e5b01ae160d06afa86569d8))
* **sessions:** fix appendEvent stale tracking, missing-session error, and delta snapshot ([4e98c7b](https://github.com/google/adk-java/commit/4e98c7b58a5cdf627cafe8af434b15249bcb30ba))
* **sessions:** fix protobuf Duration codec in PythonEventFormat ([ef5a123](https://github.com/google/adk-java/commit/ef5a1237c0a70a36d454ab387958bdd26b2fa55b))
* **sessions:** fix SQLite concurrent migrate, failed V1 recovery, and lazy migrator loading ([041b902](https://github.com/google/adk-java/commit/041b9023d63908474dcd3e11389d4517147d4910))
* **sessions:** redact DEBUG failure logs and remove hot-path store lock ([dfd384f](https://github.com/google/adk-java/commit/dfd384f92ef94c3982f5bb4fb13569b2333c2af9))
* **sessions:** retry Flyway baselineOnMigrate history-table creation race ([0ad194b](https://github.com/google/adk-java/commit/0ad194b2a46e4e15414392ccc2d77e5f0f8ee3d7))
* **skills:** discover resources in executable JAR classpaths ([dc89397](https://github.com/google/adk-java/commit/dc89397d2cf6c5585c79f7da1d6976c5bd61b1a3)), closes [#1895](https://github.com/google/adk-java/issues/1895)
* **spring-ai:** preserve reasoning content across model turns ([a4cab42](https://github.com/google/adk-java/commit/a4cab42d3a09446fb5421aa9bae5eb066062c6b7))
* **tokt:** keep name-derived live capabilities on Java models ([e932a95](https://github.com/google/adk-java/commit/e932a9519eb75ed9bdf5e806f40113aa51fdb6b9))
* treat Gemini names without a version number as current models ([e388bd0](https://github.com/google/adk-java/commit/e388bd0d47589fb80b77574df3d866e8818c4e5f))
* write few-shot examples the way ADK Python does ([9218108](https://github.com/google/adk-java/commit/92181083949da9bdb71a632b5815ad6913b3cdf1))

## [2.0.0](https://github.com/google/adk-java/compare/v1.16.0...v2.0.0) (2026-12-11)


### ⚠ BREAKING CHANGES

* **codeexecutors:** ContainerCodeExecutor now runs each execution in a fresh hardened container by default (no network, read-only rootfs with 64 MiB /tmp, 512 MiB memory, 128 PIDs, 60s timeout, all Linux capabilities dropped). Call setNetworkEnabled(true) to allow network access or setStrictSandbox(false) to restore the previous shared unrestricted container.
* **agents:** `config_path` in YAML agent configs (`AgentTool` and `sub_agents`) now rejects absolute paths (including paths inside the agent directory), relative paths escaping the parent directory, and symlinks whose target resolves outside the parent directory (for example, Bazel runfiles trees). Previously, in-bounds absolute paths and escaping symlinks loaded without a deprecation warning. In-bounds symlinked config files also now resolve nested relative `config_path` values from the symlink target's canonical directory. Migration: replace absolute `config_path` values with paths relative to the parent config, and keep referenced YAML files (and symlink targets) inside the agent directory rather than symlinking outside it.
* **dev:** adk.agents.confine-to-source-dir now defaults to true, so CompiledAgentLoader skips compiled class directories whose real path is outside source-dir (including symlinks and out-of-tree build-output-dirs). Set adk.agents.confine-to-source-dir=false to opt out.

### Features

* **a2a:** add a policy for which file URIs reach the model ([f876bbf](https://github.com/google/adk-java/commit/f876bbfe6d0039fc8c6aa9c9cf2e5459aabe9757))
* **a2a:** allow file URIs that point at the session's own artifacts ([1af9718](https://github.com/google/adk-java/commit/1af971890998ed14f65854d944047a019178d26f))
* **a2a:** let agents choose which file URIs reach the model ([4c7ff26](https://github.com/google/adk-java/commit/4c7ff26c6a4a968533a8999efa29aefb2bc60348))
* **codeexecutors:** enable ContainerCodeExecutor strict sandbox by default ([7225159](https://github.com/google/adk-java/commit/722515948565c7c5a4a6486239653c6386ccc1b0))
* **dev:** confine CompiledAgentLoader to source-dir by default ([e84e8cc](https://github.com/google/adk-java/commit/e84e8cc832aedce598da3c07d06efcb9467d934c))
* let a file URI policy trust the app's own URI schemes ([e163eba](https://github.com/google/adk-java/commit/e163ebae6160a6ebbcf5d53c81cd6207affd0fd0))
* let a Runner subclass set the file URI policy ([b0d2b76](https://github.com/google/adk-java/commit/b0d2b76f1884a2ec68c3f618d17c2dccf56795aa))
* **models:** tag the hosting runtime in tracking headers to Google APIs ([13ce6e3](https://github.com/google/adk-java/commit/13ce6e3d96ebaa9b9ad84198e50ed81e6aab14f3))
* support Gemini 3.x computer use actions and safety confirmation ([5038674](https://github.com/google/adk-java/commit/5038674a6ee35afa8c1068fdb7acac2d010dcfa0))
* **telemetry:** trace each model call in a generate_content span ([7a89f3f](https://github.com/google/adk-java/commit/7a89f3fddadadd7a010561113c1a9305b2c2d7a3))
* **tokt:** upgrade to ADK Kotlin 2.0.0 and map code execution and response scheduling ([8277bea](https://github.com/google/adk-java/commit/8277beaac531d67246715149cb76e12c7ee0bb99))
* upgrade google-genai to 2.7.0 ([daa5eba](https://github.com/google/adk-java/commit/daa5eba5a383006f1d638adbb0a2190d2b21e8a0))
* **workflow:** compact history per isolation scope ([012c1f8](https://github.com/google/adk-java/commit/012c1f80ff300c0e02b888d0f104329d2b7c1313))
* **workflow:** default an `LlmAgent` node without a mode to single-turn or chat ([d178488](https://github.com/google/adk-java/commit/d178488573fe32c9808ca1e43caee9fa7fceb238))
* **workflow:** let a delegator go on after its task hands off ([7a24630](https://github.com/google/adk-java/commit/7a246303c2d677f92ea78a03eb67b655bd261496))
* **workflow:** let LlmAgent nodes set a retry policy and timeout ([4209d9d](https://github.com/google/adk-java/commit/4209d9d12ada2cd46b0b2ad7b6cc8929c7843178))
* **workflow:** mark the workflow, node and agent mode APIs stable ([777f98e](https://github.com/google/adk-java/commit/777f98ef43030f3209ce60eca39e044667bb2a7d))
* **workflow:** resume a paused task under a root agent through the agent that delegated it ([055eeea](https://github.com/google/adk-java/commit/055eeeade8119cdf6533567cfffb22b847f606f3))
* **workflow:** run a transfer beside task delegations once the tasks answer ([14cb410](https://github.com/google/adk-java/commit/14cb410e38dfcf1a045bc74f5fc765e33d0374f9))
* **workflow:** run agent trees with modes in AgentTool as workflow nodes ([0434e4b](https://github.com/google/adk-java/commit/0434e4be402dd9cd32c11a11c9e30197738164f3))
* **workflow:** run an `LlmAgent` passed as the app's root node as a workflow node ([76be580](https://github.com/google/adk-java/commit/76be5807b5370e60f82211d1ada865ed8a9f488d))
* **workflow:** scope a task root node's run to its task ([d455a4b](https://github.com/google/adk-java/commit/d455a4b2712b28a9287dd49d8c1b06c5da6d219c))
* **workflow:** trace workflows and nodes as invoke_workflow and invoke_node spans ([dc74171](https://github.com/google/adk-java/commit/dc741710bf044f6cb5a3a0184d91d1a960f3b86a))


### Bug Fixes

* **a2a:** call the remote agent after a callback that only updates state ([7e0aec9](https://github.com/google/adk-java/commit/7e0aec96469081643cea3bcc520f23f97a882407))
* **a2a:** carry thought signatures on typed data parts ([edfe4bd](https://github.com/google/adk-java/commit/edfe4bdf74a69e829b923346530413490207f6a7))
* **a2a:** convert server-side tool call and response parts ([e8a88b1](https://github.com/google/adk-java/commit/e8a88b1cd452a310bbd7baf6d0bea9e498451fb6))
* **a2a:** keep A2A data out of PartConverter exceptions ([74aec1e](https://github.com/google/adk-java/commit/74aec1ecead6916f64b9a67570fcdf33eb30ea88))
* **a2a:** keep an update's error code when none of its parts convert ([e7b7439](https://github.com/google/adk-java/commit/e7b743981424c7dcf3649f708965e2a81fe16ad9))
* **a2a:** keep peer bytes out of the dropped-metadata debug log ([b0403d7](https://github.com/google/adk-java/commit/b0403d7fdfa8d4a6fb8d87cdc0b97716f1fe6b02))
* **a2a:** keep streamed chunks' metadata on the merged event ([0239ff0](https://github.com/google/adk-java/commit/0239ff08a4f8e52500cecd47b91fe905b5444f26))
* **a2a:** log only the exception type when JSON parsing or serializing fails ([7340495](https://github.com/google/adk-java/commit/73404953c102ac7dd523defa226c256d731a2eae))
* **a2a:** resume a paused remote task on a text reply ([0a0c617](https://github.com/google/adk-java/commit/0a0c617754e3d7e65762fc3c111c9772c717a677))
* **a2a:** send on parts read from a peer ([5fe2bfb](https://github.com/google/adk-java/commit/5fe2bfb48de8622785efd10ab3402946b0a68e50))
* **a2a:** stop passing caller-chosen file URIs to the model by default ([5a246ce](https://github.com/google/adk-java/commit/5a246ce414b0adfc671e4ffe965b8e75c6c16441))
* **agents:** block path traversal in config_path resolution ([280ae21](https://github.com/google/adk-java/commit/280ae211be9b3f237d7d2ee13a896df0a73dd2b5))
* **agents:** list transfer targets in `transfer_to_agent` for node agents ([91214e3](https://github.com/google/adk-java/commit/91214e37865a75423b9337ac0408b510a19fb93b))
* **artifacts:** ensure thread safety in InMemoryArtifactService under concurrent access ([cc2afc0](https://github.com/google/adk-java/commit/cc2afc0e66493f3042bc9f088616893850df4740))
* check caller file URIs against a policy before they reach the model ([84bf62e](https://github.com/google/adk-java/commit/84bf62efa8d62a995dcda380e05f0905ac2df5ff))
* check live content and history against the file URI policy ([e893db0](https://github.com/google/adk-java/commit/e893db0fd452e9574e14c52338df17c7724d6605))
* **core:** preserve nested null values when deep-merging state deltas ([3501200](https://github.com/google/adk-java/commit/35012001a177e4618cfb3ac0af2ea232706fb58e))
* **dev:** keep caller state out of app- and user-scoped state ([da1c35d](https://github.com/google/adk-java/commit/da1c35d3d68d8d27c11bb216058e436e3febc62a))
* **dev:** show runs without a model call in the session trace view ([a1ad163](https://github.com/google/adk-java/commit/a1ad163666eaef35c9843a2bd6874852014ae35a))
* **live:** send tracking headers on connections through caller-supplied clients ([c18808c](https://github.com/google/adk-java/commit/c18808cdbf4994da453ee127e4cd98d0a91ed8b2))
* **models:** end a streamed Chat Completions turn with one final response ([5753fed](https://github.com/google/adk-java/commit/5753fed7dc2197824f84a04fafad59b42dd64ad0))
* **models:** keep tracking headers working when getenv is denied ([6cf13c8](https://github.com/google/adk-java/commit/6cf13c84fad4e6521f76a730a4b85f12ad9ccaa4))
* **models:** leave part metadata out of Vertex AI requests ([844d724](https://github.com/google/adk-java/commit/844d7244ac7139234417fa9e678d2b6e7d0cc905))
* **models:** use the shared StreamingResponseAggregator in Spring AI ([0545e27](https://github.com/google/adk-java/commit/0545e2760d5e8d6e0da3052d2cf386573746603b))
* **plugins:** close BigQuery llm_request spans in live and short-circuited runs ([75d4c62](https://github.com/google/adk-java/commit/75d4c6291e3c2a0d21939e6b79a2eecb8451c261))
* **plugins:** prevent BigQuery model error self-loops and preserve 0ms latency ([036cdce](https://github.com/google/adk-java/commit/036cdce4a9deca0094b92f29cb0da3d47d2f310e))
* **runner:** route the next turn to a transfer target that has not replied ([6c60422](https://github.com/google/adk-java/commit/6c604227f00326352b195d0059603ff22863b8c6))
* **skills:** treat YAML and UTF-8 skill resources as text ([4157f4a](https://github.com/google/adk-java/commit/4157f4ab705eb475ce6c1b0cd449169bb5feb583))
* **spring-ai:** warn when a ChatModel's default options are not ToolCallingChatOptions ([805b4bd](https://github.com/google/adk-java/commit/805b4bd1256730ddeeb58f7399e6b1e2921aa0bf)), closes [#1731](https://github.com/google/adk-java/issues/1731)
* **telemetry:** describe a failed span's ERROR status as class and message ([81bf7b8](https://github.com/google/adk-java/commit/81bf7b83e5bfb2887116cdbd5bba2a830b31c42a))
* **telemetry:** match Python's schema v1 span attributes ([bf83902](https://github.com/google/adk-java/commit/bf83902127adebb194d5ed8dc7e8bbecf4616738))
* **tokt:** preserve Java-added tools on Kotlin requests ([59f5891](https://github.com/google/adk-java/commit/59f5891c9cd4a003cfa7262c4748187ded9a3065))
* **tools:** include code and code output in AgentTool's result ([c35ee94](https://github.com/google/adk-java/commit/c35ee94528b306a0a8ff423ac774e10f5f2e23c9))
* **tools:** let set_model_response retry a value outside its enum ([015d2c8](https://github.com/google/adk-java/commit/015d2c8fd956796ecd022dc0a653a88f122accd9))
* **tools:** read AgentTool's result from the run's last content and error ([1d60d33](https://github.com/google/adk-java/commit/1d60d33f4ccf923fd23ae89bfa756f59f1c6a665))
* **tools:** return a sub-agent's error message from AgentTool ([9153d34](https://github.com/google/adk-java/commit/9153d34488d45d57abb67d00aa07bb763bb34ef0))
* **workflow:** don't wait on a call that an agent node's own tool answered ([4fa69e9](https://github.com/google/adk-java/commit/4fa69e93aad838a8d16e93c4a96429676888e0d2))
* **workflow:** keep an earlier call's answer in a mode agent's history ([05fb3ba](https://github.com/google/adk-java/commit/05fb3ba868ba7f64729079ee02ddc91780bae2cb))
* **workflow:** keep the node's branch for agents run inside a node ([1d852e5](https://github.com/google/adk-java/commit/1d852e543f88a8e60ec26d432b467b89c1c01f60))
* **workflow:** let a reply join any scoped run that waits on the user ([fda71a2](https://github.com/google/adk-java/commit/fda71a2ea6609c19500b169b7d8896208c0d8c56))
* **workflow:** pass a reply to a task while its delegator's call is open ([b6ab6b4](https://github.com/google/adk-java/commit/b6ab6b479b5ced8b8ad1e2173046709bd0193fec))
* **workflow:** read a small whole number in a message's JSON as an Integer ([1e3840a](https://github.com/google/adk-java/commit/1e3840a9a0f1399afa66fd12c70c54e93670ffbf))
* **workflow:** reject INTEGER outputs connected to NUMBER inputs ([91eeda3](https://github.com/google/adk-java/commit/91eeda346ac1f4c46d3527f503a694b8f0f7bd68))
* **workflow:** run chat and task agents in nested workflows ([06c871a](https://github.com/google/adk-java/commit/06c871a3b79b0d728cb4029d200fafddecace9fd))
* **workflow:** start the next delegation round only after the task's answer is stored ([15f6046](https://github.com/google/adk-java/commit/15f604648cfbc626b5833a9e86623deef8e07682))
* **workflow:** stop rerunning finished waitForOutput nodes on every resume ([218b66d](https://github.com/google/adk-java/commit/218b66daaa49bf383c1d2c07444e35f322105347))


### Documentation

* **examples:** run Gemini examples with gemini-4-hydrogen on Vertex AI ([ee60bcc](https://github.com/google/adk-java/commit/ee60bcc19fc7e640e107085b617c8825ce6b14da))

## [1.16.0](https://github.com/google/adk-java/compare/v1.15.0...v1.16.0) (2026-11-30)


### Features

* **dev:** refresh the bundled Development UI to adk-web 1.0.7 ([cb0c9b0](https://github.com/google/adk-java/commit/cb0c9b08f33de9a6cd2bb0dae6c082ba9c5e6a2c))
* **dev:** serve the development endpoints under /dev/apps ([6b1fba6](https://github.com/google/adk-java/commit/6b1fba60fb54a8bd121013e3f887cb5d68f97472))
* fill in schema defaults for omitted properties ([d9e5f86](https://github.com/google/adk-java/commit/d9e5f86016d87e766877305ca2c744321ae526b6))
* **live:** end a SequentialAgent step when the model calls task_completed ([2fb4841](https://github.com/google/adk-java/commit/2fb484187b23c20061670db5fc40200dc9902909))
* **live:** run before- and after-model callbacks in live runs ([53e15db](https://github.com/google/adk-java/commit/53e15db903a0a10e9475ba1eb2cbca4037e4c029))
* **tokt:** build the live request an ADK Java model connects with ([cdaa3e8](https://github.com/google/adk-java/commit/cdaa3e8fd8fa53df9b22b5fdb28944c4a43a16b4))
* **tokt:** close and cancel a Java model's live connection without hanging or leaking ([548d0a1](https://github.com/google/adk-java/commit/548d0a13bb4fd103da2a766dfb801355fc6bfcd2))
* **tokt:** map RunConfig toolExecutionMode across the Kotlin engine interop ([c7d7685](https://github.com/google/adk-java/commit/c7d7685950c7edc1e959ae4aeaf01b759b83df03))
* **tokt:** open a Kotlin LiveConnection on an ADK Java model ([deb8001](https://github.com/google/adk-java/commit/deb80010de6cccd85cd67250243bd487af5da51c))
* **workflow:** add isolation scopes for workflow nodes ([524312e](https://github.com/google/adk-java/commit/524312ebf3fe38f2b879dd6174e57eab099acbce))
* **workflow:** add the CHAT agent mode ([d2eb12f](https://github.com/google/adk-java/commit/d2eb12f8aa1fcbb4eb1a3ce227ab8ba7e9ee19de))
* **workflow:** add the TASK agent mode ([43d5bfa](https://github.com/google/adk-java/commit/43d5bfab67b50991893f7e47a9743f85c0b296f1))
* **workflow:** call SINGLE_TURN sub-agents as tools ([55673d2](https://github.com/google/adk-java/commit/55673d290315a9e8c7aa26f93c37f9763a327c6d))
* **workflow:** check a FunctionNode body's emitted state against the state schema ([e0d6c2a](https://github.com/google/adk-java/commit/e0d6c2ae78e1de11b005920b51d38f5bc38caec1))
* **workflow:** check a workflow's output against its output schema ([a04a400](https://github.com/google/adk-java/commit/a04a400765e160f9d0eb2a89dac63ad800d5ae62))
* **workflow:** check emitted event and tool node state deltas against stateSchema ([006e5d5](https://github.com/google/adk-java/commit/006e5d5fbd223635b434aa29b8578afbce3c2f7a))
* **workflow:** check FunctionNode builder schemas and dynamic child input ([e97c0b4](https://github.com/google/adk-java/commit/e97c0b41e3b159b30bf9fe46b97403492ccbd8df))
* **workflow:** check node Context.state() writes against the state schema ([13cc923](https://github.com/google/adk-java/commit/13cc92340d9bd47fb64ac552cded68f8d9c6fb20))
* **workflow:** check node input and output against their schemas at run time ([bb8d31a](https://github.com/google/adk-java/commit/bb8d31a7f2b8ca2eaf16d5b42c88ccd37434bb4d))
* **workflow:** continue a waiting task with the user's reply ([75d8990](https://github.com/google/adk-java/commit/75d8990e2578e294620805765ec3843b64a2b7b9))
* **workflow:** delegate tasks to TASK sub-agents ([f4c3d02](https://github.com/google/adk-java/commit/f4c3d026e95ece5b5ff05e52684152af636cd0a4))
* **workflow:** follow parent and peer handoffs as workflow nodes ([f81468c](https://github.com/google/adk-java/commit/f81468ceb0e60af7d1f3762fb568a993cefd3ad3))
* **workflow:** keep each agent's history to its isolation scope ([8eb4d8f](https://github.com/google/adk-java/commit/8eb4d8f75fefd6d97cc6e38bd1ab37a34b156083))
* **workflow:** read a user message on typed FunctionNode ports ([7873fab](https://github.com/google/adk-java/commit/7873fabf11202657d072559973f55e4753090505))
* **workflow:** read numbers, booleans, chars and enums strictly in FunctionNode ports ([3cabda8](https://github.com/google/adk-java/commit/3cabda8909206451a8066bf482ed01d7bd1ea78b))
* **workflow:** read OptionalInt, OptionalLong and OptionalDouble fields like their primitives ([677e87a](https://github.com/google/adk-java/commit/677e87a62fbb4278908e4e7510d0beebb4a92c8a))
* **workflow:** reject agent names that can't be node names when they run as nodes ([b51541a](https://github.com/google/adk-java/commit/b51541a001fd97c084c12a971a7f9d05e272dfd3))
* **workflow:** reject unknown keys in genai and event FunctionNode ports ([4b6a0e0](https://github.com/google/adk-java/commit/4b6a0e08bae9c6d0b4be32655fe2db38d585867e))
* **workflow:** resume paused peer and parent handoff targets ([6f6204d](https://github.com/google/adk-java/commit/6f6204d7dfb24c1ebdecceac6b6f4ea847efabe1))
* **workflow:** run a sub-agent handoff as its own workflow node ([9f0bdf7](https://github.com/google/adk-java/commit/9f0bdf7545ede2db8d2e27eee881f7b5407d29bf))
* **workflow:** start no other node while a task node waits ([71b7b75](https://github.com/google/adk-java/commit/71b7b758750f3415a339b932d6d77243b0082bb0))


### Bug Fixes

* **a2a:** keep a message reply that reports only an error code ([c34785c](https://github.com/google/adk-java/commit/c34785ce7f6502247c0d15dc3302a13696a0e6ca))
* **a2a:** read ADK metadata where ADK Python writes it ([6462197](https://github.com/google/adk-java/commit/64621971b7af781f305e930ef648b2031f08c0e4))
* **agents:** start the next sub-agent only after the previous one is persisted ([748a8fc](https://github.com/google/adk-java/commit/748a8fc7dba3a142288402aecdccae5938db6eb3))
* **dev:** end a failed /run_sse stream with an error event ([3aee8ad](https://github.com/google/adk-java/commit/3aee8ad14868172d319f8f8b8547b323122cc29f))
* **dev:** find tool-response traces by event id ([c817b1f](https://github.com/google/adk-java/commit/c817b1f76c9c029d9c097e25212b3b3e3fcb7ec7))
* **flows:** keep one event id across the chunks of a streamed reply ([0a1b0ac](https://github.com/google/adk-java/commit/0a1b0ac39cae4840979dc122db62a7547ae00a66))
* **flows:** pass ReadonlyContext when resolving tools on confirmation resume ([523e6d3](https://github.com/google/adk-java/commit/523e6d3cf9f466ba886580112acf0a5cfa592131))
* **live:** aggregate input and output transcriptions per utterance ([baff0dd](https://github.com/google/adk-java/commit/baff0dd2028a951d9e99d4d964886f0cd8f34ce8))
* **live:** carry grounding metadata onto live responses ([5a0da74](https://github.com/google/adk-java/commit/5a0da74984822199434fc384e1c8932380d33a6b))
* **live:** close the connection when the model stream ends ([a854669](https://github.com/google/adk-java/commit/a854669e85e6630309d1944920d2af2c48896a1e))
* **live:** keep the live call up when a tool sets endOfAgent ([67bd999](https://github.com/google/adk-java/commit/67bd999e5bcb0948ceffee20d74bf9769df2739c))
* **live:** keep unsent requests queued and copy them only to running tools ([c736e2b](https://github.com/google/adk-java/commit/c736e2bde1aa1656f8862021599426a1abf69ae9))
* **live:** pass built-in tools and safety settings to live connections ([ebbbdc5](https://github.com/google/adk-java/commit/ebbbdc542bb65b75aaac38060246139a20bf62b7))
* **live:** save user content sent during a live run to the session ([8e612c6](https://github.com/google/adk-java/commit/8e612c67f08bb302f911d94127d14ae5b41db54c))
* **live:** send each tool result once after an agent transfer ([2292891](https://github.com/google/adk-java/commit/229289117c9cf2789497e237201db05510ab13c8))
* **live:** use dedicated audio and video fields for Gemini 3.x Live models ([f1cc889](https://github.com/google/adk-java/commit/f1cc889194448b21241e4b0bbcf39591ebb14019))
* **models:** build one final streamed response from the whole stream ([d9095f5](https://github.com/google/adk-java/commit/d9095f54d9c123370c34f310033709536ba338a1))
* **models:** fix how streamed function call chunks are assembled ([d30bca4](https://github.com/google/adk-java/commit/d30bca47253f28e2dc864a221494bcea6f3e1d47))
* **models:** keep a streamed function call where it started ([5f3f599](https://github.com/google/adk-java/commit/5f3f5996e54520c93ea5b94816222066982c0e3a))
* **models:** run a repeated streamed function call once ([6ffa1f0](https://github.com/google/adk-java/commit/6ffa1f09fb3a31eeeb6dd3bcf0be369f8abbaef5))
* preserve explicit null arguments in MCP tools ([562e43d](https://github.com/google/adk-java/commit/562e43dcdb1060af0ac428d6fb518ed29afb8e97))
* prevent ComputerUseToolset from registering every computer action twice ([a25c306](https://github.com/google/adk-java/commit/a25c3061531f9fb24a6004d51292fefddf601dad))
* **runner:** route beforeRun early-exit events through onEvent callbacks and persist them ([aa183f8](https://github.com/google/adk-java/commit/aa183f8b80f4bf19c7e3cc66061d5cede6674251))
* **runner:** run plugin beforeRun, onEvent and afterRun callbacks in runLive ([78500b7](https://github.com/google/adk-java/commit/78500b7e546c7fa37f25138c30b4322f7cb96025))
* **sessions:** let callers ignore State.compute and merge results ([77b32c3](https://github.com/google/adk-java/commit/77b32c3c92c0ad2a7c30c3e973bebb1fc876e2cf))
* **summarizer:** skip compaction when the summary is unusable ([6c3381f](https://github.com/google/adk-java/commit/6c3381fc5000609deda747f59af32d99087db4de))
* **workflow:** align quoted enum handling across resume answers, parallel nodes and anyOf schemas ([99ca4f2](https://github.com/google/adk-java/commit/99ca4f2da314ad4d92e5091831d7ac569de8450c))
* **workflow:** end an agent node's turn when a FunctionTool requests confirmation ([2e5859d](https://github.com/google/adk-java/commit/2e5859d735e73853f093745b65766c108b6fbee6))
* **workflow:** fail an agent node when a confirmed tool fails ([b7dc204](https://github.com/google/adk-java/commit/b7dc20409fae459faf48e98eabf8f349e7597a6b))
* **workflow:** keep a node's message output a message after a resume ([8dbdaac](https://github.com/google/adk-java/commit/8dbdaac7f5be0c23f9f0fed04bce93bd1de8df43))
* **workflow:** keep an agent node waiting on unanswered long-running calls ([a03b3bf](https://github.com/google/adk-java/commit/a03b3bf41387d9272dee64c2ce0001dc7530f12e))
* **workflow:** keep an agent passed to rootNode as the app's root node ([38dadb1](https://github.com/google/adk-java/commit/38dadb1439558f817daf9daff3b1676aa3f808b2))
* **workflow:** let a type take its own output, including keys it writes but never reads ([e075cdf](https://github.com/google/adk-java/commit/e075cdf7b4343ebfbd229647d12e5c39315d3ee5))
* **workflow:** make node state's map views read-only and clear() throw ([b2572c1](https://github.com/google/adk-java/commit/b2572c1b3955ae6950b712e865abc082403aa084))
* **workflow:** preserve a message output on events that also carry content ([ba9826c](https://github.com/google/adk-java/commit/ba9826cf3da39c51a9b283a610fecd76909d16f1))
* **workflow:** read numbers in a message's JSON as ADK Kotlin does ([86296cb](https://github.com/google/adk-java/commit/86296cb02d10fd5be6d5256592018345e047ee50))
* **workflow:** read RequestInput answers as their response schema reads them ([1a5e831](https://github.com/google/adk-java/commit/1a5e8314f443b7f011ed8c2610f22f78a8cdc85f))
* **workflow:** rerun the model when a failed LlmAgent node retries ([d910c57](https://github.com/google/adk-java/commit/d910c571d0cf063acb608274b086fcaf27d7a256))
* **workflow:** resume agent nodes that pause after a sub-agent handoff ([f94b028](https://github.com/google/adk-java/commit/f94b028a74093091bd574da342fe3d1e491da3df))
* **workflow:** stop a node attempt's work before the attempt ends ([9c53730](https://github.com/google/adk-java/commit/9c53730cb8da602bac7f527a38f6443377e8d298))
* **workflow:** unify node schema checks and fix messages in maps ([0fd7201](https://github.com/google/adk-java/commit/0fd7201392d53de1f3f1b1fba894416c81f7bb13))


### Performance Improvements

* **models:** join streamed string arguments once ([a2c45f3](https://github.com/google/adk-java/commit/a2c45f3e951a82c57211fe3836f8779601f23da6))


### Reverts

* Revert MCP SDK version update from 2.1.0 back to 2.0.0 ([dde4b23](https://github.com/google/adk-java/commit/dde4b23de69b3ffb16393217b195bb0b056c4bb8))


### Documentation

* **examples:** accept user messages as String in first workflow nodes ([1bb1a7f](https://github.com/google/adk-java/commit/1bb1a7f8a26e128f12ff87a7266a179ba60dbd40))
* **examples:** add samples that call single-turn sub-agents as tools ([e8d177e](https://github.com/google/adk-java/commit/e8d177e9df13d7151166aeb2f52d92096379ae1b))
* **examples:** add samples that run task agents ([6a98dc6](https://github.com/google/adk-java/commit/6a98dc67b14b4547b686c3213ba8ba96b87c9409))
* **examples:** ask for human input from function nodes ([7b545e1](https://github.com/google/adk-java/commit/7b545e1634e07be2fc0f11877942a508b20f1c75))
* **examples:** send messages from function nodes with emit ([80075e5](https://github.com/google/adk-java/commit/80075e50f0993af2f5791702972bfc8aee2245b2))
* **examples:** use function nodes for state, route and gate steps ([26ed2c3](https://github.com/google/adk-java/commit/26ed2c30c31df8170224833cf80f937d3271c59f))

## [1.15.0](https://github.com/google/adk-java/compare/v1.14.0...v1.15.0) (2026-11-18)


### Features

* add FunctionNode, a workflow step with typed Java ports ([d627147](https://github.com/google/adk-java/commit/d627147b0ee620119cb2293776ad8acf0d7c7b65))
* add TypeReference ports and a build-time port check to FunctionNode ([01f899f](https://github.com/google/adk-java/commit/01f899fb84ae76bb618b8272c3ce5fcad63ff37e))
* check workflow edges by assignability ([a0cc1dc](https://github.com/google/adk-java/commit/a0cc1dcd0ba2d2337124d5f009860cf6a48f172b))
* **classifiers:** add ClassifierNode for workflow routing ([61e0eb8](https://github.com/google/adk-java/commit/61e0eb80f4b7bcdabb21637141d7936d3e4053e3))
* **classifiers:** add LlmClassifier backed by BaseLlm ([f3e1cea](https://github.com/google/adk-java/commit/f3e1ceadf17943caa66d1be4aa41e54ae0234bd2))
* **classifiers:** add the experimental Classifier interface and its question and answer types ([739c231](https://github.com/google/adk-java/commit/739c2315b2b07cf389ca048cbbbc4d2c8f94d603))
* **classifiers:** read and write questions and answers as JSON ([ef5f798](https://github.com/google/adk-java/commit/ef5f798dc46d7a6eaec4e02e7f9774af72b0c438))
* **dev:** serve workflow graph images ([677557b](https://github.com/google/adk-java/commit/677557b536df515bb160aef94fecc289173936cd))
* hide another node's input from an agent node ([0f1b2c8](https://github.com/google/adk-java/commit/0f1b2c82071b97e139f9d3f2e39d0ea3b3ff7803))
* infer schemas for FunctionNode ports ([020c95c](https://github.com/google/adk-java/commit/020c95ccf35506abca8700a32a7e61fb40a20ca7))
* keep a `SINGLE_TURN` `LlmAgent` node to its own node path ([f14e184](https://github.com/google/adk-java/commit/f14e18457cc6f94d177a6bcb1e7e941ab0bd9fc7))
* let models report whether they take an output schema with tools ([5ce839b](https://github.com/google/adk-java/commit/5ce839b44c6860cefcd1b689d682326df1142bd8))
* make a `SINGLE_TURN` `LlmAgent` node's answer its output ([d122338](https://github.com/google/adk-java/commit/d12233836c5bc858037fd0315ca5c562cd999218))
* **mcp:** add opt-in `CallToolResultMapper` for tool results ([4dfe0b5](https://github.com/google/adk-java/commit/4dfe0b57fe2a5548cc9a49d1e06e87ad8b85713e))
* **models:** bring Claude to parity with ADK Python ([62003c1](https://github.com/google/adk-java/commit/62003c129466658d40316728b0bbb4b98578b1b5))
* run a `SINGLE_TURN` `LlmAgent` node on its node input ([e264177](https://github.com/google/adk-java/commit/e264177a8099d144eeb671b8d25c904041f76074))
* run a `SINGLE_TURN` `LlmAgent` node without history by default ([8e56693](https://github.com/google/adk-java/commit/8e5669307d3a0e89e946073e01c61fe21d0adab2))
* **tokt:** carry transcriptions and turnComplete across the interop ([30edd99](https://github.com/google/adk-java/commit/30edd998914c6412276d1b9c4b72dcdfb9f97976))
* **tokt:** convert speech and transcription configs ([ab34617](https://github.com/google/adk-java/commit/ab34617775820fc67dcec423711fe8674353e23b))
* **tokt:** run agents through the ADK Java runner's runLive ([3582f1a](https://github.com/google/adk-java/commit/3582f1a688eff82aeff5fec2eb2191a7acb0cd11))
* **tokt:** send blobs and run a held session through runLive ([1f1537d](https://github.com/google/adk-java/commit/1f1537dc8c8662b9c4081b5eed40cba5e4851a76))
* **tokt:** stream a Flowable FunctionTool in a live run ([42b2f9c](https://github.com/google/adk-java/commit/42b2f9c3258fbdb197eee3c4edc8f539052467a0))
* **workflow:** add JoinNode.create for a join that needs only a name ([d100738](https://github.com/google/adk-java/commit/d100738a62cf5ebf631ba9a6c288406cd999eb79))
* **workflow:** ask the user to approve a FunctionNode run ([1b11290](https://github.com/google/adk-java/commit/1b112908408a0a1219a40cbb86264db58478e835))
* **workflow:** check an untyped enum on an edge as the number or boolean it spells ([beda447](https://github.com/google/adk-java/commit/beda447ae05cb18ec17ec85a8cbf564d8fa8ab60))
* **workflow:** interrupt a canceled FunctionNode's body ([3c07372](https://github.com/google/adk-java/commit/3c07372b08c2dd62a6e6106acc322416031998cc))
* **workflow:** let a FunctionNode body ask for input with requestInput ([61ce022](https://github.com/google/adk-java/commit/61ce0226e4fab89a0a930af2d4cb63f68a1ce6bf))
* **workflow:** let a FunctionNode body send events with ctx.emit ([c90ac7c](https://github.com/google/adk-java/commit/c90ac7cc84af93ac14bed7f43e6d6d5d2c103e7e))
* **workflow:** reject port types that ADK Kotlin rejects, such as ZoneId ([8ddd5b4](https://github.com/google/adk-java/commit/8ddd5b4238f0fb87aea8ec1650558e4927551625))
* **workflow:** run a FunctionNode body on the node's scheduler ([d0c3338](https://github.com/google/adk-java/commit/d0c3338122c1e31df2c99d31e2180dd19a2c4a03))


### Bug Fixes

* **a2a:** continue the remote context on the next turn ([5ade857](https://github.com/google/adk-java/commit/5ade8570fe8a8d572686bb8dc484978b583219e9))
* **a2a:** keep the metadata of a message reply ([efedf4c](https://github.com/google/adk-java/commit/efedf4c10a065c37d4e843a82c462d68ffc34a7f))
* **a2a:** read the error code ADK Python and Go agents send ([659f5ab](https://github.com/google/adk-java/commit/659f5abd897259f4e08c46c6418f267767127ab1))
* **a2a:** resume a remote agent's task when the user answers its call ([7c80a14](https://github.com/google/adk-java/commit/7c80a1468015e770ac431c30f8ce2909d4e19a3d))
* **agents:** stop saving a transfer target's reply to the parent's outputKey ([abb86a7](https://github.com/google/adk-java/commit/abb86a742bed1a3e2628ae38c3b25be2e8f73508))
* aggregate live text chunks and skip partial events in runLive ([9435377](https://github.com/google/adk-java/commit/94353776710149cdb2d88922df4f79dccbf92165))
* count events after the last model response toward the compaction threshold ([587d252](https://github.com/google/adk-java/commit/587d2525c307bedebe847e01ad463a353881bb7d))
* declare set_model_response parameters as an object for untyped schemas ([a33af4c](https://github.com/google/adk-java/commit/a33af4c39cb8d3b038f4427791370a7eb23ee9c3))
* **dev:** listen on 127.0.0.1 by default in AdkWebServer.main() and start() ([464cf48](https://github.com/google/adk-java/commit/464cf487f62038b9bdb567296c810f27bc354644))
* **flows:** run onModelErrorCallback when a model throws synchronously ([e5cd285](https://github.com/google/adk-java/commit/e5cd285c76d81595b003e0b5360b1ca2c081abc8))
* **flows:** share the persist barrier with copies of callbackContextData ([f9ec28c](https://github.com/google/adk-java/commit/f9ec28c0cbfdbd9496126b105f7f64c36f9eaeff))
* **gemini:** build lists from streamed function call argument paths ([def4ffa](https://github.com/google/adk-java/commit/def4ffa8786f154a845e1edd5566a48a4b2dc01e))
* keep apigee/gemini/ models on the Gemini API even when the environment selects Vertex AI ([1f7efe3](https://github.com/google/adk-java/commit/1f7efe3232d1dbecde771b936d43c9debc236de4))
* keep whole numbers in streamed function call arguments as integers ([be4984e](https://github.com/google/adk-java/commit/be4984ed2e15bb9795cc0cc6d538048f7b3cd146))
* **langchain4j:** accept free-form schemas in tool declarations ([8c15ce5](https://github.com/google/adk-java/commit/8c15ce53bc84703085c680b316f53ecdcc260eb2))
* **langchain4j:** end a streamed turn with one response that holds the whole answer ([8a9b6d0](https://github.com/google/adk-java/commit/8a9b6d034237476ec5549d9d123196dc7f7564f6))
* let a sub-agent transfer back to its parent in a resumed invocation ([7fb0a3b](https://github.com/google/adk-java/commit/7fb0a3b3e2aa0aaa4b7f0c0f50656e991dcc6c4a))
* **live:** answer a replayed history that ends in a user turn ([f688c80](https://github.com/google/adk-java/commit/f688c80a57ebb3352bcfcec8b7ea2d8edcb75bfa))
* **plugins:** make BQAA GCS uploads create-only so transient errors retry ([6a497da](https://github.com/google/adk-java/commit/6a497dac6d94b97a3345e9c347a8409acddde717))
* **plugins:** prevent BQAA offload data loss and preserve binary MIME ([94b5bac](https://github.com/google/adk-java/commit/94b5bacdb1c037ab162ffb88abee570ade8dfdec))
* show an agent the user's answer to another agent's call ([658faba](https://github.com/google/adk-java/commit/658fabaaa2d020160dab59fc8a64a81f63628e3c))
* **spring-ai:** report cached prompt tokens in usage metadata ([a4182a5](https://github.com/google/adk-java/commit/a4182a544a28363162ca052c07c02b0f1ca1dfdb))
* stop logging model input and output in Gemini ([e10a7b6](https://github.com/google/adk-java/commit/e10a7b6d68d338c7567fd4bff0d96235ed135186))
* **tokt:** forward model capabilities to the Kotlin engine ([d3bd749](https://github.com/google/adk-java/commit/d3bd74970dc6884dfc791db84ba3d805990dbaba))
* **tokt:** merge a Java plugin's replacement onto the original, as ADK Python does ([0bb7f4a](https://github.com/google/adk-java/commit/0bb7f4acfa84848722108547c08d2a97bfc4450d))
* **tools:** keep the null of a required nullable property in `set_model_response` ([e868293](https://github.com/google/adk-java/commit/e8682932d8d0815103c02ea295b25abec35f9e5f))
* use set_model_response on the Gemini API and for Vertex AI models that fail in JSON mode ([faac2f4](https://github.com/google/adk-java/commit/faac2f46e2d9410e27795f34ff2af80823e3d781))
* validate free-form schemas instead of crashing ([ad4ab50](https://github.com/google/adk-java/commit/ad4ab50c741d7ec1a45d6cbf2d60647c06422c0e))
* **workflow:** don't start a canceled FunctionNode's confirmation predicate ([c7f906c](https://github.com/google/adk-java/commit/c7f906c2bbeec790e7eb9b683b0ccdc93afe21e2))
* **workflow:** keep a node timeout from interrupting a FunctionNode's output ([ea20742](https://github.com/google/adk-java/commit/ea207422ac05016112162409a214ff0fa3f2799c))
* **workflow:** keep a state write made while NodeRunner moves pending deltas ([fca65ef](https://github.com/google/adk-java/commit/fca65ef0f8164b940422f44333790573a5b3db9f))
* **workflow:** keep the caller's trace context in a FunctionNode body ([c5c238d](https://github.com/google/adk-java/commit/c5c238d03b2c7f17e2a9ca00500557a093158d7d))
* **workflow:** pause a tool node when its tool asks for confirmation ([f985064](https://github.com/google/adk-java/commit/f98506455b16436261c0fe8d17b939c7bf1bd387))
* **workflow:** run forked graph nodes concurrently when they block their threads ([ba91fb8](https://github.com/google/adk-java/commit/ba91fb83adfb166b61681e4e9c236cd071ac2256))
* **workflow:** run parallelNode items concurrently when they block their threads ([ef1335e](https://github.com/google/adk-java/commit/ef1335e8ea4b3618b2adb66b3e01e2caff23ec99))
* **workflow:** treat a null confirmed in a tool node's answer as a rejection ([6e91348](https://github.com/google/adk-java/commit/6e913486aad54ce655010d5fd0ccff9365b446f4))
* **workflow:** wait for a canceled FunctionNode body before a retry ([3fd6c1a](https://github.com/google/adk-java/commit/3fd6c1aa9640cb385615e1ed663e659e98b30d55))
* wrap non-object output schemas for set_model_response ([6973a79](https://github.com/google/adk-java/commit/6973a794b8c931ed1db7a061e53fb64e107efb77))


### Documentation

* **examples:** add a classifier node workflow sample ([87468e2](https://github.com/google/adk-java/commit/87468e2d241409c356373b0482c1784839722b18))
* **examples:** add a workflows module with five samples that call no model ([5217ce8](https://github.com/google/adk-java/commit/5217ce85231834315a6c8de5d4068587807dae48))
* **examples:** add loop and nested workflow samples ([47227c0](https://github.com/google/adk-java/commit/47227c0ab2b9c945936e6c503435d3cdbc07f65e))
* **examples:** add research and order-processing workflow samples ([a968088](https://github.com/google/adk-java/commit/a9680883acdf1a2bd25050bf7dd1eaa66b9c6100))
* **examples:** add retry, returns and route workflow samples ([a77e5dc](https://github.com/google/adk-java/commit/a77e5dcc647ee86861dd8825ee53150365f3889c))
* **examples:** add samples that pass an agent's answer to the next node ([84c0970](https://github.com/google/adk-java/commit/84c0970df259d4862c7eb71d83178ebbae3095f1))
* **examples:** add samples that run agents from a node and in parallel ([59b4d1a](https://github.com/google/adk-java/commit/59b4d1a17934d1f748ea3cc14cf3d370c918c5c4))
* **examples:** add workflow samples that pause for human input ([51bc06c](https://github.com/google/adk-java/commit/51bc06c8eadd9a80ecad15caae2c0afa7ba2f88d))
* **examples:** run workflow-node agents in single-turn mode ([7957d95](https://github.com/google/adk-java/commit/7957d9506a67b6027638db8433196698cc3716e3))
* **workflow:** show how a FunctionNode body composes child nodes ([f20d158](https://github.com/google/adk-java/commit/f20d158a3b1425b8ff52ca5c99303cfcbbcceaa8))

## [1.14.0](https://github.com/google/adk-java/compare/v1.13.0...v1.14.0) (2026-11-02)


### Features

* add a Spring Boot chat app backed by an ADK agent ([bca0591](https://github.com/google/adk-java/commit/bca05915b244cfc23bfd738c4feadc2ae5f53f58))
* add a Spring Boot chat that streams replies and mixes ADK and Spring AI tools ([7391fa8](https://github.com/google/adk-java/commit/7391fa836e8896787eb3f690875152f9f84bcec3))
* add App.toBuilder() ([2e8dbea](https://github.com/google/adk-java/commit/2e8dbeada175adebab13f49bdc6cafe24ecd7341))
* add bidirectional conversion between ADK and Spring AI ([9949265](https://github.com/google/adk-java/commit/9949265e6ca09ecfab888b608572a47b962db37f))
* add Event.isolationScope ([86f3130](https://github.com/google/adk-java/commit/86f31308c96c41b15db63f870a12f05319c3ef55))
* add NodeInfo.name, runId, and parentRunId, and Event.nodeName ([52f2be7](https://github.com/google/adk-java/commit/52f2be71c5aa703cb611bddd2cd299df86bf4d10))
* add RunConfig.dollarEscapedPlaceholders to leave escaped placeholders in instructions as written ([72b4af8](https://github.com/google/adk-java/commit/72b4af893e06b05ef032f0cb4a63ca345760124f))
* load apps, agents and workflows through AppLoader ([9c3d550](https://github.com/google/adk-java/commit/9c3d5509b32a9e0cedd5d594d6969b9c117d7d5e))
* pause a workflow for user input ([8578068](https://github.com/google/adk-java/commit/85780688fb0c1cb02f8c89a4fcbd6ec7dc0eba03))
* **plugins:** port DebugLoggingPlugin from adk-python ([3c3633e](https://github.com/google/adk-java/commit/3c3633e013ec46b2e930d818eb1004e6552aab7c))
* **plugins:** port SaveFilesAsArtifactsPlugin from adk-python ([272ea6c](https://github.com/google/adk-java/commit/272ea6cbcc8f61311e810e79d23d7f08dad31563))
* rebuild a workflow's node progress from session events ([7096019](https://github.com/google/adk-java/commit/7096019e4581da5899d5b41e6bdd8ba3c847db75))
* reject node names that corrupt node paths ([08d4b62](https://github.com/google/adk-java/commit/08d4b62ab74057e35ff8799c5d808931e1b2a100))
* resume a paused workflow from its session events ([2e88a6d](https://github.com/google/adk-java/commit/2e88a6de4c9735f104986d34a4d461a6a36e06be))
* run a node once per item of a list input ([528a99d](https://github.com/google/adk-java/commit/528a99d4d79c73f5f654d7f0f7777b41e32fd46c))
* run a tool as a workflow node ([8b560fc](https://github.com/google/adk-java/commit/8b560fcb363d95e7327624aecb651ff466904cf4))
* run child nodes from a workflow node with Context.runNode ([e293898](https://github.com/google/adk-java/commit/e293898bbf528fb983ff3533fa6dfb7dd7ecf346))
* serve an app's structure, including workflow graphs ([6fd21b5](https://github.com/google/adk-java/commit/6fd21b55965ca99f26e8e52cc779682b2e7ac53d))
* share one run per Context.runNode run ID ([a313ce4](https://github.com/google/adk-java/commit/a313ce4af4844ae36ecfbd17db3d38fc16345723))
* validate workflow graphs at construction time ([7674c2b](https://github.com/google/adk-java/commit/7674c2baf2ac8bfa517d358aa2580ad0ad51ae61))
* **workflow:** add NodeExecutionException as the base of NodeTimeoutException ([a4c8ac1](https://github.com/google/adk-java/commit/a4c8ac1ef53543b3a00075899b6499b1874bc90d))
* **workflow:** let RetryConfig match exceptions by class ([fb4c916](https://github.com/google/adk-java/commit/fb4c9160b359ee85a32c81da85289264c516b87d))


### Bug Fixes

* close the Gemini response stream after a read error ([461f7d6](https://github.com/google/adk-java/commit/461f7d6fd9d7fc1ee99e7bf3a788040810caf7d3))
* drop a delegating node's own output, as Python ADK does ([5177269](https://github.com/google/adk-java/commit/5177269f54fd8ed7d42df9891ae5f8982f4e02b7))
* enforce node retry policies and timeouts ([367b402](https://github.com/google/adk-java/commit/367b402db39f93ab430f473f48bce89a301bbb60))
* fail a timed-out node with NodeTimeoutException ([0c661e1](https://github.com/google/adk-java/commit/0c661e11f76e6eb385930ecf14df6a222444d202))
* **flows:** propagate downstream cancellation to the model stream ([cce02ae](https://github.com/google/adk-java/commit/cce02ae7914b289b81aae8128d1b3cebaad65786))
* harden disabled mode, config checks and error capture ([64ce48c](https://github.com/google/adk-java/commit/64ce48c742eb423671f2c36696fcf3986f791c73))
* keep context cache metadata in events and model responses ([2c84291](https://github.com/google/adk-java/commit/2c84291bc6601dbe61bbbba5a34743f356e65403))
* keep event isolation scopes in an adapted Java session service ([c2ab2e3](https://github.com/google/adk-java/commit/c2ab2e3225c81b41897f5678f97d1eaca6b92ad9))
* let a timeout cancel the node a workflow is starting ([a017879](https://github.com/google/adk-java/commit/a0178791015d388b3bad12b6a9f3bade6a6b302e))
* **live:** replay stored transcriptions as conversation history ([9a15855](https://github.com/google/adk-java/commit/9a158552079bdba10f6d59a39d7c4bc62dbde485))
* never retry a WorkflowConfigurationException ([fd8c360](https://github.com/google/adk-java/commit/fd8c3605cb30787d579fd83ad5f8ebe62be9a394))
* restrict live `transfer_to_agent` to the agent, its sub-agents, parent, and peers ([f4d6de4](https://github.com/google/adk-java/commit/f4d6de4cc2e4d6765449753e1a3ddf94c579a7db))
* restrict turn-based `transfer_to_agent` to declared targets ([9837e1b](https://github.com/google/adk-java/commit/9837e1b15bfb51ef2e20bea13612792f22f0b832))
* resume Kotlin workflows behind an adapted Java session service ([aab51ef](https://github.com/google/adk-java/commit/aab51efa5ad765622858fd844b920756a65bcd88))
* **runner:** keep callbackContextData on a resumed invocation ([08876c4](https://github.com/google/adk-java/commit/08876c43e098837f890e38d1bb899a65405614fd))
* **skills:** remove unregistered script tool from default instructions ([9d68053](https://github.com/google/adk-java/commit/9d680532a3dd3e4a67d18c81f5795225e432f1dd))
* store grounded events in an adapted Java session service ([beca776](https://github.com/google/adk-java/commit/beca7764d0e87c65267fa31b02b31e5d87f35ce3))
* stream partial chunks, then one aggregated response ([3a4742e](https://github.com/google/adk-java/commit/3a4742e4162961b294d0e9c2afb51a3ced0e2d94))
* **workflow:** fix replay branches and shared runs on resume ([a155d30](https://github.com/google/adk-java/commit/a155d300be53e3cb4ff6c7e4c1ca5d16606907cb))


### Reverts

* restrict live `transfer_to_agent` to the agent, its sub-agents, parent, and peers ([18554a1](https://github.com/google/adk-java/commit/18554a19295b603d4c6140bd790486b96c7c1bc1))
* restrict turn-based `transfer_to_agent` to declared targets ([84bae34](https://github.com/google/adk-java/commit/84bae34a9ae4c133c7e6294faff5cb50f64a3474))

## [1.13.0](https://github.com/google/adk-java/compare/v1.12.0...v1.13.0) (2026-10-21)


### Features

* add a builder for workflow graph edges ([4721491](https://github.com/google/adk-java/commit/4721491878231bd9b7a448b2a7c8d25be6798654))
* expose turnComplete for live content ([857ee63](https://github.com/google/adk-java/commit/857ee63ada5cf6bcd10dcab7259949a76d1f00f2))
* **langchain4j:** make modelName optional when ChatModel or StreamingChatModel is provided ([03036c3](https://github.com/google/adk-java/commit/03036c32eac6548e8cbecdcce599a542404dd7b8))
* run a single workflow node ([28f2606](https://github.com/google/adk-java/commit/28f2606ce05d20444bb0c5e8db37d98ec1727b59))
* run a workflow graph ([cecad8f](https://github.com/google/adk-java/commit/cecad8f49e7ce58aea790ab598753f1475b685dd))
* run a workflow node as the invocation root ([66eab8c](https://github.com/google/adk-java/commit/66eab8cc448297708c162838bd45519885c47ad4))


### Bug Fixes

* **dev:** allow only same-origin requests by default for CORS and /run_live ([5667d38](https://github.com/google/adk-java/commit/5667d382ab5078a0d6e8f7184713a6bab767e004))
* **dev:** reject DNS-rebinding requests that reach the server over loopback ([1ae5078](https://github.com/google/adk-java/commit/1ae5078072e13e101318e32833f1db323ef084e1))
* **mcp:** emit valid JSON Schema when converting ADK tools to MCP tools ([60250a9](https://github.com/google/adk-java/commit/60250a930ec50b9e63a4bef8b6d3949fa0b31817))
* omit caller values from VertexAiSessionService error messages ([dc56f11](https://github.com/google/adk-java/commit/dc56f11f0ebfca75f0024dde29daddf25b914f15))
* round-trip thinking blocks in the Claude model ([d1d9dc2](https://github.com/google/adk-java/commit/d1d9dc2ba7841dd436ef4f446321779f9ea910bf))

## [1.12.0](https://github.com/google/adk-java/compare/v1.11.0...v1.12.0) (2026-10-14)


### Features

* add a context caching demo sample ([91a1838](https://github.com/google/adk-java/commit/91a183865e5e14499e827961cb96df24a0476ea1))
* add a Gemini context cache manager ([e5083e3](https://github.com/google/adk-java/commit/e5083e3ba9410ec32eb8d785d0f1f31eed7375d4))
* add an injectable scheduler for ADK's internal fan-out ([1b89d23](https://github.com/google/adk-java/commit/1b89d23b78c09b87b0dd7d2d7daac866fd9fc5c0))
* add cacheIntervals and createHttpOptions to ContextCacheConfig, as in ADK Python ([3afe4e5](https://github.com/google/adk-java/commit/3afe4e5e12800f604c83365383c808a4760f736c))
* add Context as the common base of CallbackContext and ToolContext ([1309d38](https://github.com/google/adk-java/commit/1309d3841b5609943aa5c88b8b8d4b986646e9c6))
* add injectable time and UUID providers for timestamps and ids ([caccc7c](https://github.com/google/adk-java/commit/caccc7cbbc3198b35bd769d20d72c1cd68a08d4c))
* add the experimental Edge and Start workflow types ([a7b317a](https://github.com/google/adk-java/commit/a7b317a8dc8d19bc406de63e556ece3fdf2c5f80))
* add the experimental JoinNode workflow node ([5137604](https://github.com/google/adk-java/commit/5137604e2a8f9ddacced43b0cbd918f26ac1f2ed))
* add the experimental Node and BaseNode workflow types ([189d463](https://github.com/google/adk-java/commit/189d463a9988d5235ccf34de6a6fab1aae779d20))
* add the experimental Workflow type for workflow graphs ([4c77cdf](https://github.com/google/adk-java/commit/4c77cdface117da17f79778e5a5726db1fdefc99))
* add the workflow fields Event.output, Event.nodeInfo and EventActions.route ([e823fba](https://github.com/google/adk-java/commit/e823fbac72f8ab2829a0a128686047fb1f3dc420))
* carry context cache config and metadata on LlmRequest, LlmResponse and Event ([187a4e1](https://github.com/google/adk-java/commit/187a4e1234a8d949c6b33b201a9a6b39e995f21a))
* carry the continuation token across the Kotlin engine interop ([b3f0665](https://github.com/google/adk-java/commit/b3f0665288a9a388ec5c323733df460be9aaeaa1))
* make BaseAgent extend BaseNode so every agent is a workflow node ([dbc973b](https://github.com/google/adk-java/commit/dbc973bfcfc1b23ca04fed3cf8f8bb84f03ab160))
* **mcp:** allow rejecting config-supplied stdio MCP servers ([28810cd](https://github.com/google/adk-java/commit/28810cdc0165b1cb71b24b9f98c154da9f2b88a7))


### Bug Fixes

* **a2a:** skip an unconvertible remote A2A part instead of failing the turn ([9debe96](https://github.com/google/adk-java/commit/9debe96751165fbf63f41858f87ae8deddcff7e4))
* create and use Gemini context caches when ContextCacheConfig is set ([68914c5](https://github.com/google/adk-java/commit/68914c59e254e50fece01711d5213d3c03b07090)), closes [#1530](https://github.com/google/adk-java/issues/1530)
* run approved tool confirmations for agents under a ParallelAgent ([f866804](https://github.com/google/adk-java/commit/f866804518e6fd2bb2ebb206bcb11007f17dca98))
* send MCP tool input schemas in chat completions requests ([ce88237](https://github.com/google/adk-java/commit/ce882374918a96ff1d306bab38cbdd3eb77c071d))
* **spring-ai:** order SpringAIAutoConfiguration after Spring AI model auto-configurations ([d342a95](https://github.com/google/adk-java/commit/d342a959fee63723dc6a81e734a4c34eda674290))
* **spring-ai:** preserve enum and items in tool schema conversion ([7b1a5b8](https://github.com/google/adk-java/commit/7b1a5b800e9dd3f3329976e708585b7404a3a3e4)), closes [#1609](https://github.com/google/adk-java/issues/1609)
* stop losing event fields on Vertex AI session reloads ([887f9da](https://github.com/google/adk-java/commit/887f9da87e48b072cbf68936141294373d9f7c4e))
* wait for the transfer event to be persisted before running the transfer target ([9f5d5ce](https://github.com/google/adk-java/commit/9f5d5ce736c9a9aff7f5ae5b4390c93507519e68))

## [1.11.0](https://github.com/google/adk-java/compare/v1.10.1...v1.11.0) (2026-10-02)


### Features

* add rewindBeforeInvocationId to EventActions and carry it through the Kotlin interop ([4ff229b](https://github.com/google/adk-java/commit/4ff229bbade2191ba523a67800f28ccc739e4565))
* add thread-safe immutableEvents, addEvent, and addEvents helpers to Session ([950b869](https://github.com/google/adk-java/commit/950b86968dc443fd7322072e193d5bfc349973c4))
* carry code-execution, media resolution and more config across the Java/Kotlin interop ([4f3b02d](https://github.com/google/adk-java/commit/4f3b02da92d39c15ef3dbd081f3f0565efc227e5))
* **dev:** add the /version and /health endpoints ([849e1f6](https://github.com/google/adk-java/commit/849e1f6f35c46074fd4e79b867351d0643785f8b))
* drop model-name checks from GoogleSearchTool and UrlContextTool ([887da0e](https://github.com/google/adk-java/commit/887da0e2170811361b33c73ba416c2813c6fd185))
* honor the plain-text continuation flag and allow only one resumability flag ([f5c7561](https://github.com/google/adk-java/commit/f5c75618992b8a3cfbc6aedf84bc4e0e7ddf11ba))
* let the ADK Java &lt;-&gt; Kotlin interop run on a caller-supplied dispatcher ([29481a9](https://github.com/google/adk-java/commit/29481a98afc0c919998294562b67631d404829b5))
* resume Gemini generations paused with a continuation token ([e8dfcb0](https://github.com/google/adk-java/commit/e8dfcb0e4d04c2973ec4be27299582a2ccb5e68d))
* **sessions:** add an opt-in switch for rejecting a duplicate session id ([e6a46b1](https://github.com/google/adk-java/commit/e6a46b1a0fcb2298aee5e2c3aa151b7d6aa740e8))
* support pausing and resuming a session invocation ([8361c5f](https://github.com/google/adk-java/commit/8361c5fcb8434b4b8017d80bd0e67146542b9804))
* support the resume runAsync overload when adapting a Kotlin runner to the Java Runner API ([4e67b3d](https://github.com/google/adk-java/commit/4e67b3df7ecf31bb99e73fa9939e627b3a15d382))


### Bug Fixes

* **agents:** only stop ParallelAgent on direct sub-agent escalation ([fc3e352](https://github.com/google/adk-java/commit/fc3e3529e75695d36abdabe8d8dd2e667ff8c7a7))
* **dev:** ignore an unusable adk.web.backend-url instead of serving it ([f7d7a7c](https://github.com/google/adk-java/commit/f7d7a7ca248070b2290b93802fe3242fae5198e0))
* **dev:** let the dev UI's public address be configured ([2c5bd9e](https://github.com/google/adk-java/commit/2c5bd9e8c4da6b8f0002b0dd2d97cec73f857803))
* keep structuredContent and non-text content in MCP tool results ([9b128df](https://github.com/google/adk-java/commit/9b128dfba2c2f256bfab927bda46d476b8032443))
* make Java session appends on the Kotlin engine update the caller's session in place ([650e950](https://github.com/google/adk-java/commit/650e9509dda7384ee43c1d2f1fb475514d61aecf))
* record the thinking budget and level on the call_llm telemetry span ([ed72ddb](https://github.com/google/adk-java/commit/ed72ddbf1c969ed466aad2e6d141a7013560f6d9))
* respect OpenTelemetry LIFO scoping in reactive streams ([33e28e3](https://github.com/google/adk-java/commit/33e28e3483c62ac935c226bd34592c580cb89ff3))
* scope the tool-confirmation resume scan to the current branch ([b00e25d](https://github.com/google/adk-java/commit/b00e25d3ddf3a20b46d1ded78f0cdc2601398316))
* **sessions:** reject a duplicate session id in FirestoreSessionService ([9fe5830](https://github.com/google/adk-java/commit/9fe5830f8513833f541eced7fb3f579c9093f439))
* **sessions:** reject negative numRecentEvents in GetSessionConfig ([3adb8cf](https://github.com/google/adk-java/commit/3adb8cf132d66ad56c119711784f1f808647a80c))
* **tools:** run an AgentTool under the caller's RunConfig ([18560ba](https://github.com/google/adk-java/commit/18560badeaa6fc40cdb636ab112ec8c952e1b1c6))


### Reverts

* keeping structuredContent and non-text content in MCP tool results ([c897cdb](https://github.com/google/adk-java/commit/c897cdb1e027bd3aaf5350e2a063b7e8c30bb8c1))


### Documentation

* add [@deprecated](https://github.com/deprecated) guidance to two deprecated event setters ([a88b093](https://github.com/google/adk-java/commit/a88b093de854d8aceeace99563eccdbac1cf126d))
* add placeholder AGENTS.md, CLAUDE.md, and .gemini styleguide ([e0d71c0](https://github.com/google/adk-java/commit/e0d71c049b3fb06a6a20eb3b87ad4b8dc7ea3245))
* fix inaccuracies in the tokt interop KDoc ([1afd839](https://github.com/google/adk-java/commit/1afd839593f9d67552180fc7c5ce2deaf8d5d981))

## [1.10.1](https://github.com/google/adk-java/compare/v1.10.0...v1.10.1) (2026-09-18)


### Documentation

* remove TODO regarding default InMemoryRunner.appName ([99adf57](https://github.com/google/adk-java/commit/99adf57fb4f58327e7132d91bd0d6d25476e32cb))

## [1.10.0](https://github.com/google/adk-java/compare/v1.9.0...v1.10.0) (2026-09-16)


### Features

* add @Experimental annotation for unstable ADK APIs ([69914f4](https://github.com/google/adk-java/commit/69914f4b69f3461f33a757b2ce191750b45f2136))
* add EventActions.agentState for session-resumability checkpoints ([8505a01](https://github.com/google/adk-java/commit/8505a017298c128c88c405300e52de001b22d0de))
* add one-way ADK Java to Kotlin engine interop module ([baff584](https://github.com/google/adk-java/commit/baff584d520e3a1ad28f0021b1db2b4792549de6))
* add opt-in ResumabilityConfig flag for plain-text continuation auto-resume ([f0fb722](https://github.com/google/adk-java/commit/f0fb722cd6369e9179b6194f544d324e89ba9101))
* Add unique event_id to BigQuery agent analytics events ([15c70de](https://github.com/google/adk-java/commit/15c70ded3f99d207df4a6e97d68a9380e9ecb05e))
* bridge ADK Java plugin onRunErrorCallback to the Kotlin engine ([4ee155b](https://github.com/google/adk-java/commit/4ee155b258114a77e76400a3396dafbc5448e778))
* fire ADK Java plugin tool callbacks for native Kotlin tools ([fda5a10](https://github.com/google/adk-java/commit/fda5a1027ae4646ee32bd5d722b4531ad55416eb))
* run an ADK Kotlin-engine runner behind the ADK Java Runner API ([6ff8241](https://github.com/google/adk-java/commit/6ff82412b4b19d1e6c98f464659018e6636861f2))


### Bug Fixes

* **dev:** serve the dev UI and its assets under a /dev-ui path ([6866919](https://github.com/google/adk-java/commit/6866919fc7c33cc93af5a2bf314c42714533bb48))
* **memory:** format search timestamps as epoch millis ([5269b87](https://github.com/google/adk-java/commit/5269b8751a6b0c2fa89d41b79b0b1fb0b6cacb9a))
* **models:** set additionalProperties on schemas for OpenAI strict structured outputs ([4b058cd](https://github.com/google/adk-java/commit/4b058cd17346944ac047828eda6424e495204bf9))
* **sessions:** forward the caller-supplied session id in VertexAiSessionService ([77eae25](https://github.com/google/adk-java/commit/77eae25844dbc7d49101461c97d7a8711ba5e9dd))
* **sessions:** validate HTTP status before parsing Vertex AI session responses ([4192aca](https://github.com/google/adk-java/commit/4192aca586bf0bd47f3fa14bbd7d5959d3c07fdb))

## [1.9.0](https://github.com/google/adk-java/compare/v1.8.0...v1.9.0) (2026-08-28)


### Features

* add a GeminiLiveTransport seam to GeminiLlmConnection ([e8b1c20](https://github.com/google/adk-java/commit/e8b1c20d10680e7ed8e936ae1ac0ab768a0b8345))


### Bug Fixes

* **artifacts:** honor the "user:" namespace in InMemoryArtifactService ([0f46d5c](https://github.com/google/adk-java/commit/0f46d5c57ad6eba4496e93e694a0e34b010b2f30))
* **artifacts:** honor user: namespace, prevent phantom keys, sort listing ([01e1e41](https://github.com/google/adk-java/commit/01e1e41d4cb4cbd9b29d85bb1ef78110ccf575ba))
* avoid setting Part.partMetadata when metadata is empty ([c05206f](https://github.com/google/adk-java/commit/c05206fa76792ec1d0f759cf53e99af9d1a72fbd))
* **chat:** expose non-success HTTP status via typed exception ([052f31a](https://github.com/google/adk-java/commit/052f31ad3799124a36bb3bb732458d748fcc6586))
* preserve tool responses and thought signatures in Spring AI message conversion ([6eef478](https://github.com/google/adk-java/commit/6eef47800baf57e2446e69febaa22fe11faf8f58))
* support typed responseSchema in ChatCompletionsRequest ([8c06011](https://github.com/google/adk-java/commit/8c06011ef20e45f081ada54e675eca6963ba255c))
* update Java ADK ResponseConverter to propagate long-running tool IDs on AUTH_REQUIRED state ([2d20d1b](https://github.com/google/adk-java/commit/2d20d1b213a0cc98994be9cf3ed5e070abed6df2))

## [1.8.0](https://github.com/google/adk-java/compare/v1.7.1...v1.8.0) (2026-08-13)


### Features

* Add onRunErrorCallback to ADK Plugin and Runner ([3e6b915](https://github.com/google/adk-java/commit/3e6b9154e089f24daf43c9ded7e4e40483fb7995))


### Bug Fixes

* **a2a:** drop unparseable A2A metadata instead of aborting conversion ([b75c916](https://github.com/google/adk-java/commit/b75c9169c630ab0450d16aa74898da6b953d0e78))
* **a2a:** fail the A2A stream in the handler, not via the transport ([faa3482](https://github.com/google/adk-java/commit/faa3482fa70a5f750e4db04335ca5a5091be471e))
* **a2a:** guard null DataPart metadata in ResponseConverter ([fcfd9bd](https://github.com/google/adk-java/commit/fcfd9bd8b1b5516932b9c5d72a62a191aea88e13))
* **a2a:** require explicit adk_type metadata to convert A2A DataParts ([b704c5f](https://github.com/google/adk-java/commit/b704c5fc963d315c624b06d97a6a00d963e54cc0))
* **core:** only resume tool confirmations for calls this agent emitted ([e5aba3a](https://github.com/google/adk-java/commit/e5aba3aa08c5b85a892e0c9164fa0ab8513786fa))
* keep thought signature and tool call parts through streaming and history ([d7355a7](https://github.com/google/adk-java/commit/d7355a712345864682134762df890bf7b713b8c4))
* **runner:** build a new message when saving input blobs, instead of writing into the caller's Content ([80c1a21](https://github.com/google/adk-java/commit/80c1a21da378f121fef3af065eb65dce0e0080c9))
* stop returning exception text to remote A2A peers ([a3df463](https://github.com/google/adk-java/commit/a3df4632c19d857552af3d2c38373aabea9069de))
* Update default BigQueryLoggerConfig table name and remove default dataset ID ([723a2ef](https://github.com/google/adk-java/commit/723a2ef0c4929879a6bd831287c34002ef02ef00))
* update stream completion check in A2A SDK to handle all terminal and interrupted task states ([2b87d65](https://github.com/google/adk-java/commit/2b87d65d9704a61ff4668b8c9482a79fef9fe0d4))

## [1.7.1](https://github.com/google/adk-java/compare/v1.7.0...v1.7.1) (2026-07-28)


### Bug Fixes

* **codeexecutors:** add opt-in strict sandbox to ContainerCodeExecutor ([8049f7e](https://github.com/google/adk-java/commit/8049f7e5362ca654bf3706ea465f8d1021ee0346))
* **core:** fallback to name when Agent description is missing ([233b83b](https://github.com/google/adk-java/commit/233b83bcacc39f7b6a1204a7644a1a5f13557a20))
* **events:** accumulate endOfAgent in EventActions.merge to preserve parallel stop requests ([03b04fa](https://github.com/google/adk-java/commit/03b04fa2b17b8b9fc508add4d1013e83a4975cfe))
* **mcp:** honor stdioServerParams in McpToolset.fromConfig ([cf71d7b](https://github.com/google/adk-java/commit/cf71d7bb07398d6fabd3a3ade24f31db98f9f36e))
* preserve all parallel function calls on the live (BIDI) connection ([edc330d](https://github.com/google/adk-java/commit/edc330d760d8194058610907e717f13425717d8b))
* **sessions:** apply afterTimestamp and numRecentEvents together in VertexAiSessionService ([24a4588](https://github.com/google/adk-java/commit/24a4588004228d6117d9ab4a45ce93be4c952d3c))
* **sessions:** apply numRecentEvents and afterTimestamp together in InMemorySessionService ([4d19f7d](https://github.com/google/adk-java/commit/4d19f7d92becff955de12e2a58bc6bb23f14492d))

## [1.7.0](https://github.com/google/adk-java/compare/v1.6.0...v1.7.0) (2026-07-17)


### Features

* BQAA Java preview-readiness fixes (redaction, table bootstrap, drop stats) ([c685ece](https://github.com/google/adk-java/commit/c685ece46bffd44adbf228e86a946e3a73d2a624))
* **flows:** enable forced FC reordering based on gemini-3 model name ([fc95ce7](https://github.com/google/adk-java/commit/fc95ce77507fb83ecb02be17d4692d6305722f28))
* Propagate A2A metadata to RunConfig for request-scoped access ([285547b](https://github.com/google/adk-java/commit/285547bc91c5f92975eb4ffe7e610a9ff4b4fd07))
* share a single OkHttpClient with injectable daemon threads across the ADK ([2394a95](https://github.com/google/adk-java/commit/2394a9501a15470eba5a164dadf76fa28aeb649b))
* Update 'gen_ai.usage.input_tokens' to include tool used tokens to match python ADK ([ba23601](https://github.com/google/adk-java/commit/ba23601c09927c4827f3a62d5df8e637e2df33d6))


### Bug Fixes

* **agents:** warn when AgentTool config_path escapes agent base directory ([7a4113e](https://github.com/google/adk-java/commit/7a4113e02d04aa17d62aaf3785b00306bb9eb815))
* Allow -latest model aliases in GoogleSearchTool ([9181ea6](https://github.com/google/adk-java/commit/9181ea6a5e04b195b69e8577c225f7d456cb4164))
* avoid StackOverflowError in PersistBarrier.awaitPersisted for large steps ([a38b824](https://github.com/google/adk-java/commit/a38b824dba1800e9c58ec8ba74e2b65fb205faf1))
* **bigquery:** BQAA Java P1 preview-readiness fixes (tracing, lifecycle, redaction, HITL) ([2027a4b](https://github.com/google/adk-java/commit/2027a4b53dba2c660ee20ff0bf87dc1a1e936e43))
* confine config-driven dynamic class loading to intended types ([3967cfa](https://github.com/google/adk-java/commit/3967cfa6297530e8274fad4ab0ec833525c2db69))
* correctly reassemble streamed function-call arguments in Gemini streaming ([6bae658](https://github.com/google/adk-java/commit/6bae658b0592aa936e1b48e96ff9f995593ba086))
* fix Claude MCP tool `inputSchema` by falling back to `parametersJsonSchema` ([760c8da](https://github.com/google/adk-java/commit/760c8da2119103bcad57cbbebdff10619c976eb0))
* **mcp:** guard empty tool parameters in `adkToMcpToolType` ([66fa921](https://github.com/google/adk-java/commit/66fa921e5af2054b9274100039f4a2cefef7964a))
* preserve non-client function call IDs in GeminiUtil ([971abb4](https://github.com/google/adk-java/commit/971abb4d8f33df58ac42ac83b3d3f8fc8efba871))
* preserve provider ChatOptions type to prevent ClassCastException ([5c3d328](https://github.com/google/adk-java/commit/5c3d328cb07eb371cbf809e3263e08fdc5c4c8e5))
* prevent dropping grounding-only responses in BaseLlmFlow ([4de0d8c](https://github.com/google/adk-java/commit/4de0d8c590a96d218985c4b6bad806021390b4f2))
* propagate A2A request metadata into the run config in `AgentExecutor` ([410ff81](https://github.com/google/adk-java/commit/410ff810a7126c4ba1abdb5435b1a0c4a9c2fd95))

## [1.6.0](https://github.com/google/adk-java/compare/v1.5.0...v1.6.0) (2026-07-06)


### Features

* Add ADK Issue Monitoring (Spam Detection) Agent sample for Java ([fd45dda](https://github.com/google/adk-java/commit/fd45dda7c07dfd241ff6650d41a323857bfd632e))
* Add ADK Java Issue Triaging Agent sample ([fa94438](https://github.com/google/adk-java/commit/fa9443825bf9ecbaa6af5ee28f3fad8d162d74fa))
* Add ADK PR Triaging Agent for google/adk-java ([f14f644](https://github.com/google/adk-java/commit/f14f6442c5a0f11d7772d8c47d92cc23013d0010))
* Add chat-completions API support to ApigeeLlm ([df73784](https://github.com/google/adk-java/commit/df737840299cd2369a699abb4bd6028d7da1a630))
* Add ClassPathSkillSource to load skills from the Java classpath ([587073a](https://github.com/google/adk-java/commit/587073a23ea781efd44990ad440b52caace3db4f))
* Adds the ADK Stale Issue Auditor sample ([b6bd2dd](https://github.com/google/adk-java/commit/b6bd2dde4b1e26896815a23c686c9068b10e5397))
* advance SequentialAgent to later sub-agents after a HITL resume when resumability is enabled ([407478b](https://github.com/google/adk-java/commit/407478bc131721c23318a3f8e8a06521490494e9))
* **flows:** add RunConfig.groupFunctionResponsesInHistory to group function calls before responses ([1b9b395](https://github.com/google/adk-java/commit/1b9b39546728db9b776769fb5465aa54947ce488))
* Updated Spring AI to 2.0.0, ECJ, build works with Java 25 ([3f6665b](https://github.com/google/adk-java/commit/3f6665b2734d6c3a610c069f30fa305ea137f35a))


### Bug Fixes

* **core:** allow Long values to match INTEGER schema type ([a6d41cf](https://github.com/google/adk-java/commit/a6d41cff76682bc16b9871f3f3fd5a11cb1cccf9))
* **dev:** keep '*' CORS default, drive WebSocket origins from config, warn on '*' ([5029081](https://github.com/google/adk-java/commit/50290814c7821b08e8e542caddfab1113a5b8c45))
* **dev:** use localhost port wildcard for default CORS/WebSocket origins ([cb73317](https://github.com/google/adk-java/commit/cb733173574cec5f54c23858ce0ecdbf9c74f2f0))
* **flows:** end invocation on a deferred long-running tool call ([6dd4594](https://github.com/google/adk-java/commit/6dd459457c917f83c0667480b7fc443794f63da8))
* **gemini:** align streaming function-call handling with ADK Python ([37bb5e6](https://github.com/google/adk-java/commit/37bb5e6a7b01470d9f07a7b03ac3019bb7ddcc14))
* ignore usage-only responses outside bidi ([a6cb87a](https://github.com/google/adk-java/commit/a6cb87ae2016c6de25d2b8a7ae369c5e95a43d92))
* Make dry_run configurable for ADK Java PR triage, spam detection, and issue triage workflows ([4225b07](https://github.com/google/adk-java/commit/4225b07ed356b5fc0a70c0620b42cbef297d722d))
* Make stale issue workflow configurable for dry runs ([d0edd41](https://github.com/google/adk-java/commit/d0edd41bfa30388f03092d70813e1136cee3295d))
* map ChatResponse usage metadata to LlmResponse ([71f6929](https://github.com/google/adk-java/commit/71f69293ecfe2eb92b48b3cc9d58b60c71758481))
* map token usage metadata for Anthropic Claude model ([f76c5f9](https://github.com/google/adk-java/commit/f76c5f98ce15759723b1e21f4c0c6485a1c810fd))
* Move @JsonCreator inside LiveRequest Builder ([d667db8](https://github.com/google/adk-java/commit/d667db8e4f18633f15e5fd375f45b036c2801048))
* preserve non-text output in streaming responses ([b8be90d](https://github.com/google/adk-java/commit/b8be90d24ef87efdb06881e471a1396c2a281564))
* prevent cross-user session data disclosure in VertexAiSessionService ([d1b1d92](https://github.com/google/adk-java/commit/d1b1d927f36c23cf50ef8a5abcf475c0215edd01))
* Resolve NPE when McpTool description is null ([8ed64ea](https://github.com/google/adk-java/commit/8ed64ea2ad4cfecc71faf16d150c7c80da13ac1a))
* Safely handle empty model in GoogleSearchTool request processor ([e255192](https://github.com/google/adk-java/commit/e255192b293980ab843616dbd459ee48d5debff7))
* scope ADK Java docs release analyzer to a single language ([07a2ec9](https://github.com/google/adk-java/commit/07a2ec992713a4e215c93539ea1866d9469e78fd))
* **skills:** prevent path traversal in LocalSkillSource ([55392f6](https://github.com/google/adk-java/commit/55392f64b554adf2d46ff7f9824ec4fd87434340))
* use daemon threads in OkHttp dispatchers to allow graceful JVM shutdown ([9b046b6](https://github.com/google/adk-java/commit/9b046b6a3f72ff279fe852899d92627983baa2c2))
* Use existing secrets and built-in token in ADK docs release analyzer workflow ([456234f](https://github.com/google/adk-java/commit/456234f264f519796609bbfc0556932b34a7f7a0))
* widen Integer to Long in castValue() for boxed Long parameter ([bc32948](https://github.com/google/adk-java/commit/bc32948b462e8cc17c366c661f29564aade5c93e))

## [1.5.0](https://github.com/google/adk-java/compare/v1.4.0...v1.5.0) (2026-06-20)


### Features

* add avatar config support to the live streaming flow ([fb9274e](https://github.com/google/adk-java/commit/fb9274e37d20f57deee303346884d5e16b02be41))
* add GitHub release-docs analyzer (Java) ([792d2f4](https://github.com/google/adk-java/commit/792d2f404c0da73b4ca0cd77c3a2838cd2b8e185))
* Add thought signature support for chat completions ([287987a](https://github.com/google/adk-java/commit/287987a182203f1333299adffe9cf2d281ac94b7))
* bump google-genai dependency to 1.58.0 ([3abcf4f](https://github.com/google/adk-java/commit/3abcf4fbbe024c563ec7762b26fca4d7c72cda6a))
* Enhance BigQuery Agent Analytics Plugin with new event types ([ec93f50](https://github.com/google/adk-java/commit/ec93f50f10125f5a3728d372e16be4530f12553f))
* support optional types in function tool parameters ([9a06dd3](https://github.com/google/adk-java/commit/9a06dd34dc823af54d3ea229a0d141768593d376))
* Update token usage reporting to include thoughts and cache tokens ([436b802](https://github.com/google/adk-java/commit/436b80246b97b149c931e8eea07fc5737db8ad01))


### Bug Fixes

* Bypass redundant getSession read in ADK Runner ([aaedcaf](https://github.com/google/adk-java/commit/aaedcaf9877b62a34001009727cdaaa1df03c03d))
* convert unsupported artifact MIME types to text ([a60c246](https://github.com/google/adk-java/commit/a60c246de7ebf42530ad06674c086d416b0377ba))
* initialize event ID when creating compaction events ([fc480ec](https://github.com/google/adk-java/commit/fc480eccbdbe864812f30724678d8879682d76ca))
* SkillMdPath should be public ([29d3203](https://github.com/google/adk-java/commit/29d3203a6fab4268a3588acddde7b59c73f7b624))
* stop dropping the latest event(s) in VertexAiSessionService.getSession ([987ef4e](https://github.com/google/adk-java/commit/987ef4e9d169cdde5afa736aa920f207863c10b9))
* wait for the Runner to persist a step's events before the ADK flow's next step (sequential-tool-execution race) ([0a40557](https://github.com/google/adk-java/commit/0a405576a14393a4131f014defc354b44644c4f0))


### Performance Improvements

* filter session events server-side by afterTimestamp in VertexAiSessionService.getSession ([e12baa2](https://github.com/google/adk-java/commit/e12baa28f7be17564ab122ba73072d7772e25601))

## [1.4.0](https://github.com/google/adk-java/compare/v1.3.0...v1.4.0) (2026-05-29)


### Features

* Add GcsOffloader for asynchronously uploading content to Google Cloud Storage ([51c9d1a](https://github.com/google/adk-java/commit/51c9d1a98dd029a33c732508bd10903f4c451f45))
* Add GcsOffloader for asynchronously uploading content to Google Cloud Storage ([5bad20a](https://github.com/google/adk-java/commit/5bad20aff179c1fd091cd6f14d5fc1d730023d70))
* Add GcsOffloader for asynchronously uploading content to Google Cloud Storage ([a1d2c1c](https://github.com/google/adk-java/commit/a1d2c1cd2799f8729bc736a2fc0117286e31c1dd))
* Add JSON cycle detection ([1685a4e](https://github.com/google/adk-java/commit/1685a4e88cc619f1f20445e262bf18287bbf6572))
* Add streaming support for ChatCompletionsHTTPClient ([384a0c5](https://github.com/google/adk-java/commit/384a0c58e3c3bd76ef8ef1c0c872fa35008eac81))
* Add telemetry and metrics recording capabilities ([cc3b9ce](https://github.com/google/adk-java/commit/cc3b9cebd2e5d44870514354870da61bbf724490))
* Add tools and toolset to use SkillSource in ADK agents ([198b2fb](https://github.com/google/adk-java/commit/198b2fb4128f8bd938a64db151f3176ad61afb4f))
* Add tools and toolset to use SkillSource in ADK agents ([5ee51fd](https://github.com/google/adk-java/commit/5ee51fd1f3ecd9445fa559ee66fe426df7008ea8))
* Add tools and toolset to use SkillSource in ADK agents ([83a4b71](https://github.com/google/adk-java/commit/83a4b71d11ab5ae0d119730086436b3c96127fd2))
* Introduce max span limit to ApiServerSpanExporter ([ae13073](https://github.com/google/adk-java/commit/ae130738fd6e695b362b98155ea2e63b9a5bc5da))
* refactor OpenTelemetry (OTel) instrumentation within the ADK core, moving from manual span management to structured helper classes ([e6fe9aa](https://github.com/google/adk-java/commit/e6fe9aa42311bfba3283f6a2c7b9e7d8ed58aedb))


### Bug Fixes

* adjust default ToolExecutionMode to SEQUENTIAL as it was actual and widely used behavior for all ADK Java users before parallel tool execution fix ([fe88217](https://github.com/google/adk-java/commit/fe88217a67d0855ad13f1b3295aaa7a0f2ec84c9))
* inject Dev UI tracer into core engine for embedded telemetry ([8bccc3b](https://github.com/google/adk-java/commit/8bccc3b97147f9ba7debb767c512c04553a6cc9f))
* introduce PARALLEL_SUBSCRIBE ToolExecutionMode; restore previous PARALLEL semantics ([d3e7f31](https://github.com/google/adk-java/commit/d3e7f31725bdd81f4adbab4910a7916760df269a))
* **mcp:** honor custom URL sub-paths in StreamableHttpServerParameters ([a0c4b7b](https://github.com/google/adk-java/commit/a0c4b7bfbcfbd219878c5113bb8ceee2f4c85ce0))
* pre-merge stateDelta before onUserMessageCallback in Runner ([f1155ec](https://github.com/google/adk-java/commit/f1155ec37325bfb16941cd6b08ea4f14cb468775))
* Resolve IllegalArgumentException for text MIME types in LangChain4j adapter ([6ad2043](https://github.com/google/adk-java/commit/6ad204372ea8afd330132507f1598d669a8f8b66))
* revert "Suppress empty-text-only chunks from streaming responses while preserving carried metadata" ([69638df](https://github.com/google/adk-java/commit/69638df9ccd9939ba358672fdb00f0c0e88ffc71))
* route HITL confirmation back to originating sub-agent in workflow agents ([d608909](https://github.com/google/adk-java/commit/d6089093e7f625e70fd88c61e99abccbf77eca1b))
* run tools concurrently in PARALLEL ToolExecutionMode ([020499b](https://github.com/google/adk-java/commit/020499b8bb00638385df9e8a80af302e1a47c36a))
* Suppress empty-text-only chunks from streaming responses while preserving carried metadata ([b4791ef](https://github.com/google/adk-java/commit/b4791ef362840e79d008221f272992532c4732cd))


### Documentation

* clarify LlmAgent composition for workflow agents ([49ff63b](https://github.com/google/adk-java/commit/49ff63b3c8bab29cf71d34cc1d41be91c1bfde6f))

## [1.3.0](https://github.com/google/adk-java/compare/v1.2.0...v1.3.0) (2026-05-13)


### Features

* Add ChatCompletionsHTTPClient and support for non-streaming requests ([9529c1a](https://github.com/google/adk-java/commit/9529c1aeecb324e1c00c6bd105df2a0e9f67ed26))
* Add conversion from LlmRequest to ChatCompletionsRequest ([d37f6ee](https://github.com/google/adk-java/commit/d37f6ee6d8ec036154593b734f1a3b080847cfea))
* Add SkillSource interface and implementations for loading skills ([509c4aa](https://github.com/google/adk-java/commit/509c4aa75fdc752c2758a1761cbd8946075b310c))
* Add support for refusal content using "[[REFUSAL]]:" prefix ([e9184c9](https://github.com/google/adk-java/commit/e9184c9846d97f65907667aa2a6bbac1f65fed64))
* Refactor BigQueryAgentAnalyticsPlugin for async in preparation for GCS offloading ([d837ef0](https://github.com/google/adk-java/commit/d837ef0164cedd284af6caee84911569109ab7e3))


### Bug Fixes

* Account for nulls in EventActions and State ([582cf7c](https://github.com/google/adk-java/commit/582cf7c2b6534afaf5edfa501391191478d8d8ea))
* upgrade Mockito and JaCoCo for Java 25 compatibility ([8574fc5](https://github.com/google/adk-java/commit/8574fc5bb6ac7edae99306b06c0a610f7da60048))

## [1.2.0](https://github.com/google/adk-java/compare/v1.1.0...v1.2.0) (2026-04-24)


### Features

* Add telemetry headers ([4009905](https://github.com/google/adk-java/commit/40099057e2b59f34e868da4c34dcd9c1194b2fde))
* Adding functionality to support customer content formating ([52323b4](https://github.com/google/adk-java/commit/52323b44c89f233e2dd794aee33df8ba5318790e))
* Allowing McpAsycToolset Builder to take in a McpSessionManager ([78766c1](https://github.com/google/adk-java/commit/78766c179192ff8e560502e0365b45f87ecac433))
* Forward state delta from all events to parent session instead of just the last event ([f4cd1b7](https://github.com/google/adk-java/commit/f4cd1b754b62fcbf82da22aabc695911d416e51a))
* Implement BigQuery auto-schema upgrade and view creation ([14027d1](https://github.com/google/adk-java/commit/14027d1545237675a507706d792825356575f73c))
* Make BigQueryAgentAnalyticsPlugin state per-invocation ([629c390](https://github.com/google/adk-java/commit/629c390de9ca0ec49cba18a0689d299f9261c1fa))
* Support ChatCompletionChunk to LlmResponse conversion ([589328e](https://github.com/google/adk-java/commit/589328ea747ad4a994223af5789320e171ea2aa7))
* Support plugins in Java AgentTool similar to Python's implementation ([02a08a1](https://github.com/google/adk-java/commit/02a08a10f087975491d55a29329d6011362925ce))


### Bug Fixes

* Allow BuiltInCodeExecutor for Gemini 3 models ([1a3dd61](https://github.com/google/adk-java/commit/1a3dd612217a05e2f8fff69720087ed1136a09ab))
* Fix ADK Runner race condition for sequential tool execution ([69680bb](https://github.com/google/adk-java/commit/69680bbeae11578199eca4efcaf5ecddea2dd552))
* Fix ADK Runner race condition for sequential tool execution ([9031cad](https://github.com/google/adk-java/commit/9031cadc0e53cad8e4fe141e1d9d2bb19a431a12))
* Removing deprecated Optional methods ([8ef99f9](https://github.com/google/adk-java/commit/8ef99f999c11c1dbf3331563a0566e14188a68f2))

## [1.1.0](https://github.com/google/adk-java/compare/v1.0.0...v1.1.0) (2026-04-10)


### Features

* Add ChatCompletionsRequest object ([88eb0f5](https://github.com/google/adk-java/commit/88eb0f523c14266840ffc4b3d9ed827c9cdb1510))
* Add ChatCompletionsResponse object ([55becb8](https://github.com/google/adk-java/commit/55becb81b6dcc15a9a82ec842a0096132813ae64))
* Add ChatCompletionsResponse to LlmResponse conversion ([ec88c64](https://github.com/google/adk-java/commit/ec88c64d311946c1d427c4374be75d6163160478))
* add README for ADK LangChain4j integration library ([f861ef9](https://github.com/google/adk-java/commit/f861ef9c0d5c6a5ef27e7be1d8ac27a399ba6fad))
* add support for Gemma models in LlmRegistry ([9d6cc80](https://github.com/google/adk-java/commit/9d6cc80660d81fc217d058b7c8edb1ff906e2c30))
* add transcription in event ([cb9d2e3](https://github.com/google/adk-java/commit/cb9d2e3e9225c550fd1f1a1445cebe569d30a20a))
* Implement Trace management, add HITL support ([7407e37](https://github.com/google/adk-java/commit/7407e37a043f7b25a66663eb04a6bafbef620583))
* Support Sub-agent Escalation event in Parallel Agent (Issue [#561](https://github.com/google/adk-java/issues/561)) ([88c8b0e](https://github.com/google/adk-java/commit/88c8b0e5a4863fa623fa17ff616d13570b60c4d0))
* Update event IDs in BaseLlmFlow's post processing section ([d0e1085](https://github.com/google/adk-java/commit/d0e108510487d97d186052caa164649e1c90f176))


### Bug Fixes

* Fix A2A protocol chunk streaming and task completion states ([c95f669](https://github.com/google/adk-java/commit/c95f669bb6fbadbf07d62a8ff8a3e533e17032f4))
* Fix critical race condition in ADK Runner ([51f4d1f](https://github.com/google/adk-java/commit/51f4d1f9a4d4d67a92f4a97989e5bd1ab24910e1))
* Fix critical race condition in ADK Runner ([3091156](https://github.com/google/adk-java/commit/30911560ff2f928e40f6de9426c7c8295b16bacb))
* Fix race condition and stale session in ADK Runner ([7964e93](https://github.com/google/adk-java/commit/7964e93dc12c3d24079facfd5d64ed913ec082aa))

## [1.0.0](https://github.com/google/adk-java/compare/v1.0.0-rc.1...v1.0.0) (2026-03-30)


### Features

* add `InMemoryArtifactService` to `AgentExecutor` and update `pom.xml` dependencies ([24f8d5e](https://github.com/google/adk-java/commit/24f8d5e2562e1c0812ce6e248500797d9801fafd))
* enabling output_schema and tools to coexist ([40ca6a7](https://github.com/google/adk-java/commit/40ca6a7c5163f711e02a54163d6066f7cd86e64d))


### Bug Fixes

* add media/image support in Spring AI MessageConverter ([8ab7f07](https://github.com/google/adk-java/commit/8ab7f072cdaa363e07b7a786044376c021c4c009)), closes [#705](https://github.com/google/adk-java/issues/705)
* add schema validation to SetModelResponseTool (issue [#587](https://github.com/google/adk-java/issues/587) already implemented, but adding tests from PR [#603](https://github.com/google/adk-java/issues/603)) ([cdc5199](https://github.com/google/adk-java/commit/cdc5199eb0f92cb95db2ee7ff139d67317968457))
* Ensure callbackContextData is preserved across session update ([d1e05ca](https://github.com/google/adk-java/commit/d1e05caf524b7cafb3f321550659296ea70d9286))
* **firestore:** Remove hardcoded dependency version ([6a5a55e](https://github.com/google/adk-java/commit/6a5a55eb3e531c6f8a7083712308c4800f680ca5))
* Fixing tracing for function calls ([84dff10](https://github.com/google/adk-java/commit/84dff10a3ee7f47e30a40409e56b5e9365c69815))
* handle null `AiMessage.text()` to prevent NPE and add unit test (PR [#1035](https://github.com/google/adk-java/issues/1035)) ([3e21e7a](https://github.com/google/adk-java/commit/3e21e7ac46b634341819b3543388a38caef85516))
* parallel agent execution ([677b6d7](https://github.com/google/adk-java/commit/677b6d7452aa28fab42d554d18c150d59ca88eec))
* Removing deprecated methods from Runner ([3633a7d](https://github.com/google/adk-java/commit/3633a7dd071265087ea2ff148d419969b0c888ef))
* resolve MCP tool parsing errors in Claude integration ([5a2abbf](https://github.com/google/adk-java/commit/5a2abbfe6f9e4e1ebdd5b918e34fcdb144603b5a))
* revert changes to AbstractMcpTool, maintaining backwards compatible text_output field in the response ([5f34d59](https://github.com/google/adk-java/commit/5f34d598435a2a8d875a5dbb14344c201db0e75f))
* Using App conformant agent names ([f3eb936](https://github.com/google/adk-java/commit/f3eb936772740b7dc7a803a40d0d39fdbccc4af4))


### Documentation

* add pull request template ([6bb721b](https://github.com/google/adk-java/commit/6bb721b9a6000dac9dfda498fb6dd2c45862e25c))


### Miscellaneous Chores

* set release version to 1.0.0 ([dd1c941](https://github.com/google/adk-java/commit/dd1c94184835838fa47de024cf458c2ea0786aff))
* set version to 1.0.0-rc.2 ([678b496](https://github.com/google/adk-java/commit/678b49653fa93606e2e57926213f0facaf9d6666))

## [1.0.0-rc.1](https://github.com/google/adk-java/compare/v0.9.0...v1.0.0-rc.1) (2026-03-20)


### ⚠ BREAKING CHANGES

* remove McpToolset constructors taking Optional parameters
* remove deprecated Example processor

### Features

* add handling the a2a metadata in the RemoteA2AAgent; Add the enum type for the metadata keys ([e51f911](https://github.com/google/adk-java/commit/e51f9112050955657da0dfc3aedc00f90ad739ec))
* add type-safe runAsync methods to BaseTool ([b8cb7e2](https://github.com/google/adk-java/commit/b8cb7e2db6d5ce20f4d7a1b237bdc155563cf4bd))
* Enhance LangChain4j to support MCP tools with parametersJsonSchema ([2c71ba1](https://github.com/google/adk-java/commit/2c71ba1332e052189115cd4644b7a473c31ed414))
* fixing context propagation for agent transfers ([9a08076](https://github.com/google/adk-java/commit/9a080763d83c319f539d1bacac4595d13b299e7e))
* Implement basic version of BigQuery Agent Analytics Plugin ([c8ab0f9](https://github.com/google/adk-java/commit/c8ab0f96b09a6c9636728d634c62695fcd622246))
* init AGENTS.md file ([7ebeb07](https://github.com/google/adk-java/commit/7ebeb07bf2ee72475484d8a31ccf7b4c601dda96))
* Propagating the otel context ([8556d4a](https://github.com/google/adk-java/commit/8556d4af16ff04c6e3b678dcfc3d4bb232abc550))
* remove McpToolset constructors taking Optional parameters ([dbb1394](https://github.com/google/adk-java/commit/dbb139439d38157b4b9af38c52824b1e8405a495))
* Return List instead of ImmutableList in CallbackUtil methods ([8af5e03](https://github.com/google/adk-java/commit/8af5e03811dfd548830df43103c81a592c8bf361))
* update requestedAuthConfigs and its builder to be of general Map types ([f145c74](https://github.com/google/adk-java/commit/f145c744482b6b25f29a0b718bd452065e39d930))
* Update return type of App.plugins() from ImmutableList to List ([8ba4bfe](https://github.com/google/adk-java/commit/8ba4bfed3fa7045f3344329de7a39acddc64ee30))
* Update return type of toolsets() from ImmutableList to List ([cd56902](https://github.com/google/adk-java/commit/cd56902b803d4f7a1f3c718529842823d9e4370a))
* update Session.state() and its builder to be of general Map types ([4b9b99a](https://github.com/google/adk-java/commit/4b9b99ae7149a465ba2ae9b7496e01f669786553))
* update stateDelta builder input to Map from ConcurrentMap ([0d1e5c7](https://github.com/google/adk-java/commit/0d1e5c7b0c42cea66b178cf8fedf08a8c20f7fd0))


### Bug Fixes

* fix null handling in runAsyncImpl ([567fdf0](https://github.com/google/adk-java/commit/567fdf048fee49afc86ca5d7d35f55424a6016ba))
* improve processRequest_concurrentReadAndWrite_noException test case ([4eb3613](https://github.com/google/adk-java/commit/4eb3613b65cb1334e9432960d0f864ef09829c23))
* include saveArtifact invocations in event chain ([551c31f](https://github.com/google/adk-java/commit/551c31f495aafde8568461cc0aa0973d7df7e5ac))
* prevent ConcurrentModificationException when session events are modified by another thread during iteration ([fca43fb](https://github.com/google/adk-java/commit/fca43fbb9684ec8d080e437761f6bb4e38adf255))
* Relaxing constraints for output schema ([d7e03ee](https://github.com/google/adk-java/commit/d7e03eeb067b83abd2afa3ea9bb5fc1c16143245))
* Removing deprecated methods in Runner ([0af82e6](https://github.com/google/adk-java/commit/0af82e61a3c0dbbd95166a10b450cb507115ab60))
* Use ConcurrentHashMap in InvocationReplayState ([94de7f1](https://github.com/google/adk-java/commit/94de7f199f86b39bdb7cce6e9800eb05008a8953)), closes [#1009](https://github.com/google/adk-java/issues/1009)
* workaround for the client config streaming settings are not respected ([#983](https://github.com/google/adk-java/issues/983)) ([3ba04d3](https://github.com/google/adk-java/commit/3ba04d33dc8f2ef8b151abe1be4d1c8b7afcc25a))


### Miscellaneous Chores

* remove deprecated Example processor ([28a8cd0](https://github.com/google/adk-java/commit/28a8cd04ca9348dbe51a15d2be3a2b5307394174))
* set version to 1.0.0-rc.1 ([dc5d794](https://github.com/google/adk-java/commit/dc5d794c066571c7d87f006767bd32298e2a3ba8))

## [0.9.0](https://github.com/google/adk-java/compare/v0.8.0...v0.9.0) (2026-03-13)


### ⚠ BREAKING CHANGES

* refactor ApiClient constructors hierarchy to remove Optional parameters
* remove deprecated LlmAgent.canonicalTools method
* remove deprecated LoadArtifactsTool.loadArtifacts method
* update LoopAgent's maxIteration field and methods to be @Nullable instead of Optional
* Remove Optional parameters in EventActions
* remove deprecated url method in ComputerState.Builder
* Remove deprecated create method in ResponseProcessor
* remove McpAsyncToolset constructors
* use @Nullable fields in Event class
* remove methods with Optional params from VertexCredential.Builder

### Features

* add formatting to the RemoteA2A agent so it filters out the previous agent responses and updates the context of the function calls and responses ([0d6dd55](https://github.com/google/adk-java/commit/0d6dd55f4870007e79db23e21bd261879dbfba79))
* add multiple LLM responses to LLM recordings for conformance tests ([bdfb7a7](https://github.com/google/adk-java/commit/bdfb7a72188ce6e72c12c16c0abedb824b846160))
* add support for gemini models in VertexAiRagRetrieval ([924fb71](https://github.com/google/adk-java/commit/924fb7174855b46a58be43373c1a29284c47dfa8))
* Fixing the spans produced by agent calls to have the right parent spans ([3c8f488](https://github.com/google/adk-java/commit/3c8f4886f0e4c76abdbeb64a348bfccd5c16120e))
* Fixing the spans produced by agent calls to have the right parent spans ([973f887](https://github.com/google/adk-java/commit/973f88743cabebcd2e6e7a8d5f141142b596dbbb))
* refactor ApiClient constructors hierarchy to remove Optional parameters ([910d727](https://github.com/google/adk-java/commit/910d727f1981498151dea4cb91b9e5836f91e3ba))
* Remove deprecated create method in ResponseProcessor ([5e1e1d4](https://github.com/google/adk-java/commit/5e1e1d434fa1f3931af30194422800757de96cb6))
* remove deprecated LlmAgent.canonicalTools method ([aabf15a](https://github.com/google/adk-java/commit/aabf15a526ba525cdb47c74c246c178eff1851d5))
* remove deprecated LoadArtifactsTool.loadArtifacts method ([bc38558](https://github.com/google/adk-java/commit/bc385589057a6daf0209a335280bf19d20b2126b))
* remove deprecated url method in ComputerState.Builder ([a86ede0](https://github.com/google/adk-java/commit/a86ede007c3442ed73ee08a5c6ad0e2efa12998a))
* remove executionId method that takes Optional param from CodeExecutionUtils ([be3b3f8](https://github.com/google/adk-java/commit/be3b3f8360888ea1f13796969bb19893c32727e0))
* remove McpAsyncToolset constructors ([82ef5ac](https://github.com/google/adk-java/commit/82ef5ac2689e01676aa95d2616e3b4d8463e573e))
* remove methods with Optional params from VertexCredential.Builder ([0b9057c](https://github.com/google/adk-java/commit/0b9057c9ccab98ea58597ec55b8168e32ac7c9a6))
* Remove Optional parameters in EventActions ([b8316b1](https://github.com/google/adk-java/commit/b8316b1944ce17cc9208963cc09d900c379444c6))
* replace Optional type of version in BaseArtifactService.loadArtifact with Nullable ([5fd4c53](https://github.com/google/adk-java/commit/5fd4c53c88e977d004b9eee8fa3697625ec85f47))
* Trigger traceCallLlm to set call_llm attributes before span ends ([d9d84ee](https://github.com/google/adk-java/commit/d9d84ee67406cce8eeb66abcf1be24fad9c58e29))
* Update converters for task and artifact events; add long running tools ids ([9ce78d7](https://github.com/google/adk-java/commit/9ce78d7c3e1b0fb6d8d4fdce9052a572ffb9e515))
* update LoopAgent's maxIteration field and methods to be @Nullable instead of Optional ([e0d833b](https://github.com/google/adk-java/commit/e0d833b337e958e299d0d11a03f6bfa1468731bc))
* update return type for artifactDelta getter and setter to Map from ConcurrentMap ([d1d5539](https://github.com/google/adk-java/commit/d1d5539ef763b6bfd5057c6ea0f2591225a98535))
* update return type for requestedToolConfirmations getter and setter to Map from ConcurrentMap ([143b656](https://github.com/google/adk-java/commit/143b656949d61363d135e0b74ef5696e78eb270a))
* update return type for stateDelta() to Map from ConcurrentMap ([3f6504e](https://github.com/google/adk-java/commit/3f6504e9416f9f644ef431e612ec983b9a2edd9d))
* update State constructors to accept general Map types ([c6fdb63](https://github.com/google/adk-java/commit/c6fdb63c92e2f3481a01cfeafa946b6dce728c51))
* use @Nullable fields in Event class ([67b602f](https://github.com/google/adk-java/commit/67b602f245f564238ea22298a37bf70049e56a12))


### Bug Fixes

* Explicitly setting the otel parent spans in agents, llm flow and function calls ([20f863f](https://github.com/google/adk-java/commit/20f863f716f653979551c481d85d4e7fa56a35da))
* Make sure that `InvocationContext.callbackContextData` remains the same instance ([14ee28b](https://github.com/google/adk-java/commit/14ee28ba593a9f6f5f7b9bb6003441539fe33a18))
* Removing deprecated InvocationContext methods ([41f5af0](https://github.com/google/adk-java/commit/41f5af0dceb78501ca8b94e434e4d751f608a699))
* Removing deprecated methods in Runner ([0d8e22d](https://github.com/google/adk-java/commit/0d8e22d6e9fe4e8d29c87d485915ba51a22eb350))
* Removing deprecated methods in Runner ([b857f01](https://github.com/google/adk-java/commit/b857f010a0f51df0eb25ecdc364465ffdd9fef65))


### Miscellaneous Chores

* override new version to 0.9.0 ([a47b651](https://github.com/google/adk-java/commit/a47b651b5c4868a603fd79df164b70bc712c3a80))

## [0.8.0](https://github.com/google/adk-java/compare/v0.7.0...v0.8.0) (2026-03-06)


### ⚠ BREAKING CHANGES

* remove methods with Optional params from LiveRequest.Builder
* remove deprecated methods accepting Optional params in InvocationContext
* remove deprecated BaseToolset.isToolSelected method
* remove Optional parameters from LlmResponse.Builder's methods
* remove support for legacy `transferToAgent`, superseded by `transfer_to_agent`

### Features

* add callbacks functionality to the agent executor ([7e8f9dc](https://github.com/google/adk-java/commit/7e8f9dcf82fe7e62aee625fbfaa8673d238ff184))
* add example on how to expose agent via A2A protocol ([e3ea378](https://github.com/google/adk-java/commit/e3ea378051e5c4e5e5031657467145779e42db55))
* Adding a Builder for EventsCompactionConfig ([05fbcfc](https://github.com/google/adk-java/commit/05fbcfc933923ae711cd12e7fc9e587fd8e2685c))
* Adding a SessionKey for typeSafety ([d899f6f](https://github.com/google/adk-java/commit/d899f6f4ad52c84cb4ac8c90d0dc88c22487029c))
* Adding plugin(Plugin... p) helper methods on App and Runner builders ([dc1a192](https://github.com/google/adk-java/commit/dc1a192a81a92870aa5a4af27a9dc90e81cdaf67))
* implement partial event aggregation in RemoteA2AAgent ([e064067](https://github.com/google/adk-java/commit/e0640673d212b9849d312953f192f8da51fae85b))
* remove deprecated BaseToolset.isToolSelected method ([d2f1145](https://github.com/google/adk-java/commit/d2f11456c3a99edd43b3dc0d04743ae7e9390ded))
* remove deprecated methods accepting Optional params in InvocationContext ([88153c8](https://github.com/google/adk-java/commit/88153c833697a9b9c6ec735a69f48a92cbdfc54b))
* remove methods with Optional params from LiveRequest.Builder ([84c62a4](https://github.com/google/adk-java/commit/84c62a48ef7b62641722824fe5ba1200606b7b17))
* remove Optional parameters from LlmResponse.Builder's methods ([a3ac436](https://github.com/google/adk-java/commit/a3ac436bcfa241e90c07485e5da918ec8dbc2b4a))


### Bug Fixes

* Allow injecting ObjectMapper in FunctionTool, default to ObjectMapper (re. [#473](https://github.com/google/adk-java/issues/473)) ([71b1070](https://github.com/google/adk-java/commit/71b10701e753bddaa96d5e6579b759d2b9bb3e92))
* downgrade otel.version to 1.51.0 ([117fedf](https://github.com/google/adk-java/commit/117fedf672bb67c4b078ac75ee81a7710452c5b5))
* Ensure Gemini 3.1 models have events correctly buffered ([acffdb9](https://github.com/google/adk-java/commit/acffdb96bcd8133af99cb0b9426665ba73a83bbc))
* Exit from rearrangeEventsForLatestFunctionResponse if size of events is less than 2 ([5bc3ef8](https://github.com/google/adk-java/commit/5bc3ef89e62eb3f32ba7e45657c9e40c88c3a5e9))
* Fixed issue where events were marked empty if the first part had an empty text; now checks all parts for meaningful content ([a0cba25](https://github.com/google/adk-java/commit/a0cba25d691f4be72bea22b0649ecf2d2c110736))
* prepare JSON serialization for Jackson 2.20.2 and Spring Boot 4.0.2 upgrades ([8c6591b](https://github.com/google/adk-java/commit/8c6591bc4ad86c376cdd70e1bb64f359fbf22fe9))


### Miscellaneous Chores

* revert: switch release please secret to use adk-java-releases-bot's token ([7eafd1b](https://github.com/google/adk-java/commit/7eafd1bd9b16e9ed83dfbc3d0983cfc415c0aaec))


### Code Refactoring

* remove support for legacy `transferToAgent`, superseded by `transfer_to_agent` ([c1ccb2e](https://github.com/google/adk-java/commit/c1ccb2e9d375fedcd7dbb594300e66a1a0488a91))

## [0.7.0](https://github.com/google/adk-java/compare/v0.6.0...v0.7.0) (2026-02-27)


### Features

* Add ComputerUse tool ([d733a48](https://github.com/google/adk-java/commit/d733a480a7a787cb7c32fd3470ab978ca3eb574c))
* add the AgentExecutor config ([e0f7137](https://github.com/google/adk-java/commit/e0f7137253c9bd929fe3ea899e32f4b61f994986))
* drop gemini-1 support in GoogleSearchTool ([15255b4](https://github.com/google/adk-java/commit/15255b48285819c7d3aedb4470e91f37d1bcfaf4))
* Extend url_context support to Gemini 3 in Java ADK ([2c9d4dd](https://github.com/google/adk-java/commit/2c9d4dd5eafe8efe3a2fb099b58e2d0f1d9cad98))
* Extend url_context support to Gemini 3 in Java ADK ([5f5869f](https://github.com/google/adk-java/commit/5f5869f67200831dcbb7ac10ad0d7f44410bc096))
* Handle final and error TaskStatusUpdateEvents ([746e857](https://github.com/google/adk-java/commit/746e857d97c6f356ffe5c20be0ccae85d5a8f989))
* remove model restrictions in BuiltInCodeExecutionTool ([1a593a9](https://github.com/google/adk-java/commit/1a593a996607904eed24b64bc63eecd7708710af))
* Update AgentExecutor so it builds new runner on execute and there is no need to pass the runner instance ([7218295](https://github.com/google/adk-java/commit/72182958586e59ccb3d7490cd207ec2837c5b577))


### Bug Fixes

* change Session events list to a threadsafe implementation by default ([0b5ac92](https://github.com/google/adk-java/commit/0b5ac9214926200c3d65d64d8c10489847c29291))
* deep-merge stateDelta maps when merging EventActions ([ff07474](https://github.com/google/adk-java/commit/ff07474035baec910f0c3fa83b7b1646d8409ffd))
* drop explicit gemini-1 model version check in GoogleMapsTool ([7953503](https://github.com/google/adk-java/commit/7953503e61c547e40a1e1abbece73a99910766c1))
* LlmAgent model name resolution and improve Gemini-3 model detection logic ([313ce85](https://github.com/google/adk-java/commit/313ce8590982346bb8ac631b4bf88da76fb849a4))
* make a mutable copy of function args for the beforeToolCallback invocations ([64d3a77](https://github.com/google/adk-java/commit/64d3a775d68610d20c084678ffdc559cd467e627))


### Documentation

* Update a parameter name in a comment ([5262d4a](https://github.com/google/adk-java/commit/5262d4ae3eca533e1a695e6e2e71c5845055ed5d))

## [0.6.0](https://github.com/google/adk-java/compare/v0.5.0...v0.6.0) (2026-02-19)


### Features

* Add Compact processor to SingleFlow ([ee459b3](https://github.com/google/adk-java/commit/ee459b3198d19972744514d1e74f076ee2bd32a7))
* Add Compaction RequestProcessor for event compaction in llm flow ([af1fafe](https://github.com/google/adk-java/commit/af1fafed0470c8afe81679a495ed61664a2cee1a))
* Add ContextCacheConfig to InvocationContext ([968a9a8](https://github.com/google/adk-java/commit/968a9a8944bd7594efc51ed0b5201804133f350e))
* Add event compaction config to InvocationContext ([8f7d7ea](https://github.com/google/adk-java/commit/8f7d7eac95cc606b5c5716612d0b08c41f951167))
* Add event compaction framework in Java ADK ([dd68c85](https://github.com/google/adk-java/commit/dd68c8565ae43e30c2dd02bc956173ab199ebb56))
* add eventId in CallbackContext and ToolContext ([ac05fde](https://github.com/google/adk-java/commit/ac05fde31ec6a67baf7cacb6144f5912eca029ac))
* add ExampleTool to ComponentRegistry ([2e1b09f](https://github.com/google/adk-java/commit/2e1b09fdd07fb22839ea91bd109e409b44df4f82))
* add response converters to support multiple A2A client events ([4e8de90](https://github.com/google/adk-java/commit/4e8de90f13b995c908fc4c6f742bce836e7209db))
* Add token usage threshold to TailRetentionEventCompactor ([9901307](https://github.com/google/adk-java/commit/9901307b1cb9be75f2262f116388f93cdcf3eeb6))
* Add tokenThreshold and eventRetentionSize to EventsCompactionConfig ([588b00b](https://github.com/google/adk-java/commit/588b00bbd327e257a78271bf2d929bc52875115f))
* Add VertexAiSearchTool and AgentTools for search ([b48b194](https://github.com/google/adk-java/commit/b48b194448c6799e08e778c4efa2d9c920f0c1fb))
* Adding a .close() method to Runner, Agent and Plugins ([495bf95](https://github.com/google/adk-java/commit/495bf95642b9159aa6040868fcaa97fed166035b))
* Adding a new `ArtifactService.saveAndReloadArtifact()` method ([59e87d3](https://github.com/google/adk-java/commit/59e87d319887c588a1ed7d4ca247cd31dffba2c6))
* adding a new temporary store of context for callbacks ([ed736cd](https://github.com/google/adk-java/commit/ed736cdf84d8db92dfde947b5ee84e7430f3ae6d))
* Adding autoCreateSession in Runner ([6dd51cc](https://github.com/google/adk-java/commit/6dd51cc201b15aaa2cebb5372ece647c4484da06))
* Adding GlobalInstructionPlugin ([72e20b6](https://github.com/google/adk-java/commit/72e20b652b8d697e5dc0605db284e3b637f11bac))
* Adding OnModelErrorCallback ([dfd2944](https://github.com/google/adk-java/commit/dfd294448528a9e429ddbbb8e650e432b34fafb2))
* adding resume / event management primitives ([2de03a8](https://github.com/google/adk-java/commit/2de03a86f97eb602dee55270b910d0d425ae75e9))
* Adding TODO files for reaching idiomatic java ([4ac1dd2](https://github.com/google/adk-java/commit/4ac1dd2b6e480fefd4b0a9198b2e69a9c6334c40))
* Adding validation to BaseAgent ([5dfc000](https://github.com/google/adk-java/commit/5dfc000c9019b4d11a33b35c71c2a04d1f657bf2))
* Adding validation to BaseAgent and RunConfig ([503caa6](https://github.com/google/adk-java/commit/503caa6393635a56c672a6592747bcb6e034b8a1))
* Adding validation to InvocationContext 'session_service', 'invocation_id', ([0502c21](https://github.com/google/adk-java/commit/0502c2141724a238bbf5f7a72e1951cbb401a3e8))
* Allow EventsCompactionConfig to have a null summarizer initially ([229654e](https://github.com/google/adk-java/commit/229654e20a6ffc733854e3c0de9049bbad494228))
* enable LoopAgent configuration ([d1a1cea](https://github.com/google/adk-java/commit/d1a1cea4a633f376463d7e47b79bfb67126537ad))
* EventAction.stateDelta() now has a remove by key variant ([32a6b62](https://github.com/google/adk-java/commit/32a6b625d96e5658be77d5017f10014d8d4036c1))
* Extend google_search support to Gemini 3 in Java ADK ([ddb00ef](https://github.com/google/adk-java/commit/ddb00efc1a1f531448b9f4dae28d647c6ffdf420))
* Fix a handful of small changes related to headers, logging and javadoc ([0b63ca3](https://github.com/google/adk-java/commit/0b63ca30294ea05572707c420306ae41bf7d60c7))
* Forward state delta to parent session ([00d6d30](https://github.com/google/adk-java/commit/00d6d3034e07ceaa738a1ff1384d8fd879339b06))
* HITL - remove the events between the confirmed FC & its response ([3670555](https://github.com/google/adk-java/commit/367055544509321e845712b89b793c98e0dc510d))
* HITL - Revert the "Boolean confirmation" changes, we'll fix it differently ([f65e58b](https://github.com/google/adk-java/commit/f65e58bd73ea33b38d5fe43c897b01216ac34ac6))
* **HITL:** Declining a proposal now correctly intercepts the run ([9611f89](https://github.com/google/adk-java/commit/9611f8967e528c6242e17ad3ad5419e0b25fb3fb))
* **HITL:** Let ADK resume after HITL approval is present ([9611f89](https://github.com/google/adk-java/commit/9611f8967e528c6242e17ad3ad5419e0b25fb3fb))
* Improving LoggingPlugin ([acfaa04](https://github.com/google/adk-java/commit/acfaa04284dec12fa7245caee11cd7a3d8e4342c))
* Integrate event compaction in Java ADK runner ([54c826c](https://github.com/google/adk-java/commit/54c826c80c2bfe09056396c2a21f8241f9d2898b))
* Introduce TailRetentionEventCompactor to compact and retain the tail of the event stream ([efe58d6](https://github.com/google/adk-java/commit/efe58d6e0e5e0ff35d39e56bcb0f57cc6ccc7ccc))
* Introduce the `App` class for defining agentic applications ([d7c5c6f](https://github.com/google/adk-java/commit/d7c5c6f4bdc2c2b06448af72bc311abf36b8e726))
* introduces context caching configuration for apps, ported from Python ADK ([12defee](https://github.com/google/adk-java/commit/12defeedbaf6048bc83d484f421131051b7e81a5))
* new ContextFilterPlugin ([f8e9bc3](https://github.com/google/adk-java/commit/f8e9bc30350082f048cb0ded6226f27f80655602))
* Refactor EventsCompactionConfig to require a summarizer ([864d606](https://github.com/google/adk-java/commit/864d6066eb98af6567592055f7cd24cb78defaf3))
* refactor remote A2A agent to use A2A SDK client ([7792233](https://github.com/google/adk-java/commit/7792233832e95dfe1ae93b04d91bd7507c37cc8d))
* Refine bug and feature request issue templates ([3e74c9a](https://github.com/google/adk-java/commit/3e74c9a960cba6582e914d36925516039d57913c))
* register GoogleMapsTool in ComponentRegistry ([464f0b2](https://github.com/google/adk-java/commit/464f0b2fc0231dbe161b0b5fe524687bb304cd49))
* Reorder compaction events in chronological order ([66e2296](https://github.com/google/adk-java/commit/66e22964e67d0756e3351dae93e18aa5ae73f22e))
* Setting up data structures for pause/resume/rewind ([c6c52c4](https://github.com/google/adk-java/commit/c6c52c43439468eb87fc6a029fa25a46a35dd6e7))
* Skip post-invocation compaction if parameters not set ([76f86c5](https://github.com/google/adk-java/commit/76f86c54eb1a242e604f7b43e3ee18940168b6ec))
* Support function calls in LLM event summarizer ([55144ac](https://github.com/google/adk-java/commit/55144aca3c1d77e06cf7101cf2504311c0585ed1))
* support stdio_connection_params in McpToolset config ([cc1588a](https://github.com/google/adk-java/commit/cc1588a3e669dc670595ecbdebb12dc9d2ae40f0))
* Token count estimation fallback for tail retention compaction ([3338565](https://github.com/google/adk-java/commit/3338565cff976fdad1eda1fccafef58c9d4a51ba))
* Update event compaction logic to include events after compaction end times ([ea12505](https://github.com/google/adk-java/commit/ea12505d7c4e22a237db5a8d3f78564ace0b216b))
* Updating Baseline Code executors ([a3f1763](https://github.com/google/adk-java/commit/a3f176322c47354d5c18d8371cb38bd2dd719904))
* updating Telemetry ([5ba63f4](https://github.com/google/adk-java/commit/5ba63f4015d369bc58ad7dfe76198acf003e7450))
* Updating the Tracing implementation and updating BaseAgent.runLive ([8acb1ea](https://github.com/google/adk-java/commit/8acb1eafb099723dfae065d8b9339bb5180aa26f))
* use Credentials' request metadata to populate headers ([e01df11](https://github.com/google/adk-java/commit/e01df116e311016df92e69487c0a6607b00384bc))


### Bug Fixes

* Add name and description to configagent pom.xml ([4948bfc](https://github.com/google/adk-java/commit/4948bfc9a35ea22660f37a6afc3474fab220b630))
* Align InMemorySessionService listSessions with Python implementation ([9434949](https://github.com/google/adk-java/commit/94349499d03f3a131af4464def4b208db52a8feb))
* Always use a mutable HashMap for default function arguments ([c6c9557](https://github.com/google/adk-java/commit/c6c9557ff28feece54265fcff82478156afbe67f))
* emit multiple LlmResponses in GeminiLlmConnection ([7bf55f1](https://github.com/google/adk-java/commit/7bf55f1be6381ae5319bb0532f32c0287461546d))
* Events for HITL are now emitted correctly ([9611f89](https://github.com/google/adk-java/commit/9611f8967e528c6242e17ad3ad5419e0b25fb3fb))
* fix linter error ([f49260e](https://github.com/google/adk-java/commit/f49260e05c5d36b85066caf299fda9346b6ff788))
* Fixing a problem with serializing sessions that broke integration with Vertex AI Session Service ([8190ed3](https://github.com/google/adk-java/commit/8190ed3d78667875ee0772e52b7075dcdaa14963))
* Fixing a regression in InMemorySessionService ([d11bedf](https://github.com/google/adk-java/commit/d11bedf42976242d1c3dd6b99ebae0babe59535c))
* Fixing Vertex session storage ([5607f64](https://github.com/google/adk-java/commit/5607f644c95a053bf381c2021879e6f31d5c6bde))
* HITL endless loop when asking for approvals ([9611f89](https://github.com/google/adk-java/commit/9611f8967e528c6242e17ad3ad5419e0b25fb3fb))
* include usage_metadata events in live postprocessing ([8137d66](https://github.com/google/adk-java/commit/8137d661d7b29eab066c23b7f302068f82423eb7))
* javadocs in ResponseConverter ([be35b22](https://github.com/google/adk-java/commit/be35b2277e8291336013623cb9f0c86f62ed1f43))
* Make FunctionResponses respect the order of FunctionCalls ([a99c75b](https://github.com/google/adk-java/commit/a99c75bf79d86866db26135568bf36b685886659))
* Making stepsCompleted thread-safe ([d432c64](https://github.com/google/adk-java/commit/d432c6414128cf83eb0211eb18ef058dbbcd1807))
* Merging of events in rearrangeEventsForAsyncFunctionResponsesInHistory ([67c29e3](https://github.com/google/adk-java/commit/67c29e3a33bda22d8a18a17c99e5abc891bf19f8))
* Mutate EventActions in-place in AgentTool ([ded5a4e](https://github.com/google/adk-java/commit/ded5a4e760055d3d2bcd74d3bd8f21517821e7d0))
* pass mutable function args map to beforeToolCallback ([e989ae1](https://github.com/google/adk-java/commit/e989ae1337a84fd6686504050d2a3bf2db15c32c))
* populate finishReason in LlmResponse ([dace210](https://github.com/google/adk-java/commit/dace2106cd2451d8271c842da13daff65de0922e))
* Propagate trace context across async boundaries ([279c977](https://github.com/google/adk-java/commit/279c977d9eefda39159dd4bd86acea03a47c6101))
* recursively extract input/output schema for AgentTool ([7019d39](https://github.com/google/adk-java/commit/7019d39e490cef1b4b443d1755547a3a701bc964))
* Reduce the logging level ([dd601ca](https://github.com/google/adk-java/commit/dd601ca8ed939d42fa186113bf0dca31c6e4a6db))
* Remove checking ToolConfirmation from Functions to align with Python SDK ([0724330](https://github.com/google/adk-java/commit/0724330c66d26b2e80e458663ca88bb333c40c2c))
* remove client-side function call IDs from LlmRequest ([99b5fc2](https://github.com/google/adk-java/commit/99b5fc26d791175e4dad2c818191c8c31e4269f6))
* Remove obsolete [@param](https://github.com/param) tags from SessionController Javadoc ([a77971a](https://github.com/google/adk-java/commit/a77971a9ac983acbceab15db7eeb36460a0ba759))
* Replace [@api](https://github.com/api)Note with &lt;p&gt; in Javadoc comments. ([ac16d53](https://github.com/google/adk-java/commit/ac16d53db0d7b0d2a3aa3a12c1db1f819d7c6c21))
* restore invocationContext() method ([c9e2a5b](https://github.com/google/adk-java/commit/c9e2a5b37b31f5fa0e0a193076f7dc836320de97))
* revert: Merging of events in rearrangeEventsForAsyncFunctionResponsesInHistory ([101adce](https://github.com/google/adk-java/commit/101adce314dd65328af6ad9281afb46f9b160c1a))
* update converters package classes ([b66e4a5](https://github.com/google/adk-java/commit/b66e4a5280688a9533ed314103a0b290191a51cf))
* update EmbeddingModelDiscoveryTest package statement ([adeb9dc](https://github.com/google/adk-java/commit/adeb9dca945004334f4af6a6442e41dd856d1612))
* Updated BasePlugin JavaDoc for name parameter ([2e59550](https://github.com/google/adk-java/commit/2e59550eff9ad50e81c310ba83b9d49af6bb8987))


### Documentation

* Update comment in Runner ([fe00ef8](https://github.com/google/adk-java/commit/fe00ef87f9c7cdf3d1005a411055b90cebdd0c98))

## [0.3.0](https://github.com/google/adk-java/compare/v0.2.0...v0.3.0) (2025-09-17)


### ⚠ BREAKING CHANGES

* Allow `beforeModelCallback` to modify the LLM request
* Integrate Memory Service into ADK runtime
* This change requires users to update their configurations to provide a service account JSON file. This enables authentication with cloud services.

### Features

* Add BaseToolset and update McpToolset to use the new interface ([2aa474d](https://github.com/google/adk-java/commit/2aa474dc7106849029ab618a3e00304c25965235))
* Add BaseToolset and update McpToolset to use the new interface ([a211ac4](https://github.com/google/adk-java/commit/a211ac4cdf7914c86ccdd4b67f1c5d6426b22250))
* Add code executor ([5ffa984](https://github.com/google/adk-java/commit/5ffa9848afda1ba383dc602ed6d0419a5a55afbc))
* Add configurable CORS support via application.yml properties ([4d4fe25](https://github.com/google/adk-java/commit/4d4fe257730d4f97ef64758a7b751823aa108dbe))
* Add ContainerCodeExecutor ([a0a1616](https://github.com/google/adk-java/commit/a0a16167162641c6d4134c14aeb8b72acb119cd9))
* Add CORS configuration for local ADK-Web angular ([4d4fe25](https://github.com/google/adk-java/commit/4d4fe257730d4f97ef64758a7b751823aa108dbe))
* Add DeepWiki badge to README ([2a44d51](https://github.com/google/adk-java/commit/2a44d51901e634bfed1935fe94d42c8583363bc0))
* Add GeminiSchemaUtil for converting OpenAPI/MCP `JsonSchema` to `com.google.genai.types.Schema` ([1945fad](https://github.com/google/adk-java/commit/1945fad3e18311cbfd6bf27c80b7d344829a33fc))
* Add include_contents option to LlmAgentConfig to control inclusion of previous event contents in LLM requests ([2bfbc8f](https://github.com/google/adk-java/commit/2bfbc8fe03f521745528b7277688e3308adbc9b0))
* add instruction state injection bypass ([a3746ed](https://github.com/google/adk-java/commit/a3746ed46cf8a616c26f440678d854d0500135fb))
* Add MCP Toolset support for agent configuration ([bdc39f7](https://github.com/google/adk-java/commit/bdc39f738fda8e9f07f929a6b9b4a12a576e0413))
* Add sessionId() and events() to ReadOnlyContext ([a348a30](https://github.com/google/adk-java/commit/a348a30f0833f17a13d2eea2aa248dbbcbfbc561))
* Add support for configuring agent callbacks in YAML ([27c0172](https://github.com/google/adk-java/commit/27c01724d6e96da59379e54e3a9dcc138e494b47))
* Add support for configuring subagents in ADK agents via YAML ([d827eae](https://github.com/google/adk-java/commit/d827eaee3bc2313fac21568acf3f81f152ac9df7))
* Add support for programmatic sub-agent resolution using 'code' key ([c498d91](https://github.com/google/adk-java/commit/c498d911a6227bfec6df9516c75bc07b7d34fc99))
* add support for Streamable HTTP Connections to MCP Tools ([bea3244](https://github.com/google/adk-java/commit/bea3244c585012194b80754d476eee1b803dbecd))
* Add support for streaming tools ([fe1df53](https://github.com/google/adk-java/commit/fe1df539ca1f5d68dfed997405758b5ac5b1b388))
* Add usage metadata to LLM Response model ([f5b8fda](https://github.com/google/adk-java/commit/f5b8fda31279e60c52416a4a8539915248e8b781))
* Add VertexAiCodeExecutor ([e5b1fb3](https://github.com/google/adk-java/commit/e5b1fb39339410ffb01ad67b346a7fd60ebd8954))
* Added JSON Schema for configurable agents ([095eff6](https://github.com/google/adk-java/commit/095eff60e9c42f7dea13e1611f6aa8c14f28d1c8))
* Added serviceAccountJson as a parameter for toolset ([5ab8b14](https://github.com/google/adk-java/commit/5ab8b1409a7ffe5de8a44f73487f999bcb80d465))
* Adds `mvn google-adk:web ...` cli via maven plugin to allow users debug agents with Web UI much easier. ([b02c559](https://github.com/google/adk-java/commit/b02c5592fb4f75615908127729af7016a0362495))
* Adds support for YAML-based basic agents ([9723f8a](https://github.com/google/adk-java/commit/9723f8ac57d657d9a3d469dcb3416f13a1c84398))
* ADK Plugin Base Class ([dc29535](https://github.com/google/adk-java/commit/dc2953545a633db434f2d83d1f539ffd04bf4014))
* AgentStaticLoader; like an 🧝 Elve, instead of the 🧙 mage (fixes [#149](https://github.com/google/adk-java/issues/149)) ([5fcd413](https://github.com/google/adk-java/commit/5fcd4136aadb6e3592c643d766e3ea9d8917cb41))
* Allow LongRunningFunctionTool to be created with an instance ([9bd2bd6](https://github.com/google/adk-java/commit/9bd2bd68875da1e327dee9cc1cbbf23de4070b74))
* Allow max tokens to be customizable in Claude ([bbf38e3](https://github.com/google/adk-java/commit/bbf38e301c18b14ac459dcf151eb54c9239c51c9))
* bypass state injection for instructions constructed with an `InstructionProvider` ([ef2931a](https://github.com/google/adk-java/commit/ef2931a83f383cc85f5233ea08caebb35c67e0e5))
* **config:** Adds `ComponentRegistry` for loading objects in yaml config ([55fffb7](https://github.com/google/adk-java/commit/55fffb753464010f559cce17931d4db3244524db))
* **config:** Adds `resolveAgentClass`, `resolveToolInstance` and `resolveToolClass` to ComponentRegistry for resolving the 3 type of components ([8c107d2](https://github.com/google/adk-java/commit/8c107d23df3ce112f901fa9858b9839e856b6582))
* **config:** Supports loading yaml agents in `mvn google-adk@web ...` ([417a8bc](https://github.com/google/adk-java/commit/417a8bcf12bb2c21cf869554335f9649f9ff7a56))
* Enforce serializable types for FunctionTools ([bd0bb57](https://github.com/google/adk-java/commit/bd0bb576f0d63558bd63492ad543b7adac302525))
* Implement automatic tool discovery for config-based agents ([a2d9533](https://github.com/google/adk-java/commit/a2d95334cbdfe1c84464ae4777fbb592bfe02b7c))
* Implement tool configuration loading ([f27f48c](https://github.com/google/adk-java/commit/f27f48c273fb63c3080cd58554e14acf297196f8))
* Initial tutorials/city-time-weather ([6ce41ef](https://github.com/google/adk-java/commit/6ce41ef318e64212c226884323c425d46a98894e))
* Integrate Memory Service into ADK runtime ([f4f8309](https://github.com/google/adk-java/commit/f4f8309bb559e7139e3e2955b83b15e0ef4a5f67))
* Integrating Plugin with ADK ([c037893](https://github.com/google/adk-java/commit/c037893fe3554e37112ad22641b0a4578b06de0f))
* introduce an experimental parameter to limit number of steps LlmAgent can take ([4983747](https://github.com/google/adk-java/commit/498374717e9d6a3c635365ec2607a89aad8e0a17))
* Introduce ExampleTool for few-shot examples in LlmAgent ([2162f89](https://github.com/google/adk-java/commit/2162f8908232e42abcdf2d7a8fa848933619fc3e))
* Introduced ApplicationIntegrationToolset in JavaADK ([e21807c](https://github.com/google/adk-java/commit/e21807c57118c8466a29a876e70e7dcb79a085f2))
* Introduced ConnectionClient and IntegrationClient to get OPENAPISPEC of connection ([1e114cd](https://github.com/google/adk-java/commit/1e114cd22042fa3b3de252d45a7c291da641d443))
* JBang! 💥 🤯 ([e10e4f9](https://github.com/google/adk-java/commit/e10e4f9be876064001356df49fa797559c54f944))
* Make `FunctionDeclaration.buildFunctionDeclaration` public ([5bf9cb0](https://github.com/google/adk-java/commit/5bf9cb0e90cefc6bea737fbb1c7f19db5738d3c8))
* make readonly context more efficient ([60a1707](https://github.com/google/adk-java/commit/60a1707d53c81f0876db3aa80d5b14941f885019))
* Make StreamableHttpServerParameters class non-final to allow subclassing ([bc3ae43](https://github.com/google/adk-java/commit/bc3ae4349b1734a532d46368567a9476468e28fa))
* **maven:** Supports using custom/subclass of ComponentRegistry to provide tools for agents ([7c7d779](https://github.com/google/adk-java/commit/7c7d77964729f8190ac212cdde06f88bd71ac646))
* pass headers while init mcp client ([744814a](https://github.com/google/adk-java/commit/744814a68fb92894d75a886e966a35f922f6150c))
* pass timeout config while init mcp client ([d255167](https://github.com/google/adk-java/commit/d255167db1a01aac79ab9a8eb9be130567bc8a91))
* provide more detailed logs when mcp tool declaration failed. ([4d5b63a](https://github.com/google/adk-java/commit/4d5b63ae184db6f72893e49eb47484ea4eefcc31))
* Refactors ADK agent loading with a new AgentLoader interface, add CompiledAgentLoader and AgentStaticLoader implementation, move YAML agent loader support to maven_plugin ([0f7904b](https://github.com/google/adk-java/commit/0f7904b903095cfe38822b70d608b4c6899b667a))
* **SseServerParameters:** Add configuration option for connection endpoint ([83899b9](https://github.com/google/adk-java/commit/83899b98e27bb1b5cf072ca09074e811982757c8))
* support AsyncMcpTool ([0c50970](https://github.com/google/adk-java/commit/0c509707fa9efd74e7d5e7a5ef2bf7ec31e1c712))
* support for mcp async toolset ([b867ea2](https://github.com/google/adk-java/commit/b867ea20854fcf57dc83442ac3ab29bc293683e5))
* update ConfigAgentLoader to load agents from the current directory ([008c196](https://github.com/google/adk-java/commit/008c196cd6abdbdbf605701536b92aabf925a3e1))
* Update FunctionTool to handle deserializing arbitrary return types ([a33f4da](https://github.com/google/adk-java/commit/a33f4da0ed73b5ab8ff05f18eb84a856e28ad2d1))
* Update model resolution logic for LLM agents ([4fc83f0](https://github.com/google/adk-java/commit/4fc83f079b630c4dac867989d36f0804f050902c))


### Bug Fixes

* `remove` is a state mutation operation and should also be captured in the delta ([1071f1e](https://github.com/google/adk-java/commit/1071f1e12b916e90efb22a07318a9d356b897a7c))
* Add missing logging for MCP Servers ([e2c4d40](https://github.com/google/adk-java/commit/e2c4d40faf1f8cb20015c82816607bca4f9d63bb))
* Added `httpclient5` dependency to `pom.xml` to fix ADKWebServer instantiating issue ([62eb2ec](https://github.com/google/adk-java/commit/62eb2ec90945b181871174f9b342a2883689bc4c))
* Allow `beforeModelCallback` to modify the LLM request ([8e10df2](https://github.com/google/adk-java/commit/8e10df2a543a6ffc1eb91c9ff135ade19bcd975c))
* Broken Dev UI (fixes [#302](https://github.com/google/adk-java/issues/302)) ([852ebd8](https://github.com/google/adk-java/commit/852ebd88c0720dddf1e7397ef21db3a095bdc101))
* change scheme to https ([7bc003e](https://github.com/google/adk-java/commit/7bc003e50133aeb18c24e3e60dcccd2762049938))
* Check input validity before appending to example ([97f02ab](https://github.com/google/adk-java/commit/97f02ab46c538b680387df7f5c7b1dfcc978b0e6))
* Ensure function call ID is populated before building list of long running function calls ([d204294](https://github.com/google/adk-java/commit/d2042949dc22115294f2fd21433c8b1387044b9b))
* Exclude image labels when sending requests to Gemini API ([7d10299](https://github.com/google/adk-java/commit/7d1029931c89863619f894e48929c521de3dc047))
* exclude Thought from being printed as context ([40af9bb](https://github.com/google/adk-java/commit/40af9bb32a058099292075f352d5229dc010d2c6))
* expose LlmAgent's max steps parameter via a getter ([0431e2b](https://github.com/google/adk-java/commit/0431e2b692adf6e970ea24cf9b7819ed15560dbe))
* Fix Claude LLM when no tools are provided (fixes [#382](https://github.com/google/adk-java/issues/382)) ([99265cf](https://github.com/google/adk-java/commit/99265cf268be4dbd0a82decf5c48bf57b3725b53))
* Fix InMemorySessionService timestamp seconds conversion ([21c09ac](https://github.com/google/adk-java/commit/21c09ac1ca50829ed765292c093853b89df20944))
* Fix the incorrect timestamp in `Event` ([e1214c1](https://github.com/google/adk-java/commit/e1214c136ee40a2843a095a7a7be5acaf7506134))
* Fix view eval case ([315f354](https://github.com/google/adk-java/commit/315f354ea5880b8b2dbc39fde92d7eb33438e35b))
* Fixed AgentStaticLoader bean registration using ApplicationContextInitializer and resolved OpenTelemetry double initialization in tests ([87acdf8](https://github.com/google/adk-java/commit/87acdf8083e7c4dc92273dcde0048ee9be2882fd))
* Flip equals() in LangChain4j for better null safety ([d5c98ad](https://github.com/google/adk-java/commit/d5c98ad1f9a0b6a07fde895bfa7b8f9c0e8e7106))
* formatting error in LangChain4J test ([c4e363a](https://github.com/google/adk-java/commit/c4e363a8b3c29d039fbf4718c20936f95b609fb5))
* handle state removals when applying stateDelta in BaseSessionService.appendEvent ([34151c7](https://github.com/google/adk-java/commit/34151c7977e9d997f73e92d3d7d0e413034758db))
* IncludeContents.None not including user message in request ([c0302b6](https://github.com/google/adk-java/commit/c0302b67716b58213d41fee9ee83876d66483618))
* Increase default MCP client timeouts to 5 minutes ([d46673e](https://github.com/google/adk-java/commit/d46673e23960360491b69d20fff2e399b0606d09))
* Increase max output tokens for Claude to 8k ([90b7bf4](https://github.com/google/adk-java/commit/90b7bf47b7bdb80962c64a983779a3a2b1008878))
* JavaDoc mistake in ParallelAgent ([ff3c803](https://github.com/google/adk-java/commit/ff3c80326be5ea10e4785ff0fc47f087f2cdb193))
* live agents using Gemini don't call tools ([cca154d](https://github.com/google/adk-java/commit/cca154df3dfdf4da35137d4b356ae474139e66c3))
* Make BaseMemoryService nullable in Runner ([2955789](https://github.com/google/adk-java/commit/2955789350a65ac081cdfbb4697c7fdd926d32e8))
* Make sessionService() in InvocationContext public instead of protected ([1ae5639](https://github.com/google/adk-java/commit/1ae5639e5c64f38a2e94018dd6421b2569aeb0bb))
* missing "model" role in Gemini LLM responses ([13dd978](https://github.com/google/adk-java/commit/13dd9789626249225115af01f149959d9e9880c2))
* multiple tool requests with langchain4j ([92631a1](https://github.com/google/adk-java/commit/92631a1cb73cf4e04dfe7ca66288acf66d0d00fa))
* operation should be added irrespective of actions or entities ([55b87ee](https://github.com/google/adk-java/commit/55b87ee4b3f243132308a43abde17b8dba30ff4d))
* Refactor web server components and agent loaders from maven_plugin to dev module ([9e3723b](https://github.com/google/adk-java/commit/9e3723ba51ea820d643398bfecfb17e822f47aeb))
* Remove copy/pasta 🍝 in Mcp[Aync]Tool ([d972b87](https://github.com/google/adk-java/commit/d972b87609c1aab5a95b8d75e8a30ba73bdc9869))
* remove debug logs from base llm flow to prevent accidentally logging user data ([cb95b56](https://github.com/google/adk-java/commit/cb95b56b280c51dc67716fc17e0ded92d0d2c4f5))
* Remove GeminiSchemaUtil and use JsonSchema directly in FunctionDeclaration ([1a93675](https://github.com/google/adk-java/commit/1a93675e1ea4ce8f637498344a77326a83b1ff35))
* Remove network package since it is not used ([a3c47bc](https://github.com/google/adk-java/commit/a3c47bcf40fba8e5413b86d2bc026c00ef5550f7))
* Remove residual web components from maven_plugin ([855da19](https://github.com/google/adk-java/commit/855da19f53c03ba8f458603f6114d015463b170a))
* Removed `FeatureDecorator` class ([a678cca](https://github.com/google/adk-java/commit/a678ccaa894d9db0f069d8f59c9a46bc1113c88c))
* reverting incorrect fix handling appendEvent singles ([5a7ab20](https://github.com/google/adk-java/commit/5a7ab202ae26047796d8ff8a5d6bffcebbb6e180))
* runAsync handles the async response of sessionService.appendEvent ([eb232ee](https://github.com/google/adk-java/commit/eb232ee780c986bfdbae708882c7766854bba5d5))
* Runner now includes Singles from appendEvent in the Rx graph ([b862ad4](https://github.com/google/adk-java/commit/b862ad45212bcb90696df3a4e35902c0e0abc20e))
* Same GenAI version in langchain4j as in core ([6ef972d](https://github.com/google/adk-java/commit/6ef972d9801209542b71f905526be1db78afa73e))
* StreamingToolTest flakiness ([bfdf13c](https://github.com/google/adk-java/commit/bfdf13c147f02022ae45285c25222c4eca790c5e))
* Support parameterized List parameters for Function tools ([89fb519](https://github.com/google/adk-java/commit/89fb519f1567d519367ee41bb993d4c293cb10c7))
* **tool:** Fixes ExitLoopTool by adding `Schema` and description ([0099e5f](https://github.com/google/adk-java/commit/0099e5fe45ad340c53b785442eb85b65ce7cedda))
* Tracking headers not being added to default model use ([2ab2065](https://github.com/google/adk-java/commit/2ab20653c8edf6073bbe6f1e8cb432867cc589f7))
* use a sentinel object instead of null to indicate removal of keys from state ([f1c0602](https://github.com/google/adk-java/commit/f1c060215d7660253068cf7065be39f514f91598))


### Documentation

* Adjust heading levels in WebMojo Javadoc ([62ed9d8](https://github.com/google/adk-java/commit/62ed9d85e35b29fd67e94f1192f3e6e077ad5c11))
* Clarify Code Format and Single Commit on ADK Java CONTRIBUTING ([d094cc2](https://github.com/google/adk-java/commit/d094cc2abf604f38a7fc27e9206d7f965bf2cd59))
* remove stale TODO. #non-breaking ([5117b8d](https://github.com/google/adk-java/commit/5117b8d6c3120e7832996892ce08d710a87c8789))
