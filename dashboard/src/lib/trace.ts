/** Opens one trace in Grafana. Null without Grafana or without a trace. */
export function traceUrl(grafana: string | null, traceId: string | null): string | null {
  if (grafana === null || traceId === null || !/^[0-9a-f]{32}$/.test(traceId)) return null;
  const panes = {
    trace: {
      datasource: 'tempo',
      queries: [
        {
          refId: 'A',
          datasource: { type: 'tempo', uid: 'tempo' },
          queryType: 'traceql',
          query: traceId,
        },
      ],
      range: { from: 'now-24h', to: 'now' },
    },
  };
  const q = new URLSearchParams({ schemaVersion: '1', panes: JSON.stringify(panes) });
  return `${grafana}/explore?${q.toString()}`;
}
