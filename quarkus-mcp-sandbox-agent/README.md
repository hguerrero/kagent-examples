# A Quarkus agent that runs its code in kagent sandboxes, managed through kagent's MCP server

An AI agent written in Java that runs the code it writes inside [kagent](https://kagent.dev) sandboxes, and manages those sandboxes through kagent's own MCP server. It is part of the kagent-examples repository.

The agent is a [Quarkus](https://quarkus.io) service with [LangChain4j](https://docs.langchain4j.dev). The model gets four tools: run Python, run a shell command, write a file, read a file. The agent never runs that code itself. Each chat session gets its own sandbox, and the agent creates, suspends, resumes, and deletes it by calling the sandbox tools of kagent's MCP server (`create_sandbox`, `start_sandbox_process`, `read_sandbox_outputs`, and the rest). The agent runs on your laptop. It needs no pod in the cluster.

> **Your image.** `manifests/sandboxtemplate.yaml` points at an example image, `localhost:5001/python-data@sha256:...`, that exists only in a local registry. Build the image from `sandbox-image/`, push it to a registry that your cluster can reach, and put its digest in the manifest before you apply it. See [Build and push the tools image](#2-build-and-push-the-tools-image).

> **Version.** This example needs kagent 1.1.0 or later, which has standalone sandboxes and the sandbox tools in its MCP server.

## What you get

- **One sandbox per conversation.** The session id maps to a sandbox name. A second session gets a different sandbox and cannot see the first one's files.
- **Files that survive idle time.** When a conversation goes quiet, the agent suspends the sandbox. The next message resumes it, in about 90 ms on `kind`, with the files in `/data/workspace` still there.
- **No idle cost.** A suspended sandbox holds no worker.
- **Recovery from an expired sandbox.** kagent deletes a sandbox when its TTL ends, however busy it is. The agent creates a new one and tells the model that its files are gone.
- **No Kubernetes access.** The agent needs a route to the kagent controller and nothing else. It holds no kubeconfig and no Kubernetes credentials.

## How it works

```mermaid
flowchart LR
    user["you<br/>curl or chat.sh"] -->|"POST /chat/{session}"| agent

    subgraph laptop["Your laptop"]
        agent["Quarkus agent<br/>LangChain4j tools +<br/>SandboxManager"]
    end

    agent <-->|"prompt, tool calls"| llm["LLM"]
    agent -->|"MCP over HTTP, port-forward<br/>create / suspend / resume / delete<br/>start process / read output / files"| mcp

    subgraph cluster["Kubernetes cluster with kagent"]
        mcp["kagent controller<br/>/mcp on :8083"]
        subgraph pool["WorkerPool kagent-default (gVisor)"]
            a1["sandbox qsa-alice<br/>/data/workspace"]
            a2["sandbox qsa-bob<br/>/data/workspace"]
        end
    end

    mcp -->|"places sandboxes on workers,<br/>runs processes and file calls"| pool
```

There is one path, and one credential. Lifecycle calls, running a process, and moving files all go through the same MCP endpoint, so the agent has nothing else to configure. The controller checks who is calling and which sandboxes they own, and it does the work inside the cluster.

### What maps to what

| In the agent | In kagent |
| :--- | :--- |
| A chat session | A `Sandbox`, named `qsa-<session>` |
| The sandbox image and its size | A `SandboxTemplate`, with the image pinned by digest |
| "Run this code" | `write_sandbox_file`, `start_sandbox_process`, `get_sandbox_process`, `read_sandbox_outputs` |
| Idle for 60 s | `suspend_sandbox`. The worker is freed and the files are kept |
| The next message | `resume_sandbox` |
| Idle for 30 minutes | `delete_sandbox` |
| The sandbox expired | `get_sandbox` says `DELETED`, and the agent calls `create_sandbox` again with a new `request_id` |
| Who owns the sandboxes | The identity on the MCP connection. The agent sends `X-User-Id: quarkus-sandbox-agent` |

### Why the model does not get the MCP tools directly

kagent's MCP server also has tools for agents, sessions, and checkpoints, and its sandbox tools ask the caller to handle base64, process ids, and output offsets. The extension would give all of that to the model. This example does not, for three reasons:

- The model would see sandbox ids and could address any sandbox that the identity owns. Here it sees only the session it is in.
- Running one command takes five calls (write, start, poll, read output, decode). A model does that unreliably, and `SandboxManager` does it the same way every time.
- The lifecycle (suspend on idle, replace on expiry) is the agent's job, not something to leave to the model.

So `KagentSandboxes` calls the MCP tools, and `CodingAgent` declares `NoToolProviderSupplier` to keep the extension from adding them to the model's tool list.

## Layout

| Path | What it is |
| :--- | :--- |
| `agent/` | The Quarkus application. Everything below under `agent/` is Java and its settings |
| `agent/src/main/java/.../sandbox/KagentSandboxes.java` | A typed client for the sandbox tools of kagent's MCP server. This is the whole integration with kagent |
| `agent/src/main/java/.../sandbox/SandboxManager.java` | The lifecycle: a sandbox per session, resume, replace, idle suspend and delete |
| `agent/src/main/java/.../agent/` | `CodingAgent`: the LangChain4j AI service. `SandboxTools`: the four tools the model can call |
| `agent/src/main/java/.../api/AgentResource.java` | The REST API |
| `agent/src/main/resources/application.properties` | The model, the MCP connection, and the sandbox settings |
| `config/sandbox-values.yaml` | The Helm values that turn on sandboxes in kagent |
| `manifests/sandboxtemplate.yaml` | The `SandboxTemplate`, the kagent resource that the agent creates sandboxes from |
| `sandbox-image/Dockerfile` | The tools image: Python with `numpy` and `pandas` |
| `scripts/chat.sh` | A small chat client |

## Prerequisites

- A Kubernetes cluster with kagent 1.1.0 or later installed, and a worker pool named `kagent-default`, which the installer creates. Follow the [kagent installation guide](https://kagent.dev/docs/kagent/1.x/setup/installation/), which also lists the cluster requirements. The examples here ran on `kind`.
- On your machine: Java 17 or later (the code compiles for 17 and was run on 21), Docker, `kubectl`, `helm`, `jq`, and the `kagent` CLI. The Maven wrapper is included, so you do not need Maven. The first build downloads the Maven dependencies.
- An [Anthropic API key](https://console.anthropic.com/) in `ANTHROPIC_API_KEY`. To use another model provider, swap the `quarkus-langchain4j-anthropic` extension in `agent/pom.xml` and the `quarkus.langchain4j.*` properties.

The commands use the cluster that your current `kubectl` context points at. Run everything from this directory.

## Quickstart

### 1. Turn on sandboxes in kagent

The Helm chart has no default guest image, and a `SandboxTemplate` does not become `Ready` until one is set. The guest is the small program that kagent starts in every sandbox to run processes and move files. `config/sandbox-values.yaml` sets the image that the [kagent docs](https://kagent.dev/docs/kagent/latest/features/sandboxes/templates/) publish. Check its digest against the release you installed. Then upgrade your release and keep its other values:

```bash
helm upgrade kagent oci://ghcr.io/kagent-dev/kagent/helm/kagent \
  --namespace kagent --version 1.1.0 --reuse-values \
  -f config/sandbox-values.yaml --wait
kubectl rollout status deployment/kagent-controller -n kagent
```

A later `kagent install` runs with its own values and does not keep this one, so repeat this step if the template stops being `Ready` after you reinstall.

### 2. Build and push the tools image

The tools image holds the programs that the agent's code can use. A sandbox has no network, so nothing can be installed at run time. `sandbox-image/Dockerfile` adds `numpy` and `pandas` to the Python image.

kagent runs the image itself, so it must be in a registry that your cluster can pull from, and the `SandboxTemplate` needs it pinned by digest. A local image will not work, and neither will a tag.

Steps 1 to 4 set up a throwaway registry on your machine that a `kind` cluster can reach. It is the quickest way to try the example. You can use any registry that your cluster can reach instead: a public one such as quay.io, Docker Hub or GHCR, or a private one. A private registry works when the worker nodes have the credentials to pull from it (see `imagePullSecrets` in [Tune Agent Substrate](https://kagent.dev/docs/kagent/latest/operations/tune-agent-substrate/)). With your own registry, skip steps 1 to 4, use your own image name instead of `localhost:5001/python-data:0.1` in steps 5 and 6, such as `quay.io/<your-org>/python-data:0.1`, and run `docker login` first if the registry needs it.

If a `kind-registry` container already runs (`docker ps`), and this command prints a match, you already did steps 1 to 4:

```bash
kubectl get ds atelet -n ate-system -o yaml | grep localhost-registry-replacement
```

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

5. Build and push the image. It matches the architecture of the machine that builds it. For a cluster of another architecture, use `docker buildx build --platform linux/amd64,linux/arm64 --push -t <image> sandbox-image` instead.

   ```bash
   docker build -t localhost:5001/python-data:0.1 sandbox-image
   docker push localhost:5001/python-data:0.1
   ```

6. Print the digest:

   ```bash
   docker inspect --format='{{index .RepoDigests 0}}' localhost:5001/python-data:0.1
   ```

7. Put the printed `<registry>/python-data@sha256:...` reference in the `workload.image` field of `manifests/sandboxtemplate.yaml`. This step is required. The file points at an example image, and the digest of your own build is different.

### 3. Create the template

```bash
kubectl apply -f manifests/sandboxtemplate.yaml
kubectl wait sandboxtemplate/python-data -n kagent --for=condition=Ready --timeout=180s
kagent sandbox templates
```

The first time takes up to a minute. kagent starts the image once, takes a golden snapshot, and every sandbox is a restore from that snapshot. If `Ready` does not turn `True`, read the `reason`:

```bash
kubectl get sandboxtemplate python-data -n kagent \
  -o jsonpath='{range .status.conditions[?(@.type=="Ready")]}{.status} {.reason} {.message}{end}'
```

`PreparationFailed` usually means that the guest image from step 1 is missing. `ActorTemplateRetrying` usually means that the cluster cannot pull your image.

### 4. Connect

kagent serves MCP at `/mcp` on the controller's HTTP port, 8083. Forward it and leave it running in one terminal:

```bash
kubectl port-forward -n kagent svc/kagent-controller 8083:8083
```

With the default controller (`server.auth.mode: insecure`) there is no token, and the caller's identity is the `X-User-Id` header. The agent sends `quarkus-sandbox-agent`, and kagent scopes every sandbox to that identity. If your controller requires authentication, get a token as [the controller authentication modes](https://kagent.dev/docs/kagent/latest/operations/runtime/identity#controller-authentication-modes) describe and start the agent with it:

```bash
export QUARKUS_LANGCHAIN4J_MCP_KAGENT_HEADER_AUTHORIZATION="Bearer <token>"
```

This example was run only against `insecure` mode.

### 5. Run the agent

In a second terminal, from the example folder:

```bash
export ANTHROPIC_API_KEY=...
(cd agent && ./mvnw package)
java -jar agent/target/quarkus-app/quarkus-run.jar
```

At startup the agent reads kagent's tool list and warns if the sandbox tools are missing, which means that sandboxes are not enabled. Then it lists the sandboxes it already owns and takes them over.

### 6. Try it

In a third terminal, from the example folder:

```bash
./scripts/chat.sh alice
```

```text
you> Use the sandbox to compute the sum of the first 50 prime numbers.
agent> The sum of the first 50 primes is **5117**. The 50th prime is 229.

you> Create a pandas DataFrame with columns name and score: ann 81, bob 92, cy 77, dee 88. Save it to scores.csv and tell me the mean score.
agent> I saved the DataFrame to `scores.csv` in `/data/workspace`. The mean score is **84.5**.
```

Wait 60 seconds. The agent suspends the sandbox because the session is idle. Sandboxes belong to the agent's identity, so give that identity to the CLI to see them:

```bash
kagent sandbox list --user-id quarkus-sandbox-agent
kagent sandbox list     # empty: the CLI's default identity owns no sandbox
```

Then ask a follow-up in the same session:

```text
you> Who has the highest score, and what is the median? Use the file you saved.
agent> Bob has the highest score, at 92. The median is 84.5.
```

The sandbox resumed from its suspend and `scores.csv` was still there. The agent log shows each step:

```text
suspending qsa-demo, idle for 74s
sandbox qsa-demo suspended in 112 ms
sandbox qsa-demo resumed in 86 ms
```

To see that sessions are isolated, run `./scripts/chat.sh bob` and ask it to show `scores.csv`. It is not there.

You can also drive the lifecycle without a model:

```bash
curl -s localhost:8080/sandboxes
curl -s -X POST localhost:8080/sandboxes/demo/exec -H 'content-type: application/json' \
     -d '{"language":"python","code":"open(\"n.txt\",\"w\").write(\"41\")"}'
curl -s -X POST localhost:8080/sandboxes/demo/suspend
curl -s -X POST localhost:8080/sandboxes/demo/exec -H 'content-type: application/json' \
     -d '{"code":"n = int(open(\"n.txt\").read()) + 1\nprint(n)"}'     # resumes it. Prints 42
curl -s -X DELETE localhost:8080/sandboxes/demo
```

### 7. Clean up

Stop the agent with Ctrl-C. It suspends its running sandboxes before it exits. To delete every sandbox of the agent and the example's resources:

```bash
for id in $(kagent sandbox list --user-id quarkus-sandbox-agent -o json | jq -r '.sandboxes[].id'); do
  kagent sandbox delete "$id" --user-id quarkus-sandbox-agent
done
kubectl delete -f manifests/sandboxtemplate.yaml
```

Stop the port-forward with Ctrl-C. The guest image setting from step 1 stays in your release, and other sandbox templates can use it. To remove it, upgrade again with `--set config.sandboxes.guestImage=""`. If you started the `kind` registry only for this example: `docker rm -f kind-registry`.

## The sandbox lifecycle

`SandboxManager` is the part to read if you build your own orchestrator.

| Event | What the agent does | Typical time on `kind` |
| :--- | :--- | :--- |
| First run in a session | `create_sandbox` with a new `request_id`, the name `qsa-<session>`, and a TTL | About 100 ms |
| Each run | `write_sandbox_file` for the code, `start_sandbox_process`, poll `get_sandbox_process` until `EXITED`, `read_sandbox_outputs` | 20 to 100 ms plus the program's own time. `import pandas` takes about 400 ms |
| Session idle for 60 s | `suspend_sandbox` | About 110 ms |
| Run after a suspend | `resume_sandbox`, then the run | About 90 ms to resume |
| Session idle for 30 minutes | `delete_sandbox` | |
| The TTL ends | The next `get_sandbox` says `DELETED`. The agent creates a new sandbox and tells the model | |
| Agent restarts | At startup it lists its sandboxes. The name derives from the session id, so a session finds its sandbox again | Files survived an agent restart |
| Agent stops | Running sandboxes are suspended | |
| A command runs too long | `kill_sandbox_process`, and the result says it was killed | |

kagent runs a lifecycle call once and, if it fails, leaves the work pending. Its contract is to repeat the same call. `ensureUsable` in `SandboxManager` follows it: it reads the state and the pending operation, repeats the call that moves them forward (the same `request_id` for a create, so a retry finds the same sandbox), and stops at `sandbox.ready-timeout`.

### What a sandbox keeps

This is the part to keep in mind when you design what the agent does. A kagent sandbox snapshots its **files**, the durable directory `/data`, and not its memory. Each command is a new process.

- Files in `/data/workspace` survive a suspend, a resume, and an agent restart.
- Python variables do not survive between calls, and neither do `cd` or shell variables.
- A process id is valid only until the next suspend. The agent never keeps one across calls.

The system prompt tells the model this, so it saves what it needs later to a file. In the run above the model wrote `scores.csv` and read it back on the next turn without being asked to.

## Security

- **The agent's identity.** Every sandbox is owned by the identity on the MCP connection, and kagent shows a sandbox only to its owner. Another identity cannot list, read, or delete the agent's sandboxes, and the agent cannot see anyone else's. Use an identity of its own, as this example does, and not a shared one.
- **The model's reach.** The model sees four tools and nothing else. It never sees a sandbox id, which stays in `SandboxManager`, and LangChain4j injects the session id with `@ToolMemoryId`, so it cannot address another session's sandbox.
- **Inside the sandbox.** The code runs in a gVisor sandbox. It has **no network**: a sandbox has no egress until a `SandboxTemplate` lists an `EgressPolicy`, and this one lists none. Generated code cannot call out, and that is why the image carries `numpy` and `pandas` already. The process runs as root inside the sandbox.
- **Limits that kagent sets.** The MCP tools take at most 1 MiB for a file write and return at most 1 MiB of output per call. A sandbox lives at most `config.sandboxes.maxTtl`, 24 hours by default.
- **The connection.** `kubectl port-forward` is a convenience for a laptop. The `/mcp` endpoint is plain HTTP on the controller's port. For anything else, put it behind TLS and an authentication mode that checks a token, and give the agent that token.

## Configuration

Every setting is in `agent/src/main/resources/application.properties`, and these have an environment variable:

| Variable | Default | What it does |
| :--- | :--- | :--- |
| `ANTHROPIC_API_KEY` | none | Model API key |
| `ANTHROPIC_MODEL` | `claude-sonnet-5-5` | Model |
| `KAGENT_MCP_URL` | `http://localhost:8083/mcp` | kagent's MCP endpoint |
| `KAGENT_USER_ID` | `quarkus-sandbox-agent` | The identity that owns the sandboxes (`insecure` mode) |
| `QUARKUS_LANGCHAIN4J_MCP_KAGENT_HEADER_AUTHORIZATION` | none | `Bearer <token>`, when the controller requires one |
| `SANDBOX_NAMESPACE` | `kagent` | Namespace of the `SandboxTemplate` |
| `SANDBOX_TEMPLATE` | `python-data` | Template for new sandboxes |
| `SANDBOX_TTL` | `2h` | Lifetime of a new sandbox. The controller caps it |
| `SANDBOX_IDLE_SUSPEND` | `60s` | Idle time before a sandbox is suspended |
| `SANDBOX_IDLE_DELETE` | `30m` | Idle time before a sandbox is deleted |
| `SANDBOX_EXEC_TIMEOUT` | `120s` | The longest one command may run |

## REST API

| Endpoint | What it does |
| :--- | :--- |
| `POST /chat/{session}` | Send a text message to the agent. Returns `{reply, sandbox}` |
| `GET /sandboxes` | Every sandbox of the agent, from kagent |
| `GET /sandboxes/{session}` | One sandbox's state |
| `POST /sandboxes/{session}/exec` | Run `{"language": "python" or "shell", "code": "..."}` with no model involved |
| `POST /sandboxes/{session}/suspend`, `.../resume` | Drive the lifecycle by hand |
| `DELETE /sandboxes/{session}` | Delete the sandbox and its files |

Session ids match `[A-Za-z0-9._-]{1,64}`.

## Tests

```bash
(cd agent && ./mvnw test)
```

The 22 tests need no cluster. They run `SandboxManager` against a fake kagent, and `KagentSandboxes` against a fake MCP client. They cover creating, resuming, replacing a deleted sandbox with a new `request_id`, continuing pending lifecycle work, killing a command that runs too long, and decoding output.

## Versions

| Component | Version |
| :--- | :--- |
| kagent (CLI, charts, controller) | 1.1.0 |
| Substrate (installed by `kagent install`) | 1.1.0 |
| Quarkus | 3.40.2.1 |
| Quarkus LangChain4j (LangChain4j, LangChain4j MCP) | 1.15.1 (1.23.0, 1.23.0-beta33) |
| Java | Compiles for 17. Built and run with Temurin 21 |
| Sandbox guest image | `ghcr.io/kagent-dev/kagent/sandbox-guest`, the digest in `config/sandbox-values.yaml` |
| Tools image | `python:3.13-slim` with `numpy` and `pandas` |
| Model | `claude-sonnet-5-5` on Anthropic |
| Cluster | `kind`, one node, arm64 macOS host |

Check the [kagent 1.x docs](https://kagent.dev/docs/kagent/1.x/) for current versions.

## Notes

- **A sandbox id is not a session id.** kagent uses UUIDs for sandbox ids and the agent uses its own session ids. The sandbox *name*, `qsa-<session>`, is the link between them, and the agent finds a sandbox again by name after a restart. Two sandboxes with the same name are possible, because kagent does not enforce unique names. The agent takes the one that expires last.
- **A request id is spent once.** After a sandbox is deleted or expires, its `request_id` cannot create another one. The agent keeps the `request_id` only until it sees the sandbox ready, and uses a new one for a replacement.
- **The TTL is a hard limit.** Using or resuming a sandbox does not extend it. A long conversation can outlive its sandbox. The model is told when that happens and can rebuild what it needs.
- **The code is in `.runs/`.** Each Python run is written to `/data/workspace/.runs/run-NNNN.py` and started with `python3`, so a traceback names a line of the code the model wrote.
- **One command at a time per session.** `SandboxManager` holds a lock per sandbox while a command runs, so two requests for the same session queue.
- **kagent's MCP prompts.** kagent also offers the prompts `sandbox-task` and `sandbox-recovery`. This example does not use them, because it keeps the lifecycle in Java and does not leave it to the model.

## License

See the [repo license](../LICENSE).

---

> **Note: related work.** This example is based on an earlier version of the same idea for Agent Substrate, [`quarkus-langchain4j-sandbox-agent`](https://github.com/hguerrero/agentsubstrate-examples/tree/main/quarkus-langchain4j-sandbox-agent). That version calls the Substrate `ate-api` over gRPC, reaches each sandbox through `kubectl ate proxy actor`, and runs a Python server of its own in the sandbox, which takes about 1,500 lines of Java. Here, kagent's MCP server does all of that through one connection. The trade is that a sandbox keeps its files and not its memory, so Python variables do not survive a suspend there as they do in that version. For the other way to combine kagent, Substrate and Quarkus, where the agent itself runs inside a sandbox as a bring-your-own harness, see the [`quarkus-agent`](../quarkus-agent/) example in this repository.
