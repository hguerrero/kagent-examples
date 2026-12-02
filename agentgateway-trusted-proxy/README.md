# kagent with sign-in: trusted-proxy mode behind agentgateway

Run [kagent](https://kagent.dev) 1.x with real user identity, the way its own architecture doc describes. People sign in through an OIDC identity provider. [oauth2-proxy](https://oauth2-proxy.github.io/oauth2-proxy/) (bundled in the kagent chart) checks the sign-in and every bearer token. The controller runs in `trusted-proxy` mode and takes the user from the token. agentgateway, through the Gateway API, terminates TLS and publishes the sign-in and the app. NetworkPolicies keep everything else away from the controller.

The kagent docs describe this design in `docs/architecture/oidc-proxy-authentication.md` in the kagent repository, but they stop short of a working setup. This example builds one, with a small identity provider (Dex) so that you can run it anywhere, and lists what it does and does not give you.

## How it works

```mermaid
flowchart LR
    browser["Browser"] -->|"https://kagent.localtest.me"| gw["Gateway<br/>(agentgateway)"]
    client["API client<br/>+ bearer token"] -->|"https://kagent.localtest.me/api"| gw
    browser -.->|"sign in"| dex["Dex<br/>https://dex.kagent.localtest.me"]
    gw --> proxy["oauth2-proxy<br/>:4180"]
    gw --> dex
    proxy -->|"token verified,<br/>forwards the bearer"| ui["kagent-ui<br/>nginx :8080"]
    ui -->|"/api, /a2a, /mcp"| ctrl["kagent-controller<br/>trusted-proxy"]
    np["NetworkPolicy"] -.->|"only the UI, kagent,<br/>and ate-system may call"| ctrl
```

- **There is one public door for kagent.** `kagent.localtest.me` goes to oauth2-proxy and nowhere else. The UI Service and the controller have no route of their own, which is what the kagent doc asks for.
- **oauth2-proxy is the boundary that verifies.** It signs browsers in with a session cookie, and it verifies the signature and expiry of bearer tokens from API clients (`skip-jwt-bearer-tokens`). The controller does not verify anything. The doc says its authenticator "decodes bearer JWT payloads without verifying signatures or expiry".
- **The user comes from the token.** `config.server.auth.userIdClaim: email` makes the controller take the user from the `email` claim. The UI's nginx always removes `X-User-Id` and `X-Agent-Name` from outside requests in this mode, so a caller cannot choose another user.
- **The NetworkPolicies are not optional.** Because the controller trusts what reaches it, anything that can connect to it can claim to be any user. I tested this: a pod in another namespace sent an unsigned token that claimed to be `admin@kagent.dev` straight to the controller, and got the admin's sessions. The chart does not ship these policies.
- **Dex is told apart from the app by name.** The browser reaches Dex at `dex.kagent.localtest.me`, and oauth2-proxy reaches it inside the cluster. `extraArgs` in `kagent-values.yaml` gives oauth2-proxy both addresses.

## What it does not give you

I tested these, and they matter:

- **Authorization is not enforced.** Authentication and a default per-user view work. Between users, nothing is enforced. A signed-in user can set a field in the UI's own `ListSessions` request and get every user's sessions. The kagent doc says authorization "still defaults to `NoopAuthorizer`".
- **The `kagent` CLI does not work.** In this mode it fails with `Unauthenticated: invalid credentials`, because it sends a user ID and no token. Use the UI.
- **The controller's own `kagent-api` MCP server loses its tools.** It fails with `Unauthorized`, and its 18 tools are not discovered. The other MCP servers are not affected.
- **The agents work.** A signed-in user can chat with an agent, and a 45 second turn streams through oauth2-proxy without being cut.

## Layout

| Path | What it is |
| :--- | :--- |
| `gateway.yaml` | The `gateway-system` namespace and a `Gateway` with one HTTPS listener, open to routes from `kagent` and `idp` |
| `idp.yaml` | Dex with two static users (`alice` and `bob`), in the `idp` namespace. A stand-in for your identity provider |
| `kagent-values.yaml` | Helm values: `trusted-proxy` mode, the user claim, and the bundled oauth2-proxy |
| `routes.yaml` | `HTTPRoute`s for `kagent.localtest.me` (to oauth2-proxy) and `dex.kagent.localtest.me` (to Dex) |
| `network-policy.yaml` | NetworkPolicies for the UI and the controller |
| `scripts/` | Automated versions of the checks in [Check it](#check-it): `smoke-test.sh`, and `browser-check.mjs` for the browser sign-in. The maintainer uses them to test the example. You do not need them |

## Before you start

- A Kubernetes cluster running kagent 1.x, installed as in the [kagent installation guide](https://kagent.dev/docs/kagent/1.x/setup/installation/), with at least one Agent in the `kagent` namespace. I ran every check in this README on kagent 1.0.1, installed with `kagent install`, with an agent running on Agent Substrate.
- A CNI that enforces NetworkPolicy. I used `kind` with its default `kindnet`, and it does.
- On your machine: `kubectl`, `helm`, `openssl`, `htpasswd`, `jq`, `base64`, and `curl`, plus a browser for the sign-in.

This example changes your controller's auth mode. Once it is on, the `kagent` CLI stops working until you switch back. Try it on a cluster you can spare.

## Run it

1. Install Gateway API and agentgateway. Any Gateway API implementation can serve `routes.yaml`. If you use an Envoy-based one, raise its route timeout, because it cuts a response at 15 seconds by default.

   ```bash
   kubectl apply --server-side --force-conflicts -f \
     https://github.com/kubernetes-sigs/gateway-api/releases/download/v1.6.0/standard-install.yaml
   helm upgrade -i agentgateway-crds oci://cr.agentgateway.dev/charts/agentgateway-crds \
     --create-namespace --namespace agentgateway-system --version v1.6.0
   helm upgrade -i agentgateway oci://cr.agentgateway.dev/charts/agentgateway \
     --namespace agentgateway-system --version v1.6.0 --wait
   ```

2. Make a certificate and the Gateway. The certificate is self-signed and covers both hostnames. Use cert-manager or your own CA in a real cluster. On `kind` the gateway is reached through a port-forward on 8443, so the public URLs carry `:8443`. On a cluster with a load balancer on 443, set `PORT_SUFFIX=""` instead.

   ```bash
   export PORT_SUFFIX=":8443"

   openssl req -x509 -newkey rsa:2048 -nodes -days 30 -keyout tls.key -out tls.crt \
     -subj "/CN=kagent.localtest.me" \
     -addext "subjectAltName=DNS:kagent.localtest.me,DNS:dex.kagent.localtest.me"

   kubectl apply -f gateway.yaml
   kubectl create secret tls kagent-tls -n gateway-system --cert=tls.crt --key=tls.key
   ```

3. Start the identity provider. The client secret goes into Dex's configuration and into the Secret that oauth2-proxy reads, so make it once. The cookie secret must be URL-safe base64. A standard base64 value with a `+` or `/` in it makes oauth2-proxy refuse to start (see the notes below).

   ```bash
   CLIENT_SECRET=$(openssl rand -hex 24)
   hash() { htpasswd -bnBC 10 "" "$1" | tr -d ':\n' | sed 's/^\$2y/$2a/'; }

   sed -e "s|__PORT__|$PORT_SUFFIX|g" -e "s|__CLIENT_SECRET__|$CLIENT_SECRET|" \
       -e "s|__ALICE_HASH__|$(hash alice-pass)|" -e "s|__BOB_HASH__|$(hash bob-pass)|" idp.yaml | kubectl apply -f -

   kubectl create secret generic kagent-oidc -n kagent \
     --from-literal=client-id=kagent \
     --from-literal=client-secret="$CLIENT_SECRET" \
     --from-literal=cookie-secret="$(openssl rand -base64 32 | tr -d '\n' | tr '+/' '-_')"

   kubectl -n idp rollout status deploy/dex
   ```

   `idp.yaml` is a template, so no secret lives in the repository. The `sed` command fills four placeholders before `kubectl apply` reads the file from stdin:

   - `__PORT__` becomes `$PORT_SUFFIX`. Dex's issuer is a public URL with the gateway's port in it, and it must match the issuer oauth2-proxy expects exactly. `kagent-values.yaml` in step 4 uses the same placeholder.
   - `__CLIENT_SECRET__` becomes the random secret. Dex and the `kagent-oidc` Secret get the same value, which is how oauth2-proxy proves who it is to Dex.
   - `__ALICE_HASH__` and `__BOB_HASH__` become bcrypt hashes of the two passwords, because Dex stores static passwords only as hashes. The `hash` function strips the `:` and newline that `htpasswd` prints, and changes its `$2y$` prefix to `$2a$`, the form Dex's examples use.

   The Secret also holds the client ID, which must equal the client `id` in `idp.yaml`, and a cookie secret that oauth2-proxy uses to encrypt the session cookie.

4. Switch kagent to `trusted-proxy` and turn on oauth2-proxy. `kagent install` takes no Helm flags, so the values go in a file that a CLI config points to. Run it again with the same provider key you installed with, because the CLI sets its own values on each run and does not keep the earlier ones.

   ```bash
   sed "s|__PORT__|$PORT_SUFFIX|g" kagent-values.yaml > kagent-values.out.yaml
   cat > kagent-config.yaml <<EOF
   install:
     kagent:
       valuesFiles: [kagent-values.out.yaml]
   EOF

   export OPENAI_API_KEY=<the provider key you installed kagent with>
   kagent --config kagent-config.yaml install --namespace kagent
   kubectl -n kagent rollout status deploy/kagent-oauth2-proxy deploy/kagent-controller
   ```

5. Publish it, and close the side doors.

   ```bash
   kubectl apply -f routes.yaml -f network-policy.yaml
   ```

6. Reach the gateway. With a load balancer, point DNS at its address. On `kind`, forward the Service. `*.localtest.me` names resolve to `127.0.0.1`, so the hostnames work from a browser.

   ```bash
   kubectl -n gateway-system port-forward svc/kagent 8443:443 &
   ```

## Check it

Run these checks from the directory that holds `tls.crt`. Each one shows what you should see. The first block sets the addresses. `CACERT` is the CA that signed the gateway certificate, which here is the certificate itself. Drop `--cacert` from the commands if you use a certificate that your machine already trusts.

```bash
export KAGENT=https://kagent.localtest.me:8443
export DEX=https://dex.kagent.localtest.me:8443
export CACERT=tls.crt
export EMPTY='\x00\x00\x00\x00\x00'    # an empty gRPC-web request body: five zero bytes
```

**1. Anonymous callers are turned away.** The UI and the API both answer 403, and the sign-in path redirects to the identity provider:

```bash
curl -s --cacert $CACERT -o /dev/null -w '%{http_code}\n' $KAGENT/
printf "$EMPTY" | curl -s --cacert $CACERT -o /dev/null -w '%{http_code}\n' -X POST \
  $KAGENT/api/kagent.api.v1.SessionService/ListSessions \
  -H 'Content-Type: application/grpc-web+proto' --data-binary @-
curl -s --cacert $CACERT -o /dev/null -w '%{http_code} %{redirect_url}\n' $KAGENT/oauth2/start
```

```text
403
403
302 https://dex.kagent.localtest.me:8443/auth?approval_prompt=auto&client_id=kagent&redirect_uri=...
```

**2. A token from the identity provider is accepted, and a forged one is refused.** Get an ID token for each user from Dex with the password grant, which the lab setup allows. Then build a token that claims to be `admin@kagent.dev`, with no signature, and send both:

```bash
CLIENT_SECRET=$(kubectl get secret kagent-oidc -n kagent -o jsonpath='{.data.client-secret}' | base64 -d)
token() {
  curl -s --cacert $CACERT -X POST $DEX/token -u "kagent:$CLIENT_SECRET" -d grant_type=password \
    -d "username=$1@example.com" -d "password=$1-pass" -d 'scope=openid email profile' | jq -r .id_token
}
ALICE=$(token alice); BOB=$(token bob)

b64() { openssl base64 -A | tr '+/' '-_' | tr -d '='; }
FORGED="$(printf '{"alg":"none","typ":"JWT"}' | b64).$(printf '{"email":"admin@kagent.dev","sub":"forged"}' | b64).x"

for tk in "$FORGED" "$ALICE"; do
  printf "$EMPTY" | curl -s --cacert $CACERT -o /dev/null -w '%{http_code}\n' -X POST \
    $KAGENT/api/kagent.api.v1.SessionService/ListSessions \
    -H "Authorization: Bearer $tk" -H 'Content-Type: application/grpc-web+proto' --data-binary @-
done
```

```text
403
200
```

**3. A person signs in and runs a turn longer than 15 seconds.** Open `https://kagent.localtest.me:8443` in a browser. It warns about the certificate unless you trust `tls.crt`. Choose the sign-in and use `alice@example.com` with `alice-pass`. Open an agent and send a message that makes it write for more than 15 seconds, such as:

> Write a detailed, 2000 word explanation of how DNS resolution works, from the stub resolver to the authoritative server. Do not use any tools.

Wait for the whole answer. The reply should finish with no error banner, and the UI should show your chats. An Envoy-based gateway with its default 15 second route timeout would cut the stream here, and this is the check for that. Alice now owns a session, which the next check needs.

**4. The controller knows who each caller is.** Ask for the sessions of each user, and print who owns the sessions in the reply. kagent stores a session's creator as `<base64url issuer>.<base64url email>`, so the function decodes the second part:

```bash
list_sessions() {   # <token> <request body> [extra curl args]
  local tk=$1 body=$2; shift 2
  printf "$body" | curl -s --cacert $CACERT -X POST $KAGENT/api/kagent.api.v1.SessionService/ListSessions \
    -H "Authorization: Bearer $tk" -H 'Content-Type: application/grpc-web+proto' -H 'X-Grpc-Web: 1' "$@" --data-binary @- \
    | grep -aoE '[A-Za-z0-9_-]{16,}\.[A-Za-z0-9_-]{8,}' | cut -d. -f2 \
    | while read -r x; do
        pad=$(printf '%*s' $(( (4 - ${#x} % 4) % 4 )) '' | tr ' ' '=')
        printf '%s%s' "$x" "$pad" | tr '_-' '/+' | base64 -d 2>/dev/null; echo
      done | grep -E '^[a-z0-9._-]+@[a-z0-9.-]+$' | sort -u | tr '\n' ' '
  echo
}

list_sessions "$ALICE" "$EMPTY"                                        # alice@example.com
list_sessions "$BOB" "$EMPTY"                                          # nothing: bob has no sessions
list_sessions "$BOB" "$EMPTY" -H 'X-User-Id: alice@example.com'        # nothing: bob cannot become alice
list_sessions "$BOB" "$EMPTY" -H 'X-Agent-Name: x' -H 'X-User-Id: alice@example.com'   # nothing
```

Alice sees only her own sessions, and the identity headers that bob adds are ignored. On a cluster where bob has sessions of his own, the last three commands list `bob@example.com`, and never alice.

The UI asks for sessions with a wider request. Send the same one as bob:

```bash
export UI_REQUEST='\x00\x00\x00\x00\x04\x10\x01\x1a\x00'
list_sessions "$BOB" "$UI_REQUEST"      # alice@example.com, and every other user's sessions
```

This lists the sessions of every user on the cluster, so bob sees alice's. It is the known authorization gap: authentication is real, and this kagent version does not enforce per-user authorization on that request. It is not a failure of the setup.

**5. A pod in another namespace cannot reach the controller.** This is the NetworkPolicy check. It starts a short-lived pod in `default` that sends the forged token straight to the controller. If the controller answered, anyone who can reach it could claim any identity. The pod pulls `curlimages/curl`:

```bash
kubectl run smoke-probe --rm -i --restart=Never -n default --image=curlimages/curl:8.10.1 --quiet --command -- sh -c "
  printf '\\000\\000\\000\\000\\000' > /tmp/e
  curl -s -m 8 -o /dev/null -w '%{http_code}' -X POST http://kagent-controller.kagent.svc:8083/api/kagent.api.v1.SessionService/ListSessions \
    -H 'Authorization: Bearer $FORGED' -H 'Content-Type: application/grpc-web+proto' -H 'X-Grpc-Web: 1' --data-binary @/tmp/e || echo ' curl-failed'"
```

```text
000 curl-failed
```

`000` and `curl-failed` mean the connection was refused or dropped, which is what you want. Any HTTP status means the controller answered a pod outside its namespace. Apply `network-policy.yaml`, and use a CNI that enforces it.

## Notes

- **The chart keys moved in rc2.** The controller's auth settings are `config.server.auth.mode` and `config.server.auth.userIdClaim`. The alpha7 keys `controller.auth.*` are gone, and Helm ignores unknown keys without a warning, so the controller would stay in `insecure` mode with oauth2-proxy running in front of it. Check with `helm get values kagent -n kagent`.
- **The session service was renamed.** The UI and the checks above call `kagent.api.v1.SessionService`, not `kagent.api.v1alpha1.SessionService`. A call to the old name returns HTTP 200 with `grpc-status: 12` in the headers, so a check on the HTTP status alone passes. Session creators are stored as `<base64url issuer>.<base64url email>`, and the `list_sessions` function decodes them.
- **The cookie secret must be URL-safe.** The kagent doc says to use "a random 32-byte key, base64 encoded". oauth2-proxy reads the value as raw text unless it decodes as URL-safe base64, and the standard alphabet's `+` and `/` break that. It then fails with `cookie_secret must be 16, 24, or 32 bytes ... but is 44 bytes`. Whether a key breaks depends on the random bytes. The command above swaps `+/` for `-_`.
- **The oauth2-proxy Service is on port 4180.** The subchart's own values suggest 80.
- **Dex needs `/healthz`.** Its `/healthz/ready` path is on a different, optional server, and the readiness probe gets a 404.
- **Anonymous requests get a 403, not a redirect.** The chart lets the UI's `/login` page through, and the UI sends the browser to `/oauth2/start`. That is where the redirect to the identity provider happens.
- **API clients use the same hostname.** The UI speaks gRPC-web to `/api/...`, including `lf.a2a.v1.A2AService/SendStreamingMessage` for chat. A client with an ID token from your identity provider can call the same paths with `Authorization: Bearer ...`. I tested this with `ListSessions`, and did not build a client that sends a chat message.
- **The UI shows an opaque ID in its header.** It displays Dex's `sub` claim, a long encoded string, and not the email. The controller uses the `email` claim, so sessions are still owned by `alice@example.com`.
- **"The agent could not finish this turn" after sign-in works is usually the agent, not the gateway.** The sign-in check reaches the controller (the UI shows your chats and the stream returns a `gap-auth` header with your email), so an error there comes from the agent runtime. For a Substrate agent, a message like `input was not accepted; retry after the session becomes available` (gRPC `FailedPrecondition`) can follow a restart of the cluster or Docker: the controller log in `ate-system` then warns `registered worker IP disagrees with its pod`, because the worker pods came back with different IPs. Restarting the worker pool (`kubectl rollout restart deploy/kagent-default -n kagent`) clears the error, and it ends any running agent sessions. Run the checks again after the pods are ready.
- **Dex runs with in-memory storage.** Restarting it ends all sessions. Use a real database or your own identity provider outside a lab.

## Clean up

```bash
kubectl delete -f network-policy.yaml -f routes.yaml --ignore-not-found
kagent install --namespace kagent    # without the --config file, so the auth values go back to the defaults
kubectl delete secret kagent-oidc -n kagent
kubectl delete -f gateway.yaml
kubectl delete namespace idp
```

The plain `kagent install` resets the values to what the CLI sets, so the controller goes back to `insecure` and oauth2-proxy goes off.

Leave agentgateway installed if you use it for anything else. To remove it, run `helm uninstall agentgateway agentgateway-crds -n agentgateway-system`.
