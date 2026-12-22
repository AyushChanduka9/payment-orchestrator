# Dashboard

Next.js. For visitors: the landing page (`/`) and a pretend shop (`/checkout`). For operators, starting at `/live`: routing share (the demo), gateway health, payments, exceptions, scenarios.

`make up-observability` in the repository root starts it with everything it needs, on http://localhost:3000.

| Variable                               | Meaning                                                                           |
| -------------------------------------- | --------------------------------------------------------------------------------- |
| `API_URL`, `SIM_URL`, `PROMETHEUS_URL` | Where the server finds the engine, the simulator and Prometheus                   |
| `ADMIN_KEY`                            | The engine's admin key. Read by the server at run time, never sent to the browser |
| `MERCHANT_KEY`                         | The pretend shop's API key. Also only on the server                               |
| `GRAFANA_URL`                          | Optional. Opened by the person's browser for trace links                          |

There is no login. Keep it bound to `127.0.0.1` (see D-058 in `docs/DECISIONS.md`).

`pnpm test` includes a test that builds and starts the real dashboard, so it takes some seconds.
