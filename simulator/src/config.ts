import { z } from 'zod';
import { DEV_SECRETS } from './scenario/runner.js';

// Every external input is validated, including environment variables.
const envSchema = z.object({
  PORT: z.coerce.number().int().min(1).max(65535).default(4000),
  HOST: z.string().min(1).default('0.0.0.0'),
  SIM_SEED: z.coerce.number().int().nonnegative().default(1),
  SCENARIO_DIR: z.string().min(1).default('../bench/scenarios'),
  /** e.g. http://payments-api:8080/v1/gateways. Unset => webhooks are not sent. */
  SIM_WEBHOOK_BASE_URL: z.url().optional(),
  /** The engine that dashboard runs send payments to. Unset => such runs are refused. */
  DRIVE_API_URL: z.url().optional(),
  /** Shared with the engine; it checks every webhook's signature with them. */
  WEBHOOK_SECRET_ALPHA: z.string().min(1).default(DEV_SECRETS.alpha),
  WEBHOOK_SECRET_BETA: z.string().min(1).default(DEV_SECRETS.beta),
  WEBHOOK_SECRET_GAMMA: z.string().min(1).default(DEV_SECRETS.gamma),
  DRIVE_API_KEY: z.string().min(1).default('test_key_dev_merchant_1'),
});

export type Config = z.infer<typeof envSchema>;

export function loadConfig(env: NodeJS.ProcessEnv = process.env): Config {
  return envSchema.parse(env);
}
