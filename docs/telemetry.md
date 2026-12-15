# Telemetry: sampling, retention and privacy

## Sampling

Application Insights is configured by the Java agent config files in the repository root:

| File | Used by | Default sampling | `/health*` sampling |
|------|---------|------------------|---------------------|
| `applicationinsights.json` | prod (default) | 100% | 10% |
| `applicationinsights.dev.json` | dev, preprod | 100% | 10% |

Health check requests (`/health`, `/health/ping`, `/health/readiness`, ...) are polled frequently by Kubernetes
and monitoring, and carry little diagnostic value. The override matches on `http.url` and samples them at 10%.
Because the agent applies sampling per operation, logs and dependency telemetry emitted while handling a sampled-out
health request are dropped with it, so health check logs are also sampled at 10%.

All other telemetry is kept at 100%.

## Retention

Retention is set on the Application Insights / Log Analytics workspace by the platform, not in this repository.
Check the workspace settings for the current period.

## Privacy

- Do not log personal data (names, identifiers, tokens) in application logs; they are shipped to Application Insights.
- `customDimensions` is limited to `service.version`.
- Agent self-diagnostics go to the console only.
