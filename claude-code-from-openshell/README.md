# Claude Code on kagent and Agent Substrate: a migration from OpenShell

Move the Claude Code setup from the NVIDIA [OpenShell GitHub Push Access tutorial](https://docs.nvidia.com/openshell/tutorials/github-push-access) to [kagent](https://kagent.dev) 1.x and Agent Substrate. kagent ships a Claude runtime, so there is no adapter and no image to build: the migration is configuration. Idle agents suspend to a snapshot and free their worker, then resume on the next message with the conversation intact.

It is part of [kagent-examples](../README.md). For an agent without a built-in runtime, see the sibling example [`pi-agent`](../pi-agent/), which needs an A2A adapter.

## What maps to what

| OpenShell tutorial | This example |
| :--- | :--- |
| Image with Claude Code, `git`, `gh` | The `claude-harness` image from kagent, pinned by digest, in `claude.yaml` |
| `provider create --type claude-code` | `Secret` `kagent-anthropic` and `modelconfig-anthropic.yaml` |
| `provider create --type github` and the push policy | `github-push.yaml`: a GitHub `RemoteMCPServer` with the token injected by the gateway, and `requireApproval: true` |
| `sandbox create ... -- claude` | `claude.yaml` (`Harness`, `AgentTemplate`, `Agent`) and a session |
| `openshell logs` | `kubectl logs -n ate-system deploy/atenet-egress -c agentgateway` |

## How it works

```mermaid
flowchart LR
    kagent["kagent"] -->|"A2A"| harness["kagent-claude<br/>(in the claude-harness image)"]
    harness -->|"stream-JSON"| claude["claude -p"]
    claude -.->|"session and files"| data[("/data<br/>durable across suspend")]
```

- kagent compiles the `AgentTemplate` into Claude Code configuration and runs each turn in a Substrate actor. You supply no code.
- The Anthropic key and the GitHub token never enter the actor. The actor holds a placeholder (`kagent-credential-injected`), and the egress gateway swaps in the real value from a Kubernetes Secret on requests to `api.anthropic.com` and `api.githubcopilot.com`.
- Egress is default-deny. The allow-list comes from the model endpoint and MCP servers named in the template, so `git clone` from github.com fails, by design. On 1.0.x the host does not resolve (`Could not resolve host: github.com`). Earlier releases returned a 403 from the gateway.
- With `requireApproval: true`, Claude pauses before each GitHub tool call. While it waits, the actor is suspended and holds no worker.

## Layout

| Path | What it is |
| :--- | :--- |
| `modelconfig-anthropic.yaml` | `ModelConfig` for Anthropic |
| `claude.yaml` | `Harness`, `AgentTemplate`, and `Agent` for Claude Code |
| `github-push.yaml` | GitHub `RemoteMCPServer`, and the template updated with it and an approval gate |
| `scripts/` | Automated versions of the manual steps below (`smoke-test.sh`, `push-test.sh`, `approve.sh`). The maintainer uses them to test the example. You do not need them |
| `TROUBLESHOOTING.md` | Fixes for the errors you are most likely to hit |

## Prerequisites

- A Kubernetes 1.37 or later cluster with about 4 GB of memory free (for a local one: `kind create cluster --name kagent --image kindest/node:v1.37.0`), plus `kubectl`, `helm`, and `jq`.
- An [Anthropic API key](https://console.anthropic.com/).
- For the GitHub part: a throwaway repository, a fine-grained personal access token with read and write access to only that repository, and `gh` to check the result.

## Install kagent and Agent Substrate

The `kagent` CLI installs everything: the CRDs, Substrate, the identity material, a development PostgreSQL, kagent, and the `kagent-default` worker pool.

```bash
curl https://raw.githubusercontent.com/kagent-dev/kagent/refs/heads/main/scripts/get-kagent | bash -s -- --version v1.0.1

export OPENAI_API_KEY=unused   # the installer requires a default provider key; this example uses Anthropic
kagent install --namespace kagent
kubectl rollout status deployment/kagent-controller -n kagent --timeout=300s
kubectl get workerpools -n kagent    # expect kagent-default
```

Then install the Substrate CLI plugin. Substrate `v1.0.0` is the version that kagent 1.0.1 installs:

```bash
curl -fsSL -o kubectl-ate \
  "https://github.com/kagent-dev/substrate/releases/download/v1.0.0/kubectl-ate-$(uname -s | tr '[:upper:]' '[:lower:]')-$(uname -m | sed 's/x86_64/amd64/; s/aarch64/arm64/')"
chmod +x kubectl-ate && sudo mv kubectl-ate /usr/local/bin/
```

The [installation guide](https://kagent.dev/docs/kagent/1.x/setup/installation/) is the source of truth.

## Quickstart

```bash
# 1. Secret and model. If you installed kagent with
#    providers.default=anthropic, the Secret already exists and you can skip it.
export ANTHROPIC_API_KEY=<your Anthropic key>
kubectl create secret generic kagent-anthropic -n kagent \
  --from-literal ANTHROPIC_API_KEY="$ANTHROPIC_API_KEY"
kubectl apply -f modelconfig-anthropic.yaml

# 2. The agent
kubectl apply -f claude.yaml
kagent agent get claude        # wait for READY = True; the first time takes a minute or two
```

## Try it

The steps below are the whole test. Run them in one terminal, and keep the port-forward open in another (or add `&` to it).

1. Open a path from your machine to the kagent controller, and start a session:

   ```bash
   kubectl port-forward -n kagent svc/kagent-controller 8083:8083 &
   export SESSION_ID=$(kagent agent session create --agent claude -o json | jq -r '.session.id')
   echo $SESSION_ID
   ```

2. Turn 1: ask Claude to write a file. The first turn starts the actor from its golden snapshot, so allow a few seconds.

   ```bash
   kagent agent invoke --session $SESSION_ID \
     --task "Create hello.txt in your working directory containing the word substrate. Reply in one short sentence."
   ```

3. Watch the actor suspend. A few seconds after the turn settles, its state is `ACTOR_STATE_SUSPENDED` and it holds no worker. The `kubectl ate` plugin prints a warning about the shared identity on every call. It is harmless.

   ```bash
   kubectl ate get actors --atespace kagent
   ```

4. Turn 2: resume it with a question that only works if Claude Code's session came back, and the file is still on the durable volume.

   ```bash
   kagent agent invoke --session $SESSION_ID \
     --task "Which file did I ask you to create? Run cat on it and tell me what it contains, in one sentence."
   ```

5. Turn 3: egress is default-deny, so `github.com` is not reachable.

   ```bash
   kagent agent invoke --session $SESSION_ID \
     --task "Run: git ls-remote https://github.com/kagent-dev/kagent.git HEAD. Quote the error line if it fails."
   ```

6. Delete the session when you are done:

   ```bash
   kagent agent session delete $SESSION_ID
   ```

A passing run looks like this. Check turn 2 for the word from your file, and turn 3 for the failure:

```text
$ kagent agent invoke ... (turn 1)
I created `/data/workspace/hello.txt` containing the word substrate.
$ kubectl ate get actors --atespace kagent
ATESPACE   NAME                                           TEMPLATE                     STATE                   WORKER POD   ...
kagent     session-01a1f4c9-caa3-773f-9107-2c98f425ee52   kagent/claude-97926082a5e4   ACTOR_STATE_SUSPENDED   <none>       ...
$ kagent agent invoke ... (turn 2)
You asked for `hello.txt`, and `cat` shows it contains just the word "substrate".
$ kagent agent invoke ... (turn 3)
The command failed with this error line:

`fatal: unable to access 'https://github.com/kagent-dev/kagent.git/': Could not resolve host: github.com`
```

## GitHub push with approval

Use a repository you can throw away, and a fine-grained token limited to it. The steps repeat the "diagnose a denial and iterate" loop from the OpenShell tutorial: you reject the first file write with a reason, Claude tries again, and you approve the retry.

1. Store the token, add the GitHub MCP server, and check that it lists its tools:

   ```bash
   export GITHUB_TOKEN=<your fine-grained token>
   kubectl create secret generic github-mcp-auth -n kagent \
     --from-literal Authorization="Bearer $GITHUB_TOKEN"
   kubectl apply -f github-push.yaml
   kubectl get remotemcpserver github-mcp -n kagent -o jsonpath='{.status.discoveredTools[*].name}'
   # create_branch create_or_update_file get_file_contents push_files
   ```

   Wait for the agent to be `READY` again (`kagent agent get claude`). The template changed, and the actor needs a new snapshot.

2. Start a session and give Claude the task. The CLI stops at the first approval gate and prints `Claude requires approval before calling ...`. That is not an error: the task is paused and waits for you.

   ```bash
   export SESSION_ID=$(kagent agent session create --agent claude -o json | jq -r '.session.id')
   kagent agent invoke --session $SESSION_ID \
     --task "In <owner>/<repo>, create a branch called claude-hello, then add hello_world.py (a one-line Python hello world) to it using the GitHub tools. Do not ask me for a token."
   ```

3. Look at what is pending. Approvals travel over the same A2A endpoint that the CLI uses, as JSON-RPC. This finds the waiting task and prints the tool calls with their arguments, so you can see the repository, branch, and file before you decide. The kagent UI shows the same requests with Approve and Reject buttons.

   ```bash
   export A2A=http://localhost:8083/agents/kagent/claude
   export HITL=https://kagent.dev/extensions/hitl/v1
   export TASK=$(curl -fsS -X POST $A2A \
     -H "X-User-Id: admin@kagent.dev" -H "A2A-Extensions: $HITL" -H "A2A-Version: 1.0" \
     -H 'Content-Type: application/json' \
     -d "{\"jsonrpc\":\"2.0\",\"id\":\"list\",\"method\":\"ListTasks\",\"params\":{\"contextId\":\"$SESSION_ID\"}}" \
     | jq -c '[.result.tasks[] | select(.status.state == "TASK_STATE_INPUT_REQUIRED")][0]')
   jq --arg u $HITL '.status.message.metadata[$u].tools[] | {name, args}' <<<"$TASK"
   ```

   If `$TASK` is `null`, nothing is waiting: the task finished, or it is still working. Run the command again in a few seconds.

4. Reject the first file write, with a reason that tells Claude what to change. The decision is a message back to the paused task:

   ```bash
   export TASK_ID=$(jq -r .id <<<"$TASK")
   export DECISION=$(jq -c --arg u $HITL \
     '[.status.message.metadata[$u].tools[] | {id, approved: false, rejection_reason: "Name the file hello.py, not hello_world.py"}]' <<<"$TASK")
   curl -fsS -X POST $A2A \
     -H "X-User-Id: admin@kagent.dev" -H "A2A-Extensions: $HITL" -H "A2A-Version: 1.0" \
     -H 'Content-Type: application/json' \
     -d "$(jq -n --arg t $TASK_ID --arg c $SESSION_ID --arg u $HITL --argjson a "$DECISION" '
       {jsonrpc:"2.0",id:"decide",method:"SendMessage",params:{message:{
         messageId:("decision-" + $t + "-" + (now|tostring)), role:"ROLE_USER", taskId:$t, contextId:$c,
         parts:[{text:"decision"}], extensions:[$u],
         metadata:{($u):{type:"tool_approval_response",approvals:$a}}}}}')" | jq '.error'
   ```

   `null` means the server accepted it. Claude now reads your reason and tries again, which can raise a new approval request (the same tool, or another one such as a different way to reach the file). Repeat step 3 until it shows the call you want.

5. Approve it. This is the same message with `approved: true` and no reason:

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

   Every approval request pauses the task, so a branch, a file write, and a read each ask. Run step 3 and this step again until the task state is `TASK_STATE_COMPLETED`:

   ```bash
   curl -fsS -X POST $A2A -H "X-User-Id: admin@kagent.dev" -H "A2A-Extensions: $HITL" -H "A2A-Version: 1.0" \
     -H 'Content-Type: application/json' \
     -d "{\"jsonrpc\":\"2.0\",\"id\":\"list\",\"method\":\"ListTasks\",\"params\":{\"contextId\":\"$SESSION_ID\"}}" \
     | jq -r '.result.tasks[] | .status.state'
   ```

   The reply to an approved task arrives on the task's live stream, which the kagent UI shows. From a terminal, ask in the same session: `kagent agent invoke --session $SESSION_ID --task "What did you do? One sentence."`.

6. Check the result. The file is on the branch:

   ```bash
   gh api repos/<owner>/<repo>/contents/hello.py?ref=claude-hello --jq .path
   ```

The repository boundary is your token's scope. The gateway scopes the credential by host and header, not by URL path, and the approval request shows you the repository, branch, and file before you decide.

## Configuration

| Setting | Where | Notes |
| :--- | :--- | :--- |
| Model | `model:` in `modelconfig-anthropic.yaml` | Any Claude model your key can use. Keep `anthropic: {}` empty: the Claude runtime accepts no Anthropic options beyond `baseUrl` and rejects `promptCaching`. |
| `CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1` | `claude.yaml` `Harness` env | Turns off Claude Code's nonessential calls (telemetry, error reporting, and others). Without it, default-deny egress blocks a call to Datadog's log intake with a 403, which is harmless but noisy in the gateway logs. |
| `X-MCP-Tools` | `github-push.yaml` header | GitHub filters the tool list on the server side. The Claude runtime binds a whole MCP server, so this is how you narrow it. |
| `requireApproval` | `github-push.yaml` template | Applies to every tool on the server, reads included. |

## Clean up

```bash
kubectl delete -f github-push.yaml -f claude.yaml -f modelconfig-anthropic.yaml --ignore-not-found
kubectl delete secret github-mcp-auth -n kagent --ignore-not-found
kubectl delete secret kagent-anthropic -n kagent   # only if you created it yourself, not the Helm chart
```

`github-push.yaml` and `claude.yaml` both define `claude-template`, so deleting either removes it. Delete any sessions you created with `kagent agent session delete <id>`, because an open session keeps its snapshot in object storage until you delete it, or until it has had no task activity for seven days (the default idle expiry).

## Tested with

Run on 2026-11-19 on a fresh local `kind` cluster (Kubernetes 1.37.0, arm64, Docker with 11.6 GB), installed with `kagent install` in a single pass of about a minute.

| Component | Version |
| :--- | :--- |
| kagent (CLI, charts, controller) | 1.0.1 |
| Substrate (installed by `kagent install`) | 1.0.0 |
| `kubectl-ate` plugin | v1.0.0 |
| Claude harness image | `ghcr.io/kagent-dev/kagent/claude-harness:1.0.1` (`sha256:111d28bc...`, multi-arch) |
| Claude Code (in the image) | 2.1.285 in the rc2 image, not re-checked in the 1.0.1 image |
| Model | `claude-sonnet-5-5` |

What was run:
- `kagent install` installed the CRDs, Substrate with its identity material and `egress-mitm-ca-pool`, the podcert controller, PostgreSQL, kagent, and the `kagent-default` worker pool. It also created the `kagent-default`, `codex-default`, and `claude-default` Harnesses, which this example does not use.
- `claude.yaml` applied with the 1.0.1 harness digest, and the agent reached `READY` with no change to the manifest.
- The steps in [Try it](#try-it) passed: a file written in turn 1, a suspend (`ACTOR_STATE_SUSPENDED`, no worker), a resume that recalled the file and read it back, and `Could not resolve host: github.com` in turn 3.
- The model calls worked while the actor held only the `kagent-credential-injected` placeholder, so credential injection works.
- The approval mechanics passed. The GitHub server needs a token, so the run bound the built-in `kagent-tools` MCP server with `requireApproval: true` instead, which uses the same gate. The CLI stopped with `Claude requires approval before calling ...`, the pending call showed in the `ListTasks` output, a rejection with a reason reached Claude (it retried with another tool and asked again), and an approval with the `curl` steps ran the command and completed the task.
- `github-push.yaml` passes a server-side dry run against the 1.0.1 CRDs.

Not run:
- The GitHub push itself (`github-push.yaml` against a real repository): there was no GitHub token. The steps in [GitHub push with approval](#github-push-with-approval) are the `push-test.sh` flow written out by hand. The approval commands in them were run against another MCP server (see above), and the GitHub tool calls last ran on alpha7 (2026-10-07).
- Memory: an earlier run with 2.6 GB of Docker memory left the controller `Pending`. Plan for about 4 GB or more.
- A wait of hours on a pending approval, approving from the kagent UI, and a fine-grained GitHub token.

Check the [kagent 1.x docs](https://kagent.dev/docs/kagent/1.x/) for current versions.

## Troubleshooting

See [TROUBLESHOOTING.md](TROUBLESHOOTING.md).

## Notes

- The actor runs as root (uid 0) inside its gVisor sandbox. Claude Code runs with `--dangerously-skip-permissions` and `IS_SANDBOX=1`, set by the harness: the boundary is the actor and the egress policy, not Claude's own permission prompts.
- The image is Alpine with Claude Code, `git`, `ripgrep`, and `bash`. There is no `gh`, Python, or Node. Building on top of it for a custom toolchain was not tried.
- The Claude runtime does not support picking individual tools from an MCP server, and it does not yet let you set Claude Code's permission mode in the Harness.

## License

Licensed under the [Apache License, Version 2.0](../LICENSE).
