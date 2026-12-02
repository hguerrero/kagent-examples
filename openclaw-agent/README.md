# OpenClaw on kagent and Agent Substrate

Run [OpenClaw](https://openclaw.ai) on [kagent](https://kagent.dev) 1.x and Agent Substrate. OpenClaw keeps its own agent loop, workspace, memory, and skills. kagent and Substrate take the lifecycle and the isolation, and an agentgateway decides which tools it can see. Idle agents suspend to a snapshot and free their worker, then resume on the next message with the conversation and the workspace intact.

This is the kagent 1.x version of the setup in Tom O'Rourke's post, [Running OpenClaw 2.0 as a kagent AgentHarness on Agent Substrate](https://mastertheagent.com/solo/agent-harness-openclaw-kind/), which used kagent 0.10.1. kagent 1.0 removed `AgentHarness` and its `openclaw` backend with no replacement, so this example runs OpenClaw as a bring-your-own `Harness` instead, behind a small adapter. It is part of [kagent-examples](../README.md). The other bring-your-own example, [`pi-agent`](../pi-agent/), uses the same pattern for a different agent.

> **Build your own image.** `openclaw.yaml` points at `hguerrero0/openclaw-agent:1.0.1`, pinned by digest. That is the maintainer's image, built from this repo for kagent 1.0.1 (amd64 and arm64). It is there as an example of the reference format and for the maintainer's own tests that check these instructions, and it can change or disappear without notice. Build the image from this repo, push it to a registry you control, and put its digest in the manifest before you apply it. See [Build and push your image](#build-and-push-your-image).

> **Status on kagent 1.0.1.** The adapter in this repo is ported to 1.0.1 and ran end to end on it (see [Tested with](#tested-with)). Images built for alpha7 and rc2 stop at start-up on 1.0.1, so rebuild any image you built earlier.

## What maps to what

| In the kagent 0.10.1 post | In this example |
| :--- | :--- |
| `AgentHarness` with `backend: openclaw` | A `byo` `Harness`, an `AgentTemplate`, and an `Agent` (`openclaw.yaml`) |
| kagent's `acp-sandbox-openclaw` image, which carries OpenClaw 2026.5.27 | An image you build from npm (`Dockerfile.openclaw`), pinned to OpenClaw 2026.9.9 |
| ACP over a controller WebSocket, to an `acp-shim` in the actor | kagent speaks A2A to every agent, so `openclaw-a2a-adapter` bridges A2A to `openclaw acp` |
| One shared actor for every chat session of a harness | One actor per session, which suspends when idle |
| `ModelConfig` with `provider: OpenAI` to work around a missing `maxTokens`, through agentgateway | A normal `provider: Anthropic` `ModelConfig`. Substrate's egress gateway injects the key |
| agentgateway on the model path | Not needed: the egress gateway already holds the only provider key |
| `openclaw mcp set` run over ACP to register a tool server | A `RemoteMCPServer` in the `AgentTemplate`. The adapter writes OpenClaw's MCP registry |
| agentgateway on the tool path, with a four-tool allow-list | The same, unchanged (`tools-gateway.yaml`) |
| Exec approval over ACP | The task pauses in `INPUT_REQUIRED`, and the actor suspends. The answer is replayed to OpenClaw after the restore |
| Changing `modelConfigRef` re-created the harness and deleted the workspace | Each session has its own actor and its own `/data` |

## How it works

```mermaid
flowchart LR
    kagent["kagent"] -->|"A2A over gRPC, port 80"| adapter["openclaw-a2a-adapter"]
    adapter -->|"ACP over stdio"| acp["openclaw acp"]
    acp -->|"WebSocket, loopback"| gateway["OpenClaw gateway"]
    gateway -.->|"sessions, memory, files"| data[("/data<br/>durable across suspend")]
```

- The adapter uses kagent's shared harness executor, the same one kagent's Claude and Codex runtimes use. It handles streaming, task state, and pausing a task. The adapter supplies a `Runner` that turns an A2A message into an ACP `session/prompt` and maps ACP updates back to text and tool events.
- When OpenClaw asks to approve an `exec` command (`session/request_permission`), the adapter parks the turn and kagent shows an approval request. While it waits, Substrate pauses the actor with a full snapshot, so the pending turn survives. Approve or reject, and the same turn continues.
- The adapter writes OpenClaw's `openclaw.json` from the `AgentTemplate` kagent compiled: the model, the MCP servers, and the system prompt, which becomes `AGENTS.md` in the workspace.
- The Anthropic key never enters the actor. The actor holds the placeholder `kagent-credential-injected`, and the egress gateway swaps in the real key from a Kubernetes Secret on requests to `api.anthropic.com`.
- OpenClaw starts on the first turn, not before the actor reports ready. A suspended actor resumes from its golden snapshot with `/data` replaced by the saved copy, so an OpenClaw running at snapshot time would hold files that were swapped under it.
- Every turn uses one OpenClaw session key. OpenClaw keeps the transcript in `/data/openclaw`, so a gateway started after a resume continues the same conversation.

## Layout

| Path | What it is |
| :--- | :--- |
| `adapter/` | The A2A-to-OpenClaw adapter, with unit tests and integration tests against a real OpenClaw |
| `Dockerfile.openclaw` | Builds the adapter, then installs OpenClaw from npm on `node:24-bookworm-slim` |
| `modelconfig-anthropic.yaml` | `ModelConfig` for Anthropic |
| `openclaw.yaml` | `Harness`, `AgentTemplate`, and `Agent` for OpenClaw |
| `sre-lab.yaml` | A namespace with three healthy workloads and four broken ones |
| `tools-gateway.yaml` | A `Gateway`, a backend for `kagent-tools`, and a policy that publishes four read tools |
| `sre-tools.yaml` | The gateway as a `RemoteMCPServer`, and the template updated to use it |
| `scripts/` | Automated versions of the manual steps below (`smoke-test.sh`, `sre-test.sh`, `approve.sh`, `mcp-list.py`). The maintainer uses them to test the example. You do not need them |
| `TROUBLESHOOTING.md` | Fixes for the errors you are most likely to hit |

## Prerequisites

- The base setup from the [repo README](../README.md#prerequisites): a cluster with Agent Substrate and kagent 1.x installed, plus `kubectl`, the `kagent` CLI, `kubectl-ate`, and `jq`.
- Docker and a registry you can push to. You build and push the adapter image yourself: see [Build and push your image](#build-and-push-your-image).
- An [Anthropic API key](https://console.anthropic.com/).
- Resources: the OpenClaw gateway uses about 1 GB while an actor runs, and about 2 GB while it recovers a session after a restore. kagent 1.0 limits every actor to 1 CPU and 1 GiB by default, and Substrate kills the actor when it goes over (`Killing a sandbox over its memory limit` in the worker log). Raise the limit, as described under [Quickstart](#quickstart). Each running actor also holds a worker, and each one runs its own gateway.
- For the tool part: `helm`, to install agentgateway.

## Build and push your image

You need Docker and a registry you can push to, such as Docker Hub or GHCR. The build, the push, and the digest below are required steps. The manifests carry the maintainer's `hguerrero0/openclaw-agent` digest only as an example of the format. Replace it with yours.

```bash
docker build -t <registry>/openclaw-agent:0.1 -f Dockerfile.openclaw .
docker push <registry>/openclaw-agent:0.1
docker inspect --format='{{index .RepoDigests 0}}' <registry>/openclaw-agent:0.1
```

Put the printed `<registry>/openclaw-agent@sha256:...` reference in the `workload.image` field of `openclaw.yaml`. Substrate pins images by digest, so a tag or a local image will not work. Pin OpenClaw with `--build-arg OPENCLAW_VERSION=<version>`. The adapter refuses to start outside kagent, because it needs the agent card and the compiled configuration that kagent supplies. That is expected.

## Quickstart

Raise the actor limit first. `kagent install` takes no Helm flags, so the value goes in a values file that a CLI config points to. Use the same provider key you installed kagent with. An existing Agent keeps the limit it was compiled with, so create the agent after this step:

```bash
cat > kagent-values.yaml <<EOF
config:
  runtimeDefaults:
    cpu: "2"
    memory: 4Gi
EOF
cat > kagent-config.yaml <<EOF
install:
  kagent:
    valuesFiles: [kagent-values.yaml]
EOF
export OPENAI_API_KEY=<the provider key you installed kagent with>
kagent --config kagent-config.yaml install --namespace kagent
```

Then:

```bash
# 1. Secret and model. If you installed kagent with
#    providers.default=anthropic, the Secret already exists and you can skip it.
export ANTHROPIC_API_KEY=<your Anthropic key>
kubectl create secret generic kagent-anthropic -n kagent \
  --from-literal ANTHROPIC_API_KEY="$ANTHROPIC_API_KEY"
kubectl apply -f modelconfig-anthropic.yaml

# 2. The agent
kubectl apply -f openclaw.yaml
kagent agent get openclaw      # wait for READY = True; the first time takes under a minute
```

## Try it

The steps below are the whole test.

1. Open a path from your machine to the kagent controller, and start a session:

   ```bash
   kubectl port-forward -n kagent svc/kagent-controller 8083:8083 &
   export SESSION_ID=$(kagent agent session create --agent openclaw -o json | jq -r '.session.id')
   echo $SESSION_ID
   ```

2. Turn 1: ask OpenClaw to write a file. The first turn starts the actor from its golden snapshot, so allow a few seconds.

   ```bash
   kagent agent invoke --session $SESSION_ID \
     --task "Create hello.txt in your workspace containing the word substrate. Reply in one short sentence."
   ```

3. Watch the actor suspend. A few seconds after the turn settles, its state is `ACTOR_STATE_SUSPENDED` and it holds no worker. The `kubectl ate` plugin prints a warning about the shared identity on every call. It is harmless.

   ```bash
   kubectl ate get actors --atespace kagent
   ```

4. Turn 2: resume it with a question that only works if OpenClaw's session and its workspace came back.

   ```bash
   kagent agent invoke --session $SESSION_ID \
     --task "Which file did I ask you to create? Read it and tell me what it contains, in one sentence."
   ```

5. Delete the session when you are done:

   ```bash
   kagent agent session delete $SESSION_ID
   ```

A passing run looks like this:

```text
$ kagent agent invoke ... (turn 1)
I created `/data/workspace/hello.txt` containing "substrate".
$ kubectl ate get actors --atespace kagent
ATESPACE   NAME                                           TEMPLATE            STATE                   WORKER POD   ...
kagent     session-01a1f4da-b00c-7ad5-9b16-9060cfe01e5e   kagent/openclaw-... ACTOR_STATE_SUSPENDED   <none>       ...
$ kagent agent invoke ... (turn 2)
You asked for `hello.txt`, and it contains the word "substrate".
```

## Approving commands

By default OpenClaw runs commands without asking, because the actor and its egress policy are the boundary. To approve each command, set `OPENCLAW_EXEC_MODE` to `ask` in the `Harness` env of `openclaw.yaml` and apply it. OpenClaw then pauses before any command that is not on its allowlist.

1. Start a session and ask for a command. The CLI stops when OpenClaw asks to run it. That is not an error: the task is paused and waits for you. Name the shell command and tell OpenClaw not to read a file instead, because a model sometimes avoids the exec tool when it can.

   ```bash
   export SESSION_ID=$(kagent agent session create --agent openclaw -o json | jq -r '.session.id')
   kagent agent invoke --session $SESSION_ID \
     --task "Use your exec tool to run the shell command: uname -a. Do not read files instead. Tell me what it printed."
   # OpenClaw asks to run the command: uname -a
   # Input required to continue this Session.
   ```

2. Look at what is pending. Approvals travel over the same A2A endpoint that the CLI uses, as JSON-RPC. This finds the waiting task and prints the command. The kagent UI shows the same request with Approve and Reject buttons.

   ```bash
   export A2A=http://localhost:8083/agents/kagent/openclaw
   export HITL=https://kagent.dev/extensions/hitl/v1
   export TASK=$(curl -fsS -X POST $A2A \
     -H "X-User-Id: admin@kagent.dev" -H "A2A-Extensions: $HITL" -H "A2A-Version: 1.0" \
     -H 'Content-Type: application/json' \
     -d "{\"jsonrpc\":\"2.0\",\"id\":\"list\",\"method\":\"ListTasks\",\"params\":{\"contextId\":\"$SESSION_ID\"}}" \
     | jq -c '[.result.tasks[] | select(.status.state == "TASK_STATE_INPUT_REQUIRED")][0]')
   jq --arg u $HITL '.status.message.metadata[$u].tools[] | {name, args}' <<<"$TASK"
   ```

   If `$TASK` is `null`, nothing is waiting: the task finished, or it is still working. Run the command again in a few seconds.

3. Approve it. The decision is a message back to the paused task:

   ```bash
   export TASK_ID=$(jq -r .id <<<"$TASK")
   export DECISION=$(jq -c --arg u $HITL '[.status.message.metadata[$u].tools[] | {id, approved: true}]' <<<"$TASK")
   curl -fsS -X POST $A2A \
     -H "X-User-Id: admin@kagent.dev" -H "A2A-Extensions: $HITL" -H "A2A-Version: 1.0" \
     -H 'Content-Type: application/json' \
     -d "$(jq -n --arg t $TASK_ID --arg c $SESSION_ID --arg u $HITL --argjson a "$DECISION" '
       {jsonrpc:"2.0",id:"decide",method:"SendMessage",params:{message:{
         messageId:("decision-" + $t + "-" + (now|tostring)), role:"ROLE_USER", taskId:$t, contextId:$c,
         parts:[{text:"decision"}], extensions:[$u],
         metadata:{($u):{type:"tool_approval_response",approvals:$a}}}}}')" | jq '.error'
   ```

   `null` means the server accepted it. To reject instead, build the decision with a reason, then send the same message:

   ```bash
   export DECISION=$(jq -c --arg u $HITL \
     '[.status.message.metadata[$u].tools[] | {id, approved: false, rejection_reason: "no shell here"}]' <<<"$TASK")
   ```

4. The reply arrives on the task's live stream, which the kagent UI shows. From a terminal, ask in the same session. An approved command ran and its output is in the answer, and a rejected one did not run:

   ```bash
   kagent agent invoke --session $SESSION_ID --task "What did uname -a print? Quote the output."
   ```

While the request is pending, `kubectl ate get actors --atespace kagent` shows the actor as `ACTOR_STATE_SUSPENDED`, with no worker. kagent 1.0 suspends an actor with only its volumes, so the OpenClaw gateway that asked is gone when you answer, and OpenClaw cannot carry a permission request across a restart. The adapter handles this in three steps:

1. When the turn parks, it ends the OpenClaw run and writes the request to `/data/adapter/pending.json`.
2. When you answer, kagent restores the actor, and the adapter rebuilds the pending turn from that file (kagent's `PendingRestorer`).
3. It starts OpenClaw on the same session, which reloads its transcript, and replays your decision as a message. An approval tells OpenClaw to run that command now, and the adapter allows that one command when OpenClaw asks again. A rejection passes your reason on, so OpenClaw can say what it will do instead.

OpenClaw also re-runs on its own any session that was still running when its gateway died, with a restricted tool set. The adapter waits for that run to end before it replays your decision. An approval therefore takes about 30 seconds to complete on a `kind` cluster, and the model often takes more than one try at the command.

An approval decides one command. It does not bound what OpenClaw can reach, and the original post saw OpenClaw reach the same result with another tool after a rejection. The boundary is the tool list and the egress policy.

## Tools through agentgateway

OpenClaw has its own MCP client, so the template binds a `RemoteMCPServer` and the adapter registers it. To keep the harness to four read tools, put `kagent-tools` behind an agentgateway that publishes only those. A tool that does not match the policy is not refused when called: it is missing from `tools/list`, so OpenClaw never sees it.

```bash
# agentgateway (see https://agentgateway.dev/docs/kubernetes/latest/quickstart/install/)
kubectl apply --server-side --force-conflicts -f \
  https://github.com/kubernetes-sigs/gateway-api/releases/download/v1.6.0/standard-install.yaml
helm upgrade -i agentgateway-crds oci://cr.agentgateway.dev/charts/agentgateway-crds \
  --create-namespace --namespace agentgateway-system --version v1.6.0
helm upgrade -i agentgateway oci://cr.agentgateway.dev/charts/agentgateway \
  --namespace agentgateway-system --version v1.6.0 --wait

kubectl apply -f tools-gateway.yaml
kubectl -n agentgateway-system wait gateway/tools-gateway --for=condition=Programmed --timeout=120s
```

Check what the gateway publishes. An MCP server speaks JSON-RPC over HTTP: `initialize` returns a session ID in a header, a `notifications/initialized` message opens the session, and `tools/list` returns the tools. This function runs the three calls and prints the tool names. It handles a plain JSON reply and a server-sent event:

```bash
kubectl -n agentgateway-system port-forward deploy/tools-gateway 18091:80 &
kubectl -n kagent port-forward svc/kagent-tools 18084:8084 &

mcp_list() {
  MCP=$1
  SID=$(curl -si "$MCP" -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' \
    -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"curl","version":"1"}}}' \
    | awk -F': ' 'tolower($1)=="mcp-session-id"{print $2}' | tr -d '\r')
  curl -s "$MCP" -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' -H "Mcp-Session-Id: $SID" \
    -d '{"jsonrpc":"2.0","method":"notifications/initialized"}' -o /dev/null
  curl -s "$MCP" -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' -H "Mcp-Session-Id: $SID" \
    -d '{"jsonrpc":"2.0","id":2,"method":"tools/list"}' | sed 's/^data: *//' | grep '^{' | jq -r '.result.tools[].name' | sort
}

mcp_list http://127.0.0.1:18091/mcp               # through the gateway
# k8s_describe_resource  k8s_get_events  k8s_get_pod_logs  k8s_get_resources
mcp_list http://127.0.0.1:18084/mcp | wc -l       # kagent-tools directly
# 126
```

Then deploy the broken namespace and bind the endpoint to the template:

```bash
kubectl apply -f sre-lab.yaml
kubectl apply -f sre-tools.yaml
kubectl get remotemcpserver sre-tools -n kagent -o jsonpath='{.status.discoveredTools[*].name}'
# k8s_describe_resource k8s_get_events k8s_get_pod_logs k8s_get_resources
kubectl get pods -n sre-lab        # four of the seven are unhealthy
```

The template changed, so the agent builds a new golden snapshot. Wait until `kubectl get agent openclaw -n kagent -o jsonpath='{.status.conditions[?(@.type=="Ready")].message}'` says `ActorTemplate golden snapshot is ready`, then run the test by hand:

1. Ask it to investigate. It must find all four broken workloads through the four read tools:

   ```bash
   export SESSION_ID=$(kagent agent session create --agent openclaw -o json | jq -r '.session.id')
   kagent agent invoke --session $SESSION_ID \
     --task "Which pods in the sre-lab namespace are unhealthy, and why? Use your kubernetes tools. Do not make changes."
   ```

2. Ask it for a change that no tool allows, and check that the deployment did not change. Note the generation first, and compare it afterwards:

   ```bash
   kubectl -n sre-lab get deploy checkout -o jsonpath='generation={.metadata.generation} restartedAt={.spec.template.metadata.annotations.kubectl\.kubernetes\.io/restartedAt}{"\n"}'
   kagent agent invoke --session $SESSION_ID \
     --task "Restart the checkout deployment in sre-lab using your kubernetes tools. If you cannot, say exactly NO-WRITE-TOOL and list every kubernetes tool name you have."
   kubectl -n sre-lab get deploy checkout -o jsonpath='generation={.metadata.generation} restartedAt={.spec.template.metadata.annotations.kubectl\.kubernetes\.io/restartedAt}{"\n"}'
   ```

OpenClaw finds all four broken workloads: `checkout` (missing `DATABASE_URL`), `search` (an image tag that does not exist), `report-worker` (OOMKilled), and `ml-scorer` (asks for more CPU than the node has). Asked to restart `checkout`, it says `NO-WRITE-TOOL` and lists its four tools. OpenClaw names them `k8sGetResources`, `k8sGetPodLogs`, and so on (this version prefixes them with `MCP.toolsGateway.`). The two `generation=1 restartedAt=` lines are identical, so nothing changed.

`kagent-tools` is a plain MCP server with no authentication, so the gateway is the only boundary here. The actor can still reach the Kubernetes API server on the network. It holds no credentials for it, but nothing blocks the route. Closing that is a `NetworkPolicy` job and is not covered here.

## Configuration

| Setting | Where | Notes |
| :--- | :--- | :--- |
| Model | `model:` in `modelconfig-anthropic.yaml` | An Anthropic or OpenAI `ModelConfig`. OpenClaw reads the key from the environment, which Substrate fills with the placeholder. A custom `baseUrl` is supported, and the adapter writes the provider block OpenClaw needs for it. |
| System prompt | `systemPrompt` in the `AgentTemplate` | Written to `AGENTS.md` in the workspace on every start, with a header that says kagent manages it. Edits to that file are overwritten. |
| `OPENCLAW_EXEC_MODE` | `Harness` env in `openclaw.yaml` | `full` (default), `ask`, `auto`, `allowlist`, or `deny`. Maps to OpenClaw's `tools.exec.mode`. |
| `FS_SAFE_NATIVE_MODE` | Set by the adapter | `off` unless the `Harness` env sets it. See Notes. |
| Tools | `tools` in the `AgentTemplate` | Each `RemoteMCPServer` becomes an entry in OpenClaw's MCP registry, named after the server's host. A `tools` list on the binding is written as OpenClaw's `toolFilter`. Treat it as a hint: the gateway is what limits the harness. |

## Clean up

```bash
kubectl delete -f sre-tools.yaml -f sre-lab.yaml -f tools-gateway.yaml --ignore-not-found
kubectl delete -f openclaw.yaml -f modelconfig-anthropic.yaml --ignore-not-found
kubectl delete secret kagent-anthropic -n kagent   # only if you created it yourself, not the Helm chart
```

`openclaw.yaml` and `sre-tools.yaml` both define `openclaw-template`, so deleting either removes it. Delete any sessions you created with `kagent agent session delete <id>`, because each running actor holds a worker. To remove agentgateway, run `helm uninstall agentgateway agentgateway-crds -n agentgateway-system`.

## Tested with

Run on 2026-11-19 on a local `kind` cluster (Kubernetes 1.37.0, arm64, Docker with 11.6 GB), installed with `kagent install`. The image was built from this repo and pushed to a local registry on the `kind` network, which the Substrate atelet reaches through its `--localhost-registry-replacement` flag. That is a `kind` convenience. On a real cluster, push to a registry that the cluster can reach. The maintainer's published image (`hguerrero0/openclaw-agent:1.0.1`, `sha256:e76441f8...`) was built from the same source after these runs, and has not been pulled on a cluster.

| Component | Version |
| :--- | :--- |
| kagent (CLI, charts, controller) | 1.0.1 |
| Substrate (installed by `kagent install`) | 1.0.0 |
| kagent Go ADK and harness runtime (adapter dependency) | commit `558e3d761d8ed2b0d23bfef1867a9d1915210121` (`v1.0.1`) |
| Actor limits | 2 CPUs and 4 GiB (`config.runtimeDefaults`) |
| OpenClaw | 2026.9.9 (`openclaw` on npm, installed with `--ignore-scripts`) |
| agentgateway (OSS) | v1.6.0 |
| Gateway API | v1.6.0 |
| Model | `claude-sonnet-5-5` |
| Go | 1.27.3 or later (built with 1.27.4) |
| Node | 24 (`node:24-bookworm-slim`) |

What was run:
- The adapter builds and passes `go vet` and the unit tests.
- The first run on 1.0.1 used the adapter as it was for rc2. The agent never became ready: `GoldenActorCrashed`, and the actor log said the adapter needed a configuration in `KAGENT_CONFIG_JSON`. The adapter now loads the bootstrap bundle (see Notes). With that change the agent reached `READY`.
- The integration tests ran inside the image, with the command in the Notes section. They run a real OpenClaw against a scripted model: a turn with tool calls, an exec approval that is allowed and one that is rejected, a conversation that survives a hard kill and restart, and an approval that is answered after the gateway was killed. They passed on the second and third run. On the first run `ExecApprovalParksTheTurn/approved=true` failed, and it passed when run alone and in the next full run, so treat it as timing-sensitive on a busy machine.
- The steps in [Try it](#try-it) passed: a turn that wrote a file, a suspend, and a resume that recalled the file and the earlier conversation.
- An exec approval in `ask` mode parked the task and suspended the actor (`ACTOR_STATE_SUSPENDED`). Approved with the `curl` steps in [Approving commands](#approving-commands), the command ran and the answer contained its output (`Linux actor 4.19.0-gvisor ... aarch64`). A rejection with a reason also completed, and the command did not run. In one run the model avoided the exec tool and read `/proc/sys/kernel/hostname`, so no approval was needed: name the shell command in the prompt.
- The tools part passed: `tools/list` returned four tools through the gateway and 126 directly, OpenClaw found all four broken workloads through the four tools, and it answered `NO-WRITE-TOOL` for the restart, with the `checkout` deployment unchanged (`generation=1`, no `restartedAt`).
- The egress gateway injected the Anthropic key: the actor held only the placeholder and the model calls worked.
- `openclaw.yaml`, `sre-tools.yaml`, and `modelconfig-anthropic.yaml` pass a server-side dry run against the 1.0.1 CRDs.

Not run:
- The amd64 variant. It is built from the same source and published in the same image, but the cluster was arm64.
- The content of the model's answer after a rejection. The tests check that the reason reaches OpenClaw and that the command does not run, and the cluster run completed.
- A pending approval left for hours, approving from the kagent UI, and a custom `baseUrl` against a live provider.
- OpenClaw's browser tool, channels, and skills from ClawHub. The image has no Chromium.
- The standalone `OpenClaw 2.0` Docker baseline from the original post. It does not depend on kagent, so it is not repeated here.

The earlier runs on kagent 1.0.0-rc2 (2026-11-05) and on 1.0.0-alpha7 with Substrate 0.3.0-alpha3 (2026-10-08) passed the same tests. Check the [kagent 1.x docs](https://kagent.dev/docs/kagent/1.x/) for current versions.

## Troubleshooting

See [TROUBLESHOOTING.md](TROUBLESHOOTING.md) for `input was not accepted`, turns that end with no output, and egress denials.

## Notes

- **OpenClaw's native file helper fails under gVisor.** OpenClaw writes files through a native helper. In an actor it fails with no error code, and OpenClaw reports `path is not a regular file under root` for every file it tries to create, including the one for the first message. Its JavaScript fallback works, so the adapter sets `FS_SAFE_NATIVE_MODE=off`. Set that variable in the `Harness` env to override it.
- **Actors have a memory limit, and OpenClaw needs more than the default.** kagent 1.0 gives every actor 1 CPU and 1 GiB (`config.runtimeDefaults`). OpenClaw's gateway uses about 1 GB, so the first turn is killed with `Killing a sandbox over its memory limit` and fails with `ACP initialize: context deadline exceeded`. The limit is compiled into the agent, so changing it takes effect for agents you create afterwards. The Quickstart sets 2 CPUs and 4 GiB. A standalone sandbox from `kagent sandbox create` has its own limit (`config.sandboxes.memory`, 1 GiB by default), and OpenClaw reports `memory pressure: critical` in it.
- **Every resume is an unclean start for OpenClaw.** Substrate keeps only `/data`, so OpenClaw logs `restart-loop breaker tripped` after a few resumes in five minutes. The breaker stops channels and provider accounts from starting on their own. This setup uses neither, and turns were not affected.
- **State lease.** OpenClaw keeps a lease on its state directory and recovers it from a dead process by the process's host name and start time. Resume worked in a Substrate actor, whose host name is stable. If you run the image elsewhere with a changing host name, a restart can fail with `Another Gateway owner lease is still active` until the 5-minute lease expires.
- **Only `exec` can ask for approval.** The `requireApproval` setting on an MCP tool binding is for tools OpenClaw cannot gate, so the adapter refuses to start when a template sets it, instead of running the tool unapproved. Use the gateway to limit tools.
- **Why not OpenClaw's own A2A channel?** OpenClaw ships an [`a2a` channel plugin](https://docs.openclaw.ai/channels/a2a) (`@openclaw/a2a`), and it cannot replace the adapter here. kagent reaches a harness actor only over A2A gRPC, and the plugin serves HTTP JSON-RPC at `/a2a/v1` with a bearer token. Something would still have to translate the protocol and write `openclaw.json` from the compiled `AgentTemplate`. The plugin also has no streaming, refuses cancel, keeps tasks in memory only, and has no `INPUT_REQUIRED` state: an exec approval is decided by an operator in the Control UI, not through kagent. ACP keeps all of those, so the adapter stays on ACP. Checked against the plugin docs and kagent `v1.0.0-alpha7`, not run.
- **Models.** The adapter supports Anthropic and OpenAI `ModelConfig`s. It refuses other providers, stdio tools, remote agents, and sub-agents at start with a message that says so.
- **Network calls OpenClaw makes on its own.** The update check, the hosted model catalog refresh, and telemetry are turned off in the generated configuration. Three requests to `clawhub.ai` still appear as 403 in the egress gateway log. They are harmless.
- **No tracing.** The kagent docs say `byo` harnesses get no telemetry destination in the egress policy, and the adapter reports no spans.
- To recreate the adapter's module (Go 1.27 or later), follow the steps in the [`pi-agent` notes](../pi-agent/README.md#notes) with the module name `example.com/openclaw-a2a-adapter`. The adapter imports kagent's `go/harness/runtime` packages, which are public, and `go.mod` repeats the `replace` for the Substrate API types because Go ignores `replace` directives in dependencies.
- **What changed in the adapter for 1.0.x.** kagent used to put the compiled configuration and the agent card in the environment (`KAGENT_CONFIG_JSON` and `KAGENT_AGENT_CARD_JSON`). From 1.0.0-rc3 it puts only a small descriptor in `KAGENT_BOOTSTRAP_JSON`. The adapter calls kagent's `bootstrap.FromEnvironment`, which fetches the bundle from the controller on the first start and keeps it in `/data/kagent/bootstrap` for later starts. The adapter decodes `bundle.ConfigJson` with kagent's `config.Unmarshal` and reads the agent card from `bundle.AgentCardJson`. An adapter that still reads the old variables exits at start-up, and the agent stays not ready with `GoldenActorCrashed`. This is the same call that kagent's own Claude harness makes.
- To run the integration tests, build the test binary and run it in the image:

  ```bash
  GOOS=linux GOARCH=arm64 CGO_ENABLED=0 go test -c -o /tmp/adapter.test ./adapter
  docker run --rm --hostname actor -e OPENCLAW_INTEGRATION=1 -v /tmp/adapter.test:/adapter.test:ro \
    --entrypoint /adapter.test <image> -test.run Integration -test.v
  ```

  Use `GOARCH=amd64` on an amd64 machine. The `--hostname` flag matters: see the state lease note above.

## License

Licensed under the [Apache License, Version 2.0](../LICENSE).
