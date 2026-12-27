# 005 · Separate inference credentials, console roles and monitoring

The team key in the SDK authenticates one team to the inference API. A console credential grants workspace-wide rights in one of three roles. The operator can inspect logs and replay requests, so that credential should only be issued to staff authorized to spend on all teams. A viewer can see aggregated analytics, including team names and costs. Model credentials never enter console responses.

Nimbus JOSE signs a short-lived JWT using HS256. The gateway checks the algorithm, signature, issuer, audience, issue time, expiry and a Redis session ID bound to the role. The session lives for 30 minutes and cannot be refreshed. Logout removes the session ID. Checking Redis also enables cross-instance revocation for WebSocket notifications. This design adds one Redis lookup to protected console calls. Inference calls use separate API keys.

Console cookies are HttpOnly, SameSite Strict and Secure when HTTPS is detected or enforced. State changes require a custom request header, and the WebSocket accepts same-origin connections only. The role check runs before the controller. Hiding controls in the React console is only a usability feature.

This is shared-role access for a small internal deployment. Each login has a unique session ID, but two humans using the same role secret are indistinguishable. Use an identity provider and individual audit records for environments requiring personal accountability. Rotating RELAY_JWT_SECRET on every instance invalidates all signed sessions.

The optional HTTPS edge publishes only the three inference paths. Administrative pages, metrics, infrastructure ports and both monitoring consoles remain private. Prometheus uses a distinct bearer secret. Metric labels are limited to configured teams, models and bounded categories.
