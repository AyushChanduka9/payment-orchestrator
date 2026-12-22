import { loadConfig } from './config.js';
import { buildServer } from './server.js';

const config = loadConfig();
const app = buildServer({
  seed: config.SIM_SEED,
  scenarioDir: config.SCENARIO_DIR,
  webhookSecrets: {
    alpha: config.WEBHOOK_SECRET_ALPHA,
    beta: config.WEBHOOK_SECRET_BETA,
    gamma: config.WEBHOOK_SECRET_GAMMA,
  },
  ...(config.SIM_WEBHOOK_BASE_URL === undefined
    ? {}
    : { webhookBaseUrl: config.SIM_WEBHOOK_BASE_URL }),
  ...(config.DRIVE_API_URL === undefined
    ? {}
    : { drive: { api: config.DRIVE_API_URL, key: config.DRIVE_API_KEY } }),
});

try {
  await app.listen({ port: config.PORT, host: config.HOST });
} catch (err) {
  app.log.error(err);
  process.exit(1);
}
