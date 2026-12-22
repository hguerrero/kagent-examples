# Quarkus and LangChain4j agent on kagent and Agent Substrate

Write an agent in Java with [Quarkus](https://quarkus.io) and [LangChain4j](https://docs.langchain4j.dev), run it on your machine, then run the same code inside a sandbox on [kagent](https://kagent.dev) 1.x and Agent Substrate. In the sandbox the agent gets its own isolated actor. The actor suspends to a snapshot when it is idle and resumes on the next message with the conversation and the files intact. The agent has no outbound network access except to the model provider, and it never holds the API key.

kagent has built-in runtimes for Go, Python, Claude Code, and Codex. A Java agent uses the fifth option, the bring-your-own (`byo`) `Harness`: you build a container image, and kagent treats what is inside it as opaque. kagent ships helper libraries for Go and Python that do the plumbing. Java has none, so this example does that plumbing itself, in about 700 lines of commented Java, and explains each piece. It is part of [kagent-examples](../README.md). The other bring-your-own examples, [`pi-agent`](../pi-agent/) and [`openclaw-agent`](../openclaw-agent/), put a Go adapter in front of a terminal agent. This one is native: the agent itself speaks the kagent contract.

> **Example image.** `manifests/agent.yaml` points at `localhost:5001/quarkus-agent@sha256:...`, an image built from this repo and pushed to a local registry on a `kind` network. That reference works only on the cluster it was pushed for. Build the image from this repo, push it to a registry that your cluster can reach, and put its digest in the manifest before you apply it. See [Build and push your image](#build-and-push-your-image).

> **Status on kagent 1.1.0.** This example was run end to end on kagent 1.1.0, which installs Substrate 1.1.0 (see [Tested with](#tested-with)). The [repo README](../README.md#install-agent-substrate-and-kagent) pins kagent 1.0.1 for the other examples, so install `v1.1.0` for this one. It was not run on 1.0.x.

## What you will do

1. **Run it locally** (`./mvnw quarkus:dev`). The agent is a normal Quarkus application: you talk to it with `curl`, and it keeps its notes and conversation in a folder.
2. **Put it in a sandbox.** Build an image, apply three small manifests, and talk to the agent in the kagent UI or with the `kagent` CLI. Then watch the actor suspend and resume, see the network policy at work, and change the agent's system prompt without rebuilding.
3. **Read how the Java code meets kagent's contract**, so you can do the same for your own agent.

## How it works

The agent is one LangChain4j AI service with four tools (`AgentTools`): write, read, and list files in a workspace, describe where it runs, and fetch a URL. Nothing in it knows about kagent. Around it sit the pieces that make it a kagent agent.

```mermaid
flowchart LR
    subgraph laptop["On your laptop"]
        curl["curl"] -->|"JSON-RPC, port 9999"| local["Quarkus agent"]
    end
    subgraph cluster["In the cluster"]
        gw["kagent A2A gateway"] -->|"A2A over gRPC, port 80"| actor["Quarkus agent in an actor"]
        actor -->|"TaskStore and Bootstrap, gRPC"| ctl["kagent controller"]
        actor -->|"HTTPS"| egress["egress gateway"] -->|"adds the API key"| model["api.anthropic.com"]
        actor -.->|"notes, conversation"| data[("/data<br/>durable across suspend")]
    end
```

What kagent asks of a bring-your-own image, and where this example does it:

| kagent needs | Why | Where |
| :--- | :--- | :--- |
| Serve `lf.a2a.v1.A2AService` over gRPC on **port 80** | The gateway reaches the actor only this way, and the port cannot be changed | The [A2A Java SDK](https://github.com/a2aproject/a2a-java) server, `quarkus.http.port` in `application.properties` |
| Answer `GET /readyz` on **port 8081** | Substrate probes it, then takes the golden snapshot | `ReadinessCheck`, on the Quarkus management interface |
| Store every task in the controller's **TaskStore** | The controller owns the conversation record, and decides from task state when to suspend the actor | `KagentTaskStore`, `ControllerClient`, `DispatchFence` |
| Fetch the **bootstrap bundle** (optional) | It carries the AgentTemplate's system prompt, so you can change it without a rebuild | `AgentConfig` |
| Keep state under **`/data`** | It is the only directory that survives a suspend | `FileChatMemoryStore`, `AgentTools` |
| Trust the **egress gateway's CA** | The actor's HTTPS goes through the gateway, which re-signs it | `EgressTrust` |

The last section of this README, [How the Java code meets the contract](#how-the-java-code-meets-the-contract), goes through them in order.

## Layout

The example has two folders. `agent/` holds the Java code and everything needed to build the image. `manifests/` holds the kagent configuration that deploys it. They only meet through the image digest in `manifests/agent.yaml`.

| Path | What it is |
| :--- | :--- |
| `agent/src/main/java/.../agent/` | The agent: `Assistant` (the LangChain4j service), `AgentTools`, `FileChatMemoryStore`, `AgentCardProducer`, and `AssistantExecutor`, which connects A2A to the agent |
| `agent/src/main/java/.../kagent/` | What makes it a kagent agent: `KagentRuntime`, `ControllerClient`, `AgentConfig`, `KagentTaskStore`, `DispatchFence`, `TenantInterceptor`, `EgressTrust`, `ReadinessCheck` |
| `agent/src/main/proto/` | `task_store.proto` and `bootstrap.proto`, copied from kagent, for the controller's gRPC services |
| `agent/src/main/resources/application.properties` | Ports, paths, and the model, with a `%actor` profile for the sandbox |
| `agent/src/test/` | Nine unit tests: the bundle digest, the tenant fix, path confinement, and memory on disk |
| `agent/pom.xml`, `agent/mvnw` | The Maven build and its wrapper |
| `agent/Dockerfile` | Builds the app with the Maven wrapper, then runs it on a JRE. Its build context is `agent/` |
| `manifests/modelconfig-anthropic.yaml` | `ModelConfig` for Anthropic. Its Secret reference is what lets the gateway inject the key |
| `manifests/agent.yaml` | `Harness` (`byo`), `AgentTemplate`, and `Agent` |
| `manifests/egresspolicy-example.yaml` | An `EgressPolicy` that allows one more destination, for the [network section](#what-the-sandbox-changes) |
| `TROUBLESHOOTING.md` | Fixes for the errors you are most likely to hit |

## Prerequisites

- **To run it locally:** Java 17 or later, `curl`, `jq`, and an [Anthropic API key](https://console.anthropic.com/). You do not need to install Maven: the project carries the Maven wrapper.
- **To run it in a sandbox:** the base setup from the [repo README](../README.md#prerequisites), with kagent `v1.1.0` (see the status note above). That means a cluster with Agent Substrate and kagent installed, plus `kubectl`, the `kagent` CLI, `kubectl-ate`, and `jq`. You also need Docker and a registry the cluster can pull from. The `kubectl-ate` plugin for Substrate `v1.1.0` is at `https://github.com/kagent-dev/substrate/releases/download/v1.1.0/kubectl-ate-<os>-<arch>`.

kagent 1.x gives every actor 1 CPU and 1 GiB by default. This agent runs inside that with `-XX:MaxRAMPercentage=60`, which leaves the rest of the memory for the JVM's own needs.

## Part 1: Run it on your machine

Every step is one command. Use two terminals: the agent runs in the first and you type in the second. Run the commands from the `quarkus-agent/agent` directory.

1. **Terminal 1.** Export your key and start the agent in Quarkus dev mode. It recompiles when you edit a file. The first run downloads Maven and the dependencies, and after that the agent is ready in about two seconds.

   ```bash
   export ANTHROPIC_API_KEY=<your Anthropic key>
   ```

   ```bash
   ./mvnw quarkus:dev
   ```

2. **Terminal 2.** Check readiness. This is the endpoint on port 8081 that Substrate probes later:

   ```bash
   curl -s localhost:8081/readyz | jq -c .status
   ```

   ```text
   "UP"
   ```

3. Read the agent card. The agent speaks two transports of the A2A protocol on port 9999. **gRPC** is what kagent uses. **JSON-RPC** is only here so that you can use `curl`:

   ```bash
   curl -s localhost:9999/.well-known/agent-card.json | jq '{name, skills: [.skills[].name], interfaces: [.supportedInterfaces[].protocolBinding]}'
   ```

   ```text
   {"name":"quarkus-agent","skills":["Workspace notes"],"interfaces":["JSONRPC","GRPC"]}
   ```

4. Send the first message. The `contextId` is the conversation: messages that share one continue the same conversation, and kagent sets it to the session id. The `messageId` must be new for every message.

   ```bash
   curl -s localhost:9999/ -H 'Content-Type: application/json' -H 'A2A-Version: 1.0' \
     -d '{"jsonrpc":"2.0","id":1,"method":"SendMessage","params":{"message":{"messageId":"m1","contextId":"local-1","role":"ROLE_USER","parts":[{"text":"Save a note called todo.txt that says: buy milk. Then tell me where you are running."}]}}}' \
     | jq -r '.result.task.artifacts[0].parts[0].text'
   ```

   The agent answers with the host name, your operating system, and the workspace under `target/agent-data/workspace`. Your values will differ:

   ```text
   I saved todo.txt with "buy milk". I'm running on host <your host> (macOS aarch64), as user <you>,
   with the workspace at .../quarkus-agent/agent/target/agent-data/workspace.
   ```

5. Send a second message in the same conversation, which only works if the agent remembers the first one:

   ```bash
   curl -s localhost:9999/ -H 'Content-Type: application/json' -H 'A2A-Version: 1.0' \
     -d '{"jsonrpc":"2.0","id":2,"method":"SendMessage","params":{"message":{"messageId":"m2","contextId":"local-1","role":"ROLE_USER","parts":[{"text":"What was the first thing I asked you to do?"}]}}}' \
     | jq -r '.result.task.artifacts[0].parts[0].text'
   ```

   The wording varies from run to run. The answer mentions the note:

   ```text
   You asked me to save a note called todo.txt that says "buy milk." Then you asked where I was running.
   ```

6. Look at what the agent kept on disk. The conversation is one JSON file per `contextId`, and the note is a file in the workspace:

   ```bash
   ls target/agent-data/*
   ```

   ```bash
   cat target/agent-data/workspace/todo.txt
   ```

7. Ask it to fetch a page. On your machine the agent has your network, so this works:

   ```bash
   curl -s localhost:9999/ -H 'Content-Type: application/json' -H 'A2A-Version: 1.0' \
     -d '{"jsonrpc":"2.0","id":3,"method":"SendMessage","params":{"message":{"messageId":"m3","contextId":"local-1","role":"ROLE_USER","parts":[{"text":"Fetch https://example.com and tell me the HTTP status."}]}}}' \
     | jq -r '.result.task.artifacts[0].parts[0].text'
   ```

   ```text
   The HTTP status for https://example.com is 200 (OK).
   ```

8. Stop the agent with `Ctrl+C` in terminal 1, and run the unit tests. They run without a model:

   ```bash
   ./mvnw test
   ```

Remember three results from this part. In the sandbox the host will be different, the files will live on a durable volume, and the fetch in step 7 will fail.

## Part 2: Put it in a sandbox

Run the commands of this part from the `quarkus-agent` directory, one level above `agent/`.

### Build and push your image

You need Docker and a registry that your cluster can pull from. The cluster pulls the image itself, so a local image will not work, and Substrate pins images by digest, so a tag will not work either.

**On a real cluster**, use a registry the cluster can reach, such as Docker Hub or GHCR, and skip to step 5. **On a `kind` cluster**, a throwaway registry is the quickest way (steps 1 to 4).

1. Run a registry on your machine:

   ```bash
   docker run -d --restart=always -p 127.0.0.1:5001:5000 --name kind-registry registry:2
   ```

2. Put it on the `kind` network, so that the cluster nodes can reach it as `kind-registry:5000`:

   ```bash
   docker network connect kind kind-registry
   ```

3. Tell the Substrate worker agent (`atelet`) to pull from it when an image name starts with `localhost`. This patch is a convenience for `kind`, and running `kagent install` again resets it:

   ```bash
   kubectl patch ds atelet -n ate-system --type=json -p '[{"op":"add","path":"/spec/template/spec/containers/0/args/-","value":"--localhost-registry-replacement=kind-registry:5000"}]'
   ```

4. Wait for the `atelet` pods to restart:

   ```bash
   kubectl rollout status ds/atelet -n ate-system
   ```

5. Build the image. The build compiles the app inside Docker, so it needs network access to fetch Maven and the dependencies. It matches the architecture of the machine that builds it. For a cluster of another architecture, use `docker buildx build --platform linux/amd64,linux/arm64 --push -t <image> agent` instead. That was not tested here.

   ```bash
   docker build -t localhost:5001/quarkus-agent:0.1 agent
   ```

6. Push it:

   ```bash
   docker push localhost:5001/quarkus-agent:0.1
   ```

7. Print the digest:

   ```bash
   docker inspect --format='{{index .RepoDigests 0}}' localhost:5001/quarkus-agent:0.1
   ```

8. Put the printed `<registry>/quarkus-agent@sha256:...` reference in the `workload.image` field of `manifests/agent.yaml`.

### Deploy the agent

1. Create the Secret with your key. If you installed kagent with `providers.default=anthropic`, the Secret already exists and you can skip this step:

   ```bash
   kubectl create secret generic kagent-anthropic -n kagent --from-literal ANTHROPIC_API_KEY=<your Anthropic key>
   ```

2. Create the model configuration. It names the provider and the Secret, and that is what lets the egress gateway inject the key:

   ```bash
   kubectl apply -f manifests/modelconfig-anthropic.yaml
   ```

3. Create the agent:

   ```bash
   kubectl apply -f manifests/agent.yaml
   ```

4. Check the agent until `READY` is `True`. The first time takes about 20 seconds:

   ```bash
   kagent agent get quarkus
   ```

`manifests/agent.yaml` holds three resources. This is the whole deployment:

- The **`Harness`** says how the agent runs. `byo: {}` selects the bring-your-own harness, `workload.image` is your image, and `workload.command` is the entrypoint kagent runs in it. `env` turns on the `actor` profile of the Quarkus configuration and names the model.
- The **`AgentTemplate`** says what the agent is: a description, a system prompt, and the `ModelConfig` it uses. A bring-your-own image can ignore all of it. This one reads the system prompt and leaves the model to its own configuration.
- The **`Agent`** pairs the two.

While the agent is `not ready`, kagent starts the image once, waits for `/readyz`, and takes the golden snapshot that every session starts from. A session is then a restore from that snapshot, not a cold start of the JVM.

### Try it in the kagent UI

kagent ships a web UI, and an agent that runs on Agent Substrate gets a conversation view in it like any other agent. Each conversation is one session, and so one actor. The UI talks to the controller inside the cluster, so you do not open a path to the controller or build any request yourself.

1. Open the UI. This forwards the `kagent-ui` service to `http://localhost:8082` and opens your browser. Leave the command running:

   ```bash
   kagent dashboard
   ```

2. Choose **Agents** in the sidebar. The `quarkus` agent is in the list, with `quarkus-template` as its template, `quarkus-harness` as its harness, and the status `Ready`.

3. Choose **quarkus**. The page is an empty conversation.

4. Type the first message and send it. The first turn restores the actor from its golden snapshot, so allow a few seconds:

   ```text
   Save a note called hello.txt that says: substrate. Then tell me where you are running.
   ```

   The answer comes from the sandbox, not from your machine: the host is `actor`, the user is `root`, and the workspace is `/data/workspace`.

5. Open **Substrate** in the sidebar, in a second browser tab. The **Actors** table has one row for the session, with the status `Suspended` and no worker pod once the turn has settled. Use the refresh button if it still says `Running`.

6. Go back to the conversation and send a second message in it. The actor resumes from its snapshot, and the answer only works if the conversation and the note came back:

   ```text
   Which file did I ask you to create, and what word does it contain? One sentence.
   ```

   ```text
   You asked me to create hello.txt, and it contains the word "substrate."
   ```

7. Choose **New conversation** in the agent's navigation to start another session with its own actor and its own `/data`. It does not see `hello.txt`.

The UI sends every message as a streaming request, so the agent card declares `streaming: true`. See [TROUBLESHOOTING.md](TROUBLESHOOTING.md) if a conversation stays on `Sent`.

### Try it from the command line

The same test with the `kagent` CLI and the `kubectl ate` plugin.


1. **Terminal 1.** Open a path from your machine to the kagent controller, and leave it running:

   ```bash
   kubectl port-forward -n kagent svc/kagent-controller 8083:8083
   ```

2. **Terminal 2.** Start a session. A session is one conversation with one actor. The command prints JSON, and the id is the `id` field inside `session`:

   ```bash
   kagent agent session create --agent quarkus -o json
   ```

3. Put the id in a variable, so that the next commands can use it:

   ```bash
   export SESSION_ID=<the session id>
   ```

4. Turn 1: ask the agent to write a note. The first turn restores the actor from its golden snapshot, so allow a few seconds.

   ```bash
   kagent agent invoke --session $SESSION_ID --task "Save a note called hello.txt that says: substrate. Then tell me where you are running."
   ```

5. Watch the actor suspend. A few seconds after the turn settles, its state is `ACTOR_STATE_SUSPENDED` and it holds no worker. The `kubectl ate` plugin prints a warning about the shared identity on every call. It is harmless.

   ```bash
   kubectl ate get actors --atespace kagent
   ```

6. Turn 2: resume it with a question that only works if the conversation and the note came back.

   ```bash
   kagent agent invoke --session $SESSION_ID --task "Which file did I ask you to create, and what word does it contain? One sentence."
   ```

7. Delete the session when you are done. Wait until step 5 shows `ACTOR_STATE_SUSPENDED` first: while the actor is still suspending, the command fails with `runtime suspension has not settled`, and you can run it again a few seconds later.

   ```bash
   kagent agent session delete $SESSION_ID
   ```

A passing run looks like this. Turn 1 reports a different world than your laptop: the host is `actor`, Linux, user `root`, and the workspace is on the durable volume. Turn 2 names the file and the word, which only works if both survived the suspend:

```text
$ kagent agent invoke ... (turn 1)
I saved hello.txt with the text "substrate". I'm running on host "actor" (Linux aarch64) as root, with the workspace at /data/workspace.
$ kubectl ate get actors --atespace kagent
ATESPACE   NAME                                           TEMPLATE                      STATE                   WORKER POD   ...
kagent     session-01a29ab8-aeca-7b00-8987-6bc01aabaccf   kagent/quarkus-0a1a69831713   ACTOR_STATE_SUSPENDED   <none>       ...
$ kagent agent invoke ... (turn 2)
You asked for hello.txt, and it contains the word "substrate".
```

#### Read the actor's log

The agent logs what it does with the controller. The actor must be running for this, so use a new session and start the log right after you send a turn. `kubectl ate logs actor` fails with `is not currently running on any worker pod` for a suspended actor, and the stream ends when the actor is checkpointed, so you may need to run it again until it connects.

1. In terminal 2, create a session and export its id, as in steps 2 and 3 above.
2. Open terminal 3, and send a turn from it, as in step 4 above.
3. In terminal 2, right away, stream the log:

   ```bash
   kubectl ate logs actor session-$SESSION_ID -a kagent
   ```

The lines to look for:

```text
INFO  EgressTrust   trusting 1 certificate(s) from /run/kagent/egress/trust-bundle.pem
INFO  AgentConfig   loaded the kagent bundle for revision 0a1a6983...
INFO  io.quarkus    quarkus-agent 1.0.0 on JVM started in 2.076s. Listening on: http://0.0.0.0:80. Management interface listening on http://0.0.0.0:8081.
Actor restored
DEBUG AssistantExecutor  turn for task 77be46f6-..., dispatch id f852ae99-...
DEBUG KagentTaskStore    saved task 77be46f6-... as TASK_STATE_SUBMITTED, version 168
DEBUG KagentTaskStore    saved task 77be46f6-... as TASK_STATE_SUBMITTED, version 170
DEBUG KagentTaskStore    saved task 77be46f6-... as TASK_STATE_WORKING, version 172
```

After these, the agent saves the finished task and logs `settled task <id> at version <n>`. The settle is what lets the controller suspend the actor: a moment later the `kubectl ate get actors` output shows `ACTOR_STATE_SUSPENDED`. The log stream usually ends before you can read that line. The JVM start-up lines are printed again on every restore, because the log replays from the snapshot. The versions go up by two on each save, and their numbers are the controller's.

### What the sandbox changes

The agent is the same code. Four things differ, and each one is a line of configuration, not code. Wherever a step below says to start a new session and ask the agent something, you can do it in the UI instead: choose **New conversation** on the `quarkus` agent, and type the message.

#### 1. The actor is isolated and has its own durable volume

You saw it in turn 1 of [Try it from the command line](#try-it-from-the-command-line): a different host, a different operating system, a different user, and `/data/workspace` instead of your `target/` folder. Each session has its own actor and its own `/data`, so two sessions never see each other's notes. There is nothing more to run.

#### 2. The network is closed by default

1. Start a new session and export its id, as in steps 2 and 3 of [Try it from the command line](#try-it-from-the-command-line).

2. Ask the agent to fetch the page it fetched on your laptop:

   ```bash
   kagent agent invoke --session $SESSION_ID --task "Fetch https://example.com and tell me the HTTP status."
   ```

   ```text
   The fetch failed with a connection error (java.net.ConnectException) ...
   ```

3. Read the egress gateway's log. It has one line per request that it passes, with the host and the status. A connection that the gateway refuses is logged as a `proxy error` warning, and the blocked host is not among the requests:

   ```bash
   kubectl logs -n ate-system deploy/atenet-egress --tail=100
   ```

The model call to `api.anthropic.com` works because the `ModelConfig` names a provider, so kagent grants that destination. The calls to the controller work because kagent grants those too. Nothing else is allowed.

#### 3. You grant more with an `EgressPolicy`

The policy lists origins, and an `Agent` selects it with `egressPolicyRefs`. An origin is a scheme and a host, such as `https://api.github.com`. A rule on it can also inject a credential from a Secret, the way the model key is injected. See `docs/architecture/egress-policies.md` in the [kagent repo](https://github.com/kagent-dev/kagent) for the full syntax.

1. Create the policy that allows `example.com`:

   ```bash
   kubectl apply -f manifests/egresspolicy-example.yaml
   ```

2. Select it from the agent:

   ```bash
   kubectl patch agent quarkus -n kagent --type merge -p '{"spec":{"egressPolicyRefs":[{"name":"allow-example-com"}]}}'
   ```

3. Start a new session and export its id, as in steps 2 and 3 of [Try it from the command line](#try-it-from-the-command-line). A session keeps the access it started with, so an old session does not get the new grant.

4. Ask for the page again:

   ```bash
   kagent agent invoke --session $SESSION_ID --task "Fetch https://example.com and tell me the HTTP status and the page title."
   ```

   ```text
   The HTTP status is 200 and the page title is "Example Domain".
   ```

5. To undo the example, delete the policy and remove the reference:

   ```bash
   kubectl delete -f manifests/egresspolicy-example.yaml
   ```

   ```bash
   kubectl patch agent quarkus -n kagent --type json -p '[{"op":"remove","path":"/spec/egressPolicyRefs"}]'
   ```

#### 4. The system prompt lives in the cluster

The agent reads its system prompt from the bootstrap bundle, which kagent compiles from the `AgentTemplate`. Change the template, and new sessions follow it with no rebuild and no new image.

1. Print the current revision of the agent and note it:

   ```bash
   kubectl get agent quarkus -n kagent -o jsonpath='{.status.latestSuccessfulRevision}'
   ```

2. Change the system prompt in the template:

   ```bash
   kubectl patch agenttemplate quarkus-template -n kagent --type merge -p '{"spec":{"systemPrompt":"You are a pirate note-taker. Start every answer with the word Arr. Keep answers short."}}'
   ```

3. Run the command from step 1 again until it prints a different revision. A session that starts before that uses the old prompt.

4. Start a new session and export its id, as in steps 2 and 3 of [Try it from the command line](#try-it-from-the-command-line).

5. Ask a question:

   ```bash
   kagent agent invoke --session $SESSION_ID --task "What notes do you have?"
   ```

   ```text
   Arr, the workspace be empty, so I've got no notes stored yet. ...
   ```

Sessions that already exist keep the revision they started with. Applying `manifests/agent.yaml` again puts the original prompt back.

## How the Java code meets the contract

Everything above runs because of the classes in `src/main/java/.../kagent/`. They are the Java equivalent of the helper that kagent ships for Go. Read them in this order.

**`KagentRuntime`: am I in an actor?** kagent describes an actor in two places: the `KAGENT_BOOTSTRAP_JSON` environment variable, and the file `/run/kagent/identity/name`, whose content is `session-<uuid>`. Every call to the controller names that session. On your laptop neither exists, so the same code runs as a stand-alone agent with its tasks in memory. That is why Part 1 needs no cluster.

**The A2A server and `AssistantExecutor`: one turn.** The A2A SDK serves `lf.a2a.v1.A2AService` over gRPC and hands each message to an `AgentExecutor`. `AssistantExecutor` runs one turn in four steps, and the order matters:

1. Read the **dispatch id** from the request headers. Before the gateway forwards a message, it reserves a dispatch in the controller, which stops the controller from suspending the actor while a message is on its way. The id arrives in the `x-kagent-dispatch-id` gRPC header, and the first task save must repeat it (`DispatchFence` holds it, because the SDK's task store does not see headers).
2. Emit `submitted` and `working`, then **wait until the controller has stored the task** (`KagentTaskStore.awaitActive`). Only then call the model. Otherwise the controller could suspend the actor in the middle of a model call.
3. Run the agent, and emit its answer as an artifact.
4. Emit `completed` last. The task store settles the task on that save, and the controller may suspend the actor straight after, so nothing may happen after it.

```mermaid
sequenceDiagram
    participant G as kagent gateway
    participant A as Quarkus agent
    participant C as controller (TaskStore)
    participant M as api.anthropic.com
    G->>C: reserve a dispatch
    G->>A: SendMessage (header x-kagent-dispatch-id)
    A->>C: CreateTask submitted, with the dispatch id
    A->>C: UpdateTask working
    A->>M: model call, through the egress gateway
    A->>C: UpdateTask completed
    A->>C: SettleTask
    C-->>A: suspend the actor
```

**`KagentTaskStore`: the controller owns the conversation.** The SDK keeps tasks in a `TaskStore`. This class is the SDK's in-memory store with write-through to the controller's `TaskStoreService`: `CreateTask` for a task's first save, `UpdateTask` with the version the controller returned for each later save (a stale version is refused), and `SettleTask` once a save puts the task in a final or waiting state. An agent that skips this still answers messages, but the controller never learns that the task finished, so the conversation is not recorded and the actor is not suspended. This part of the contract is described in kagent's architecture notes and not on the bring-your-own docs page: an in-memory store is not enough. The calls retry for up to two minutes on `UNAVAILABLE`, because a controller restart looks like that from inside an actor.

**`ControllerClient`: the placeholder.** Every call to the controller carries `authorization: Bearer placeholder`. It is not a secret. The egress gateway replaces it with the actor's own short-lived token. Without a header to replace, the gateway forwards the call as it is and the controller rejects it. This is also why the agent holds no credential that could leak into a snapshot. The model key works the same way: the agent sends `kagent-credential-injected`, and the gateway puts the real key in its place on requests to `api.anthropic.com`.

**`AgentConfig`: the bootstrap bundle.** The actor does not receive its configuration in the environment. It receives a descriptor, and fetches the bundle itself: `BootstrapService/GetBootstrapConfig` on the controller, then a check of the revision and the SHA-256 digest against the descriptor, then a copy in `/data/kagent/bootstrap/bundle.pb` so a resumed actor never asks again. The bundle is JSON. This agent reads `agent.instruction`, the system prompt. The bundle also carries `agent.model` and the tool bindings, which this agent leaves to its own configuration. Skipping the bundle entirely is allowed, and kagent then treats the agent as opaque.

**`TenantInterceptor`: one line that costs an hour.** The gateway sends the agent's `namespace/name` as the A2A `tenant` on every request. kagent's Go runtime ignores it. The Java SDK takes it for a multi-tenancy key and answers `Tenant contains invalid characters`, because of the slash. An actor serves one agent, so the interceptor clears the field.

**`EgressTrust`: the JVM and the gateway's CA.** The egress gateway re-signs HTTPS with its own certificate authority, which kagent mounts at `/run/kagent/egress/trust-bundle.pem`. kagent also sets `SSL_CERT_FILE` and similar variables. Go, Python, and Node read them, and the JVM does not. At start-up, `EgressTrust` converts the PEM file to a PKCS12 truststore and sets the `javax.net.ssl.trustStore` properties, before any HTTPS client exists. Without it, the model call fails with `PKIX path building failed`.

**`ReadinessCheck`.** Substrate probes `GET /readyz` on port 8081 and may snapshot the actor as soon as it answers 200. The check answers 200 only after start-up has finished.

To build your own agent on this, replace `Assistant` and `AgentTools`, and keep the `kagent` package and the four steps of `AssistantExecutor`.

## Configuration

| Setting | Where | Notes |
| :--- | :--- | :--- |
| Model | `model:` in `manifests/modelconfig-anthropic.yaml` and `AGENT_MODEL` in `manifests/agent.yaml` | Keep the two the same. `ModelConfig` makes kagent allow the provider and inject the key. `AGENT_MODEL` is what the agent asks for. The default is `claude-haiku-5-5`. |
| `ANTHROPIC_API_KEY` | Your shell, locally. The `kagent-anthropic` Secret, in the cluster | In an actor the agent sends the placeholder `kagent-credential-injected`, set in the `%actor` profile. Do not put your key in `manifests/agent.yaml`. |
| `QUARKUS_PROFILE=actor` | `Harness` env in `manifests/agent.yaml` | Turns on the `%actor.*` lines in `application.properties`: port 80, the data directory `/data`, the placeholder key, and the egress CA. |
| `command` | `Harness` in `manifests/agent.yaml` | `java -XX:MaxRAMPercentage=60 -jar /app/quarkus-run.jar`. Sizes the heap inside the actor's memory limit. |
| System prompt | `systemPrompt` in the `AgentTemplate` | Read from the bundle. The built-in prompt in `AssistantExecutor` is used locally and when the template has none. |
| `agent.data-dir` | `application.properties` | Where the workspace, the conversations, and the bundle live. `target/agent-data` locally and `/data` in an actor. |
| `quarkus.langchain4j.chat-memory.memory-window.max-messages` | `application.properties` | How many messages of a conversation the model sees. 40 by default. |
| Resources | Helm values, `config.runtimeDefaults` | The default 1 CPU and 1 GiB is enough here. Raise it as the README of [`openclaw-agent`](../openclaw-agent/#quickstart) shows. |

## Clean up

```bash
kubectl delete -f manifests/agent.yaml -f manifests/modelconfig-anthropic.yaml
kubectl delete -f manifests/egresspolicy-example.yaml --ignore-not-found
kubectl delete secret kagent-anthropic -n kagent   # only if you created it yourself, not the Helm chart
```

Delete any sessions you created with `kagent agent session delete <id>`, because each running actor holds a worker. If you started the `kind` registry: `docker rm -f kind-registry`.

## Tested with

Run on 2026-12-21 on a local `kind` cluster (Kubernetes 1.37.0, arm64, Docker with 11.6 GB), installed with `kagent install` from the 1.1.0 CLI. The image was built from this repo and pushed to a local registry on the `kind` network, which the Substrate atelet reaches through its `--localhost-registry-replacement` flag. That is a `kind` convenience. On a real cluster, push to a registry that the cluster can reach.

| Component | Version |
| :--- | :--- |
| kagent (CLI, charts, controller) | 1.1.0 |
| Substrate (installed by `kagent install`) | 1.1.0 |
| `kubectl-ate` | 1.0.0 for the runs below. 1.1.0 was checked for `get actors` and `logs actor` |
| Quarkus | 3.40.2.1 |
| Quarkus LangChain4j (LangChain4j) | 1.15.1 (1.23.0) |
| A2A Java SDK | 1.6.0.Final (`org.a2aproject.sdk`) |
| Java | Built for 17. Run locally on Temurin 17.0.20 and in the image on Temurin 21 |
| Model | `claude-haiku-5-5` on Anthropic |

What was run:
- The nine unit tests, and the steps of [Part 1](#part-1-run-it-on-your-machine): dev mode and the packaged jar, tools, memory on disk, and the `fetchUrl` tool on a laptop.
- The steps in [Try it in the kagent UI](#try-it-in-the-kagent-ui) and [Try it from the command line](#try-it-from-the-command-line) passed against the image in `manifests/agent.yaml`: a turn that wrote a note, a suspend (`ACTOR_STATE_SUSPENDED`, no worker), and a resume that recalled the note and the earlier turn.
- In the actor: the bootstrap bundle fetched and verified, the first save carrying the dispatch id, `SettleTask` followed by a checkpoint, and the model call through the egress gateway with the placeholder key.
- The sandbox section: the blocked fetch, the `EgressPolicy` grant, and a changed `systemPrompt` followed by a new session.

Not run:
- An amd64 cluster or image. The image is built for the architecture of the machine that runs `docker build`, and the cluster was arm64.
- kagent 1.0.x. The contract and the `v1alpha3` `Harness` were checked against 1.1.0 only.
- A controller URL that uses `https`. `ControllerClient` supports it by using the JVM's trust, but the actor's truststore holds only the egress CA, and that path was not exercised. The URL in the test cluster was `http://kagent-controller.kagent.svc.cluster.local:8083`.
- Cancelling a task while the model runs, and more than one message in flight. kagent sends one message at a time to an actor, and `AssistantExecutor.cancel` only marks the task cancelled. It does not interrupt the model call.

## Troubleshooting

See [TROUBLESHOOTING.md](TROUBLESHOOTING.md) for `Tenant contains invalid characters`, `PKIX path building failed`, a conversation that is forgotten, and an agent that is `READY` but fails on its first message.

## Notes

- **No idle report.** kagent's Go and Python runtimes also call `TaskStoreService.ReportIdle`, which asks the controller to suspend an actor that woke up without receiving a message. This agent does not. A session that never got a message stayed suspended in the test (checked for one minute). The case `ReportIdle` covers, an actor that wakes with no message, was not tested. kagent also suspends such an actor after `idleTimeout`, 300 seconds by default.
- **Streaming in name only.** The agent card declares `streaming: true`, because the kagent UI sends every message as a streaming request and the A2A SDK refuses those when the card says no. The agent does not stream the model's tokens: it emits `submitted`, `working`, one artifact with the whole answer, and `completed`. Streaming tokens would mean one TaskStore write to the controller per chunk.
- **No human approval.** The `byo` harness card declares no approval extension, and this agent does not pause a task for input.
- **The actor runs as root** inside its gVisor sandbox, as the first turn shows, and the `Dockerfile` sets no `USER`. The agent creates its directories under `/data` itself on first use.
- **The `fetchUrl` tool is for the demonstration.** A tool that fetches any URL is the kind of tool that a closed network exists to contain. Remove it from `AgentTools` if you reuse the code.
- **A message field and a `bytes` field are the same on the wire.** `task_store.proto` is a copy of kagent's, with two changes that do not alter the wire format: the `buf.validate` annotations are removed, and the fields typed `lf.a2a.v1.*` are declared as `bytes`, so that the SDK's own classes do the conversion without a second copy of `a2a.proto`. Pull a newer copy from `proto/kagent/runtime/v1/` in the kagent repo when you move to a newer kagent.
- **Why an `@ApplicationScoped` AI service.** A Quarkus LangChain4j AI service is request scoped by default, and its memory is dropped when the request ends. The A2A SDK calls the agent from its own threads and a conversation spans many calls, so `Assistant` is application scoped. Without it, the agent forgets every message.

## License

Licensed under the [Apache License, Version 2.0](../LICENSE).
