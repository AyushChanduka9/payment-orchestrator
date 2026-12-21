import { loadConfig } from './config.js';
import { buildServer } from './server.js';

const config = loadConfig();
const app = buildServer({
  seed: config.SIM_SEED,
  scenarioDir: config.SCENARIO_DIR,
  ...(config.SIM_WEBHOOK_BASE_URL === undefined
    ? {}
    : { webhookBaseUrl: config.SIM_WEBHOOK_BASE_URL }),
});

try {
  await app.listen({ port: config.PORT, host: config.HOST });
} catch (err) {
  app.log.error(err);
  process.exit(1);
}
