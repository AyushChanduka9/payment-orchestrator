import 'server-only';

// Read when a request arrives, not when the image is built: nothing secret can end up in a build.
function required(name: string): string {
  const value = process.env[name];
  if (value === undefined || value === '') throw new Error(`${name} is not set`);
  return value;
}

export const env = {
  apiUrl: () => required('API_URL'),
  simUrl: () => required('SIM_URL'),
  prometheusUrl: () => required('PROMETHEUS_URL'),
  adminKey: () => required('ADMIN_KEY'),
  /** The pretend shop's own key. It can create payments, but not change the engine. */
  merchantKey: () => required('MERCHANT_KEY'),
  /** null: only for this machine. An address without a password is a mistake, not an open door. */
  remote: () => {
    const origin = process.env['DASHBOARD_ORIGIN'] ?? '';
    return origin === '' ? null : { origin, password: required('DASHBOARD_PASSWORD') };
  },
  /** Opened by the person's browser. Optional: without it, trace links are not shown. */
  grafanaUrl: () => process.env['GRAFANA_URL'] ?? null,
};
