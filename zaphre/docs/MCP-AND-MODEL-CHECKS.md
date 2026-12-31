# Local MCP and model checks

The MCP server listens only on 127.0.0.1:8788; the other MCP client must run on the same device/network namespace. It uses Streamable HTTP at `/mcp`; a remote cloud service cannot reach the phone by using its own localhost. Start MCP in CMD, copy the URL and use a custom `Authorization: Bearer <token>` header if the client supports it. Do not share the token in screenshots.

Some clients cannot send custom headers. CMD has an explicitly opted-in **No-token** mode: enable it only for a trusted local client. This allows other apps on the device to discover the bridge and request tools. Every tool call still requires the user's approval in PETA or its floating controls. A supplied but incorrect Authorization header is always rejected, even in no-token mode. Browser Origin requests are rejected. The app displays the most recent method, response status and whether authorization was present, without recording the token or request contents. HTTP 401 means authentication; 404 is the endpoint path; 403 is browser Origin; 405 on an optional GET indicates SSE is not supported. An empty error from the client alone does not establish which one occurred.

The floating overlay requires user-granted display-over-other-apps permission. On Android 15 foreground-service time restrictions and background-start restrictions may stop or prevent long-running services. MCP tool approval remains explicit; no approval means no execution.

## Model availability

Fetch Models lists models the provider reports. Check all fetched models sends one short generation request **per model**, using the primary key, after confirmation. It may consume quota and cost money. The scan is sequential, cancellable and stops on HTTP 401 or 429. A successful response indicates only that a small text request worked at that moment; it does not guarantee future access, quota, multimodal or tool support. Unsupported request parameters, networking failures, restrictions, or reasoning-only endpoints can make results inconclusive or unsuccessful. Scans apply to the current provider/base URL/primary key and are not persisted across restarts.

## Shell

Built-in Android shell uses system tools. Python and additional tools still require a separately installed Termux and its local bridge; the Termux setup script installs Python if needed. Copying HostTest's downloaded bootstrap directly into a modern target-35 app is not a reliable substitute: Android execution and package-prefix restrictions can prevent app-private executable files from running. The app does not claim to ship a built-in Python runtime.
