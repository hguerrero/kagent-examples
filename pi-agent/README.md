# Pi coding agent on kagent and Agent Substrate

Run the [Pi coding agent](https://github.com/earendil-works/pi) on [kagent](https://kagent.dev) 1.x and Agent Substrate, with [OpenRouter](https://openrouter.ai) as the model provider. Idle agents suspend to a snapshot and free their worker, then resume on the next message with the conversation intact.

This example is a migration of NVIDIA OpenShell's [Run Pi with OpenRouter](https://docs.nvidia.com/openshell/latest/tutorials/run-pi-with-openrouter) tutorial: the same Pi image, now behind a small adapter, with kagent resources in place of sandbox flags. It is part of [kagent-examples](../README.md). For Claude Code, which kagent supports out of the box and needs no adapter, see [`claude-code-from-openshell`](../claude-code-from-openshell/).

> **Build your own image.** `pi.yaml` and `sandboxtemplate.yaml` point at `hguerrero0/pi-agent:1.0.1`, pinned by digest. That is the maintainer's image, built from this repo for kagent 1.0.1 (amd64 and arm64). It is there as an example of the reference format and for the maintainer's own tests that check these instructions, and it can change or disappear without notice. Build the image from this repo, push it to a registry you control, and put its digest in the manifest before you apply it. See [Build and push your image](#build-and-push-your-image).

> **Status on kagent 1.0.1.** The adapter in this repo is ported to 1.0.1 and ran end to end on it (see [Tested with](#tested-with)). Images built for alpha7 and rc2 stop at start-up on 1.0.1, so rebuild any image you built earlier.

## What maps to what

| OpenShell tutorial | This example |
| :--- | :--- |
| `Dockerfile.pi` and `docker build` | The same Dockerfile plus the adapter, pushed to a registry and referenced **by digest** |
| Provider profile and credential for `openrouter.ai` | A `Secret` and a `ModelConfig`; the gateway allows the destination and injects the credential |
| `openshell sandbox create --from ... -- pi` | `Harness`, `AgentTemplate`, and `Agent` (`pi.yaml`), and a session per conversation |
| `openshell policy get` and `openshell logs` | Egress policy derived from the template, and the egress gateway logs |
| `--upload .:/workspace` | `kagent sandbox upload` for scratch sandboxes |
| A sandbox that lives until you delete it | Actors that suspend when idle and resume on the next request |
| Pi runs in a terminal (TTY) | `pi-a2a-adapter` speaks A2A to kagent and drives `pi --mode rpc` (the new work) |

## How it works

Pi is a terminal app, and kagent talks to agents over A2A. A small Go adapter sits in front of Pi and translates between the two.

```mermaid
flowchart LR
    kagent["kagent"] -->|"A2A over gRPC, port 80"| adapter["pi-a2a-adapter"]
    adapter -->|"JSON lines on stdin/stdout"| pi["pi --mode rpc"]
    adapter -.->|"writes Pi's session file path"| pointer[("/data/adapter/<br/>pi-session")]
```

- The adapter serves A2A on port 80 and `/readyz` on 8081 (kagent's Go ADK provides both), starts `pi --mode rpc`, and streams Pi's reply back as it arrives.
- An actor is cold-booted after every suspend, so the Pi process is new each time. The adapter keeps the conversation by recording Pi's session file on the durable `/data` volume and switching Pi back to it on the next start.
- The model call goes through Substrate's egress gateway. Pi sends a placeholder key, and the gateway swaps in the real one from a Kubernetes Secret, so the key never enters the actor.

## Layout

| Path | What it is |
| :--- | :--- |
| `adapter/` | The A2A-to-Pi adapter (`main.go`, `go.mod`, `go.sum`) |
| `Dockerfile.pi` | Builds the adapter, then Pi on `node:24-bookworm-slim` |
| `modelconfig-openrouter.yaml` | `ModelConfig` for OpenRouter (OpenAI-compatible) |
| `pi.yaml` | `Harness`, `AgentTemplate`, and `Agent` for Pi |
| `scripts/smoke-test.sh` | An automated version of the steps in [Try it](#try-it). The maintainer uses it to test the example. You do not need it |
| `sandboxtemplate.yaml` | Optional scratch `SandboxTemplate` that reuses the Pi image |
| `TROUBLESHOOTING.md` | Fixes for the errors you are most likely to hit |

## Prerequisites

- The base setup from the [repo README](../README.md#prerequisites): a cluster with Agent Substrate and kagent 1.x installed, plus `kubectl`, the `kagent` CLI, `kubectl-ate`, and `jq`.
- Docker and a registry you can push to. You build and push the adapter image yourself: see [Build and push your image](#build-and-push-your-image).
- An [OpenRouter API key](https://openrouter.ai/keys). The default model is a free one, so no credits are needed.

## Build and push your image

You need Docker and a registry you can push to, such as Docker Hub or GHCR. The build, the push, and the digest below are required steps. The manifests carry the maintainer's `hguerrero0/pi-agent` digest only as an example of the format. Replace it with yours.

```bash
docker build -t <registry>/pi-agent:0.1 -f Dockerfile.pi .
docker push <registry>/pi-agent:0.1
docker inspect --format='{{index .RepoDigests 0}}' <registry>/pi-agent:0.1
```

Put the printed `<registry>/pi-agent@sha256:...` reference in the `workload.image` field of `pi.yaml` and `sandboxtemplate.yaml`. Substrate pins images by digest, so a tag or a local image will not work. The build needs network access to fetch the Go modules, and you can pin Pi with `--build-arg PI_VERSION=<version>` (it defaults to `latest`).

Check the image before you push:

```bash
docker run --rm --entrypoint pi <registry>/pi-agent:0.1 --version
docker run --rm --entrypoint ls <registry>/pi-agent:0.1 -l /usr/local/bin/pi-a2a-adapter
```

The adapter refuses to start outside kagent because it needs the agent card that kagent supplies. That is expected.

## Quickstart

```bash
# 1. Secret and model
export OPENROUTER_API_KEY=<your OpenRouter key>
kubectl create secret generic kagent-openrouter -n kagent \
  --from-literal PROVIDER_API_KEY="$OPENROUTER_API_KEY"
kubectl apply -f modelconfig-openrouter.yaml

# 2. The agent
kubectl apply -f pi.yaml
kagent agent get pi            # wait for READY = True; the first time takes a minute or so
```

## Try it

The steps below are the whole test.

1. Open a path from your machine to the kagent controller, and start a session:

   ```bash
   kubectl port-forward -n kagent svc/kagent-controller 8083:8083 &
   export SESSION_ID=$(kagent agent session create --agent pi -o json | jq -r '.session.id')
   echo $SESSION_ID
   ```

2. Turn 1: ask Pi to write a file. The first turn starts the actor from its golden snapshot, so allow a few seconds.

   ```bash
   kagent agent invoke --session $SESSION_ID \
     --task "Create hello.txt containing the word substrate. Reply in one short sentence."
   ```

3. Watch the actor suspend. A few seconds after the turn settles, its state is `ACTOR_STATE_SUSPENDED` and it holds no worker. The `kubectl ate` plugin prints a warning about the shared identity on every call. It is harmless.

   ```bash
   kubectl ate get actors --atespace kagent
   ```

4. Turn 2: resume it with a question that only works if the adapter restored Pi's conversation.

   ```bash
   kagent agent invoke --session $SESSION_ID \
     --task "Which file did I ask you to create, and what word does it contain? One sentence."
   ```

5. Delete the session when you are done:

   ```bash
   kagent agent session delete $SESSION_ID
   ```

A passing run looks like this. Turn 2 names the file and the word, which only works if the conversation came back after the suspend:

```text
$ kagent agent invoke ... (turn 1)
I created `/data/workspace/hello.txt` containing the word "substrate".
$ kubectl ate get actors --atespace kagent
ATESPACE   NAME                                           TEMPLATE        STATE                   WORKER POD   ...
kagent     session-01a1f4d1-93d1-7c9d-bc72-c206ad2c4852   kagent/pi-...   ACTOR_STATE_SUSPENDED   <none>       ...
$ kagent agent invoke ... (turn 2)
You asked me to create `hello.txt`, which contains the word "substrate".
```

If turn 2 does not recall the file, check that the adapter wrote Pi's session file: `/data/adapter/pi-session` on the durable volume.

## Configuration

| Setting | Where | Notes |
| :--- | :--- | :--- |
| Model | `model:` in `modelconfig-openrouter.yaml` and `PI_MODEL` in `pi.yaml` | Keep the two the same. The default is the free model `nvidia/nemotron-3-ultra-550b-a55b:free`. Browse [OpenRouter models](https://openrouter.ai/models) for others, including more free ones (IDs ending in `:free`). |
| `OPENROUTER_API_KEY` | `pi.yaml` env | An inert placeholder (`kagent-credential-injected`). The egress gateway injects the real key from the `kagent-openrouter` Secret. Do not put your key here. |
| `PI_OFFLINE=1` | `pi.yaml` env | Stops Pi calling `pi.dev` for its model catalog at startup. Default-deny egress blocks that call with a 403, which is harmless but noisy in the gateway logs. |
| `PI_PROVIDER` | `pi.yaml` env | The Pi provider name, passed to `--provider`. |

## Scratch sandboxes (optional)

`sandboxtemplate.yaml` defines a disposable standalone sandbox that reuses the Pi image. It is for running commands and moving files, not for agents: the gateway denies all outbound connections from a standalone sandbox.

Enable standalone sandboxes first by setting the guest image, or the template fails with `PreparationFailed`. `kagent install` takes no Helm flags, so the value goes in a values file that a CLI config points to. The image below is the kagent `1.0.1` sandbox guest. Use the same provider key you installed kagent with:

```bash
cat > kagent-values.yaml <<EOF
config:
  sandboxes:
    guestImage: ghcr.io/kagent-dev/kagent/sandbox-guest@sha256:16e84a2285119ce02cc6ba45ea7f68181eb1527335de85477614fb9a6b5ecf03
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
kubectl apply -f sandboxtemplate.yaml
kubectl wait --for=condition=Ready sandboxtemplate/pi-scratch -n kagent --timeout=120s
SANDBOX_ID=$(kagent sandbox create pi-scratch --request-id pi-scratch-1 -o json | jq -r '.id')
kagent sandbox exec $SANDBOX_ID -- node --version
```

Commands start in `/data/workspace`, the durable directory. Move files in and out, and suspend and resume the sandbox:

```bash
echo "# notes from the host" > notes.md
kagent sandbox templates
kagent sandbox upload $SANDBOX_ID ./notes.md /data/workspace/notes.md
kagent sandbox exec $SANDBOX_ID -- sh -c 'wc -c /data/workspace/notes.md > /data/workspace/out.txt'
kagent sandbox download $SANDBOX_ID /data/workspace/out.txt ./out.txt
cat out.txt                      # 22 /data/workspace/notes.md

kagent sandbox suspend $SANDBOX_ID
kagent sandbox resume $SANDBOX_ID
kagent sandbox exec $SANDBOX_ID -- cat /data/workspace/notes.md    # files under /data survive
kagent sandbox delete $SANDBOX_ID
```

`--request-id` makes `create` safe to retry: the same ID and inputs return the same sandbox, a new ID creates a second one, and reusing an ID with different inputs (such as a different `--ttl`) fails with `request_id was used for different input`. A sandbox expires on its own, one hour after creation by default (`--ttl` on `create` changes that), and activity does not extend it. Suspending interrupts whatever is running, so let a command finish first. The [standalone sandboxes docs](https://kagent.dev/docs/kagent/1.x/substrate-runtime/standalone-sandboxes/) list every Helm value and the full command set.

## Clean up

```bash
kubectl delete -f pi.yaml -f modelconfig-openrouter.yaml
kubectl delete secret kagent-openrouter -n kagent
kubectl delete -f sandboxtemplate.yaml --ignore-not-found
```

Delete any sessions you created with `kagent agent session delete <id>`, because each running actor holds a worker.

## Tested with

Run on 2026-11-19 on a local `kind` cluster (Kubernetes 1.37.0, arm64, Docker with 11.6 GB), installed with `kagent install`. The image was built from this repo and pushed to a local registry on the `kind` network, which the Substrate atelet reaches through its `--localhost-registry-replacement` flag. That is a `kind` convenience. On a real cluster, push to a registry that the cluster can reach. The maintainer's published image (`hguerrero0/pi-agent:1.0.1`, `sha256:a81e359f...`) was built from the same source after these runs, and has not been pulled on a cluster.

| Component | Version |
| :--- | :--- |
| kagent (CLI, charts, controller) | 1.0.1 |
| Substrate (installed by `kagent install`) | 1.0.0 |
| kagent Go ADK (adapter dependency) | commit `558e3d761d8ed2b0d23bfef1867a9d1915210121` (`v1.0.1`) |
| Go | 1.27.3 or later (built with 1.27.4) |
| Pi | 1.0.4 (`@earendil-works/pi-coding-agent`, `latest` at build time) |
| Node | 24 (`node:24-bookworm-slim`) |
| Model | `claude-sonnet-5-5` on Anthropic, see below |

What was run:
- The adapter builds and passes `go vet`. The `go mod` commands in the Notes section reproduce `go.sum` exactly, and `go.mod` apart from the `go` directive, which is your local Go version.
- The first run on 1.0.1 used the adapter as it was for rc2. The agent never became ready: `GoldenActorCrashed`, and the actor log said `a valid kagent configuration is required in KAGENT_CONFIG_JSON`. The adapter now loads the bootstrap bundle (see Notes). With that change the agent reached `READY`.
- The steps in [Try it](#try-it) passed: a turn that wrote a file, a suspend (`ACTOR_STATE_SUSPENDED`, no worker), and a resume that recalled the file and the earlier conversation.
- The standalone sandbox flow ran end to end: create, exec, upload, download, suspend, resume, and delete.
- `pi.yaml`, `sandboxtemplate.yaml`, and `modelconfig-openrouter.yaml` pass a server-side dry run against the 1.0.1 CRDs.

Not run:
- OpenRouter. There was no OpenRouter key, so the smoke test ran with Anthropic instead: `PI_PROVIDER=anthropic`, `PI_MODEL=claude-sonnet-5-5`, an `ANTHROPIC_API_KEY` placeholder, and the Anthropic `ModelConfig` from the [`openclaw-agent`](../openclaw-agent/) example. The adapter code is the same for both providers, and only the environment and the `ModelConfig` differ. The OpenRouter path was last run on alpha7.
- The amd64 variant. It is built from the same source and published in the same image, but the cluster was arm64.

The earlier run on kagent 1.0.0-alpha7 and Substrate 0.3.0-alpha3 (2026-10-06 and 2026-10-07) used OpenRouter, ran nine turns across three sessions, and saw no egress denials once `PI_OFFLINE=1` was set. Check the [kagent 1.x docs](https://kagent.dev/docs/kagent/1.x/) for current versions.

## Troubleshooting

See [TROUBLESHOOTING.md](TROUBLESHOOTING.md) for the `input was not accepted` error, agents that forget earlier turns, and egress denials.

## Notes

- The actor runs as root (uid 0) inside its gVisor sandbox, so the `USER node` line in `Dockerfile.pi` does not decide file ownership at run time. The durable `/data` volume is empty and root-owned on first start, and the adapter creates `/data/workspace` and `/data/pi-agent/sessions` itself.
- The first cluster run used an earlier single-arch (arm64) build of the image, from an earlier revision of `Dockerfile.pi` that also created `/data/workspace` in the image. That makes no difference at run time, because the durable volume is mounted over `/data` and hides anything the image put there. The multi-arch image now in `pi.yaml` was then rolled out and passed `scripts/smoke-test.sh` on the same arm64 cluster. Its amd64 variant was only checked by starting `pi --version` under emulation. It has not run on an amd64 cluster.
- To recreate the adapter's module (Go 1.27.3 or later), pin the kagent ADK to the commit behind `v1.0.1`, and repeat the `replace` that kagent uses:

  ```bash
  cd adapter
  go mod init example.com/pi-a2a-adapter
  go get github.com/kagent-dev/kagent/go@558e3d761d8ed2b0d23bfef1867a9d1915210121
  go mod edit -replace go.ate.dev/substrate=github.com/kagent-dev/substrate@v1.0.0
  go mod tidy
  ```

- The adapter uses the same pattern as kagent's own Claude Code harness. Its dependencies are pinned to the `v1.0.1` commit, and `go.mod` repeats the `replace` for the Substrate API types because Go ignores `replace` directives in dependencies. The Substrate module is `go.ate.dev/substrate` since rc2, and it was `github.com/agent-substrate/substrate` in alpha7.
- **What changed in the adapter for 1.0.x.** kagent used to put the compiled configuration and the agent card in the environment (`KAGENT_CONFIG_JSON` and `KAGENT_AGENT_CARD_JSON`). From 1.0.0-rc3 it puts only a small descriptor in `KAGENT_BOOTSTRAP_JSON`. The adapter calls kagent's `bootstrap.FromEnvironment`, which fetches the bundle from the controller on the first start and keeps it in `/data/kagent/bootstrap` for later starts. The bundle carries both documents: the adapter decodes `bundle.ConfigJson` with kagent's own loader (`config.Unmarshal` and `config.ProcessConfig`) and reads the agent card from `bundle.AgentCardJson`. It passes `ControlPlaneURL` and `MaxContentLength` to `app.New`, and takes the log level from the same document. An adapter that still reads the old variables exits at start-up, and the agent stays not ready with `GoldenActorCrashed`. This is the same call that kagent's own Claude harness makes.

## License

Licensed under the [Apache License, Version 2.0](../LICENSE).
