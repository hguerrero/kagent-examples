# kagent examples

Worked examples for [kagent](https://kagent.dev) 1.x and Agent Substrate. Each example is self-contained, was run end to end on a real cluster, and comes with the manifests, scripts, and commands to run it.

## Examples

| Example | What it shows | Tested with |
| :--- | :--- | :--- |
| [`claude-code-from-openshell`](claude-code-from-openshell/) | Migrate Claude Code from the NVIDIA OpenShell GitHub push tutorial to Agent Substrate with kagent's built-in Claude runtime (no adapter), gateway credential injection, a GitHub MCP server with approval gates, and suspend and resume | kagent 1.0.1, Substrate 1.0.0 |
| [`pi-agent`](pi-agent/) | Run the Pi coding agent on Agent Substrate through kagent's bring-your-own runtime, with an A2A adapter, OpenRouter credential injection, and suspend and resume that keeps the conversation | kagent 1.0.1, Substrate 1.0.0 |
| [`openclaw-agent`](openclaw-agent/) | Run OpenClaw on Agent Substrate through kagent's bring-your-own runtime, with an A2A-to-ACP adapter, exec approvals that pause the actor, and an agentgateway that limits the harness to four read-only Kubernetes tools. The kagent 1.x version of the 0.10.1 `AgentHarness` setup | kagent 1.0.1, Substrate 1.0.0 |
| [`quarkus-agent`](quarkus-agent/) | Write an agent in Java with Quarkus and LangChain4j, run it locally, then run it in an Agent Substrate sandbox through kagent's bring-your-own runtime. The agent speaks the kagent contract itself (A2A over gRPC, the TaskStore, and the bootstrap bundle), with no adapter | kagent 1.1.0, Substrate 1.1.0 |
| [`quarkus-mcp-sandbox-agent`](quarkus-mcp-sandbox-agent/) | A Java agent with Quarkus and LangChain4j that runs the code it writes in kagent sandboxes, one per chat session, and manages them through kagent's MCP server: create, run, suspend on idle, resume, delete. It runs on your laptop and needs only a route to the controller. The kagent version of a Substrate `ate-api` agent | kagent 1.1.0, Substrate 1.1.0 |
| [`agentgateway-trusted-proxy`](agentgateway-trusted-proxy/) | Run kagent with real user identity: OIDC sign-in through Dex, the bundled oauth2-proxy, the controller in `trusted-proxy` mode, a gateway for TLS and routing, and the NetworkPolicies the chart does not ship. Records what works and what does not, including the missing authorization. Needs only a running kagent 1.x | kagent 1.0.1, oauth2-proxy 7.15.5, Dex v2.46.0, agentgateway v1.6.0 |

> **Status on kagent 1.0.1.** `quarkus-agent` and `quarkus-mcp-sandbox-agent` need kagent 1.1.0, as their READMEs say. The other examples were run end to end on kagent 1.0.1, which installs Substrate 1.0.0 (2026-11-19, `kind`, arm64). Their READMEs list what ran and what did not. `pi-agent` and `openclaw-agent` run your own adapter image, so you build and push one first, and each README has the commands. The adapters in this repo are ported to 1.0.1: images built for rc2 or earlier do not start on 1.0.1, because kagent now delivers the agent configuration through a bootstrap descriptor. The manifests carry the maintainer's `hguerrero0/pi-agent:1.0.1` and `hguerrero0/openclaw-agent:1.0.1` digests, built from this repo, as an example of the reference format. Replace them with the digest of your own image.

Every example is a sequence of commands you can run by hand. Some examples also carry a `scripts/` directory with automated versions of the same steps, which the maintainer uses to test them, and you do not need them. `quarkus-agent` has none: every step is in its README.

## Prerequisites

The examples that run agents on Agent Substrate (`claude-code-from-openshell`, `pi-agent`, `openclaw-agent`, `quarkus-agent`) need the same base setup. `agentgateway-trusted-proxy` needs only a running kagent 1.x and lists its own prerequisites. `quarkus-mcp-sandbox-agent` runs on your machine and uses kagent's sandboxes, not an agent in the cluster. It needs kagent 1.1.0 with sandboxes turned on, and its README shows how.

The Substrate examples need:

- A Kubernetes cluster, 1.37 or later, that serves the `PodCertificateRequest` and `ClusterTrustBundle` APIs (a default `kind` node on v1.37 does), running Agent Substrate and kagent 1.x, with a worker pool named `kagent-default`.
- On your machine: `kubectl`, `helm`, the `kagent` CLI, the `kubectl-ate` plugin, and `jq`. Docker and a registry you can push to are needed for the examples that run an image of their own (`pi-agent`, `openclaw-agent`, and `quarkus-agent`). `quarkus-agent` needs kagent 1.1.0 instead of 1.0.1.

An example's own README lists anything it needs beyond this, such as API keys.

### Install Agent Substrate and kagent

The [kagent installation guide](https://kagent.dev/docs/kagent/1.x/setup/installation/) is the source of truth. The `kagent` CLI installs the CRDs, Substrate with its identity material and the egress gateway CA, a development PostgreSQL, kagent, and the `kagent-default` worker pool:

```bash
curl https://raw.githubusercontent.com/kagent-dev/kagent/refs/heads/main/scripts/get-kagent | bash -s -- --version v1.0.1

export OPENAI_API_KEY=unused   # the installer requires a default provider key; each example creates its own Secret and ModelConfig
kagent install --namespace kagent
kubectl rollout status deployment/kagent-controller -n kagent --timeout=300s
kubectl get workerpools -n kagent    # expect kagent-default
```

Wait for the node to be `Ready` before you run `kagent install`. Each Helm step waits five minutes, and a pod stuck on the control-plane taint can use that up.

Then install the Substrate CLI plugin. Substrate `v1.0.0` is the version that kagent 1.0.1 installs:

```bash
curl -fsSL -o kubectl-ate \
  "https://github.com/kagent-dev/substrate/releases/download/v1.0.0/kubectl-ate-$(uname -s | tr '[:upper:]' '[:lower:]')-$(uname -m | sed 's/x86_64/amd64/; s/aarch64/arm64/')"
chmod +x kubectl-ate && sudo mv kubectl-ate /usr/local/bin/
```

`kagent install` takes no Helm flags. To change a chart value later, such as the pool size, put it in a values file and point a CLI config at it. Use this instead of `kubectl scale`, which a later install would fight with a field conflict. Run it with the same provider key as before, because each run sets its own values and keeps none from the last one:

```bash
cat > kagent-values.yaml <<EOF
substrateWorkerPool:
  replicas: 3
EOF
cat > kagent-config.yaml <<EOF
install:
  kagent:
    valuesFiles: [kagent-values.yaml]
EOF
export OPENAI_API_KEY=<the provider key you installed kagent with>
kagent --config kagent-config.yaml install --namespace kagent
```

On 2026-11-19 `kagent install` v1.0.1 worked in one pass on a fresh `kind` cluster, and every example was tested on a cluster installed this way. The `kubectl ate` plugin prints `no --token-file given; acting as the shared identity` on every call. It is a warning, and the commands work. Plan for about 4 GB of memory for the cluster: with 2.6 GB the controller stayed `Pending`. See the example READMEs for what each one ran.

## How the examples are organized

- Each example lives in its own folder with its own `README.md`, and you can run it without the rest of the repo.
- Each README lists the versions it uses in a table. Versions are pinned per example and not for the whole repo. Check the [kagent 1.x docs](https://kagent.dev/docs/kagent/1.x/) for current ones.
- Container images are referenced by digest, because Substrate pins images that way. For the examples with an adapter, you build and push your own image and put its digest in the manifest. The digests already in the manifests are the maintainer's test images, kept as an example of the format.
- A `TROUBLESHOOTING.md` next to an example's README covers the errors most likely to hit.

## License

Licensed under the [Apache License, Version 2.0](LICENSE).
