import { z } from 'zod';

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
  DRIVE_API_KEY: z.string().min(1).default('test_key_dev_merchant_1'),
});

export type Config = z.infer<typeof envSchema>;

export function loadConfig(env: NodeJS.ProcessEnv = process.env): Config {
  return envSchema.parse(env);
}
