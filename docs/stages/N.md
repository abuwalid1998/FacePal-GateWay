# Stage N: Notification service

Status: Not started

Goal: Every message that leaves FacePal goes through one service

Depends on: H, L

Build: Go service for push through FCM and APNs (wake- up with request ID only), webhooks to merchants and bank connectors, server-sent events for the dashboard; retries with back-off; delivery records

Tasks:

- [ ] N.1 Push through FCM and APNs (request ID and display string only)
- [ ] N.2 Webhooks to merchants and bank connectors
- [ ] N.3 SSE for the dashboard
- [ ] N.4 Retries with back-off, dead-letter topic, delivery records

Agent prompt:

```text
Read docs/stages/N.md and contracts/events/. Build services/notifications in Go. Push payloads carry only the request ID and a display string, never amounts or account data. Add retry with exponential back-off, a dead-letter topic and an SSE endpoint for the dashboard.
```

Done when:

- [ ] A push reaches a test phone within 2 seconds in sandbox
- [ ] a failed webhook retries and lands in the dead-letter topic after the last attempt

Human review: Backend lead

What was built and what changed from the plan:

_Filled in when the stage is done._
