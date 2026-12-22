# Troubleshooting

Problems that came up while building this example, with the symptom you see first. Each one has a cause and a fix.

## A turn fails with `Tenant contains invalid characters`

**Cause.** kagent's gateway sends the agent's `namespace/name`, for example `kagent/quarkus`, as the A2A `tenant` on every request. The A2A Java SDK treats it as a multi-tenancy key, and the slash is not allowed in one.

**Fix.** `TenantInterceptor` clears the field on every incoming request. If you replaced it or moved the gRPC server, put it back. `TenantInterceptorTest` shows the behaviour.

## A turn fails with `PKIX path building failed` or `SSLHandshakeException`

**Cause.** An actor reaches the internet through the egress gateway, which re-signs HTTPS with its own certificate authority. kagent mounts that CA at `/run/kagent/egress/trust-bundle.pem` and sets `SSL_CERT_FILE` and similar variables. Go, Python, and Node read those variables. The JVM does not. The Quarkus `quarkus.tls.*` settings do not reach the Anthropic client either.

**Fix.** `EgressTrust` builds a truststore from the PEM file at start-up and sets the `javax.net.ssl.trustStore*` system properties. It runs only when `agent.egress-ca` is set, which the `%actor` profile does. Check that `QUARKUS_PROFILE=actor` is in the `Harness` `env`, and that the log has `EgressTrust ... trusting 1 certificate(s)`.

## The agent is `READY`, and the first message fails with `Connect: tunnel failed`

**Cause.** The A2A server is not on port 80. kagent shows `READY` as soon as `/readyz` on port 8081 answers, and it does not check the A2A port until the first message.

**Fix.** Run the actor profile: `QUARKUS_PROFILE=actor` moves the HTTP port to 80. The same message appears when the image serves JSON-RPC only. kagent talks gRPC to the agent.

## The agent never becomes `READY`, or the log says `GoldenActorCrashed`

**Cause.** The golden snapshot is taken after `/readyz` answers 200, and the actor was not ready in time (the limit is 30 seconds), or the process exited.

**Fix.** Look at what the process printed, and check that the `Harness` `command` starts the app and that `/readyz` is on port 8081. Run the image by hand to catch start-up errors: `docker run --rm <image> java -jar /app/quarkus-run.jar`. Outside an actor the agent starts without a bundle, and it fails on a missing `ANTHROPIC_API_KEY` only when you send it a message. This crash was not seen during testing, so treat the next hint as a guess: a JVM heap that is too large for the actor's memory limit gets the process killed, so keep `-XX:MaxRAMPercentage=60` or lower.

## The image does not pull, or the Harness is not accepted

**Cause.** Substrate pins images by digest, and a tag is refused. A local Docker image is not on the cluster. On `kind`, a `localhost:5001/...` name means a different thing inside the node.

**Fix.** Push to a registry the cluster can reach, and use the `name@sha256:...` form from `docker inspect --format='{{index .RepoDigests 0}}' <tag>`. For the throwaway `kind` registry in the README, check that the `atelet` DaemonSet has `--localhost-registry-replacement=kind-registry:5000`, and that `kind-registry` is on the `kind` Docker network. `kagent install` resets that patch.

## A conversation in the kagent UI stays on `Sent`

**Cause.** The UI sends every message as a streaming request (`SendStreamingMessage`). The A2A Java SDK refuses it with `Streaming is not supported by the agent` when the agent card has `streaming` set to false. The controller log then shows `SendStreamingMessage ... FailedPrecondition` again and again, about every two seconds, while the UI waits. The `kagent agent invoke` command still works, so the agent looks healthy.

**Fix.** `AgentCardProducer` declares `streaming(true)`. Keep it. Check the controller with `kubectl logs -n kagent deploy/kagent-controller --tail=30 | grep FailedPrecondition`.

## The agent forgets the conversation

**Cause 1.** The AI service is request scoped. Quarkus LangChain4j creates a new request scoped service for each call, and its memory goes with it. A2A calls arrive on different threads over time.

**Fix 1.** `Assistant` is `@ApplicationScoped`. Keep that annotation.

**Cause 2.** The `contextId` changes between messages. Locally, send the same `contextId` each time. In kagent it is the session id.

**Cause 3.** The state is not on `/data`. Only `/data` survives a suspend. `agent.data-dir` must be `/data` in the actor.

## My change to the system prompt has no effect

Three causes, most likely first:

- You applied `manifests/agent.yaml` again. That puts the `AgentTemplate` back to the prompt in the file. Edit the template with `kubectl patch`, or change the file.
- The session started before the change. A session keeps the revision it started with. Wait until `kubectl get agent quarkus -n kagent -o jsonpath='{.status.latestSuccessfulRevision}'` changes, then start a new session. The line "golden snapshot is ready" in the status can be left over from the previous revision.
- The agent reads the prompt from `agent.instruction` in the bundle. If you changed the bundle code, check the path. `AgentConfig` logs the whole bundle at DEBUG level (`bundle config: ...`).

## The agent cannot reach a site that you expect to work

An actor has no network access by default, apart from the model provider and the kagent controller. The fetch fails with `java.net.ConnectException`, and the egress gateway logs a `proxy error` warning. Add an `EgressPolicy` and select it from the `Agent`, as shown in the README. Start a new session after the change. A standalone sandbox has no outbound access at all.

## `kubectl ate logs` fails

- **`is not currently running on any worker pod`.** The actor is suspended. Send a message and run the command while the turn is in progress. The stream ends when the actor is checkpointed.
- **`unknown command` for `logs actors`.** The command is `kubectl ate logs actor session-<id> -a kagent`, in the singular. It is `-a` for the atespace. The plugin prints `Warning: no given;` about the shared identity, which you can ignore.
- **The plugin is older than the cluster.** Version 1.0.0 of the plugin worked against Substrate 1.1.0 for the calls in this README. Use the plugin that matches your Substrate release when you can.

## A turn works, but the actor stays `ACTOR_STATE_RUNNING`

The controller suspends an actor after the task is settled. Look for `settled task ... at version ...` in the actor log (see `KagentTaskStore`). If the log shows the saves but no `settled` line, the final state was not one of completed, failed, cancelled, rejected, or input-required, so nothing settled it. `AssistantExecutor` must end every turn with `complete()` or `fail(...)`, and nothing may be emitted after that call.
