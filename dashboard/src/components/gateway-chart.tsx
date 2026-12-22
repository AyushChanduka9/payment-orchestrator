'use client';

import type { ReactNode } from 'react';
import {
  CartesianGrid,
  Line,
  LineChart,
  ReferenceLine,
  ResponsiveContainer,
  Tooltip,
  XAxis,
  YAxis,
} from 'recharts';
import { time } from '@/lib/format';
import { GATEWAYS, type Point, type SeriesName } from '@/lib/series';
import { usePoll } from '@/lib/use-poll';
import { Card, GatewayName, Problem } from './ui';

export interface Mark {
  t: number;
  label: string;
}

interface Props {
  title: string;
  note: string;
  series: SeriesName;
  /** Seconds since 1970. */
  from: number;
  /** Left out: up to now. */
  to?: number;
  format: (v: number | null | undefined) => string;
  /** Top of the axis; left out, it follows the data. */
  max?: number;
  height?: number;
  marks?: Mark[];
}

/** One line per gateway over time. Every gateway keeps its colour on every screen. */
export function GatewayChart(props: Props): ReactNode {
  const { data, error } = usePoll<{ points: Point[] }>(
    `/api/series/${props.series}?from=${String(props.from)}${props.to === undefined ? '' : `&to=${String(props.to)}`}`,
  );
  const points = data?.points ?? [];
  const last = points.at(-1);
  const shown = (props.marks ?? []).filter(
    (m) => last !== undefined && m.t <= last.t && m.t >= (points[0]?.t ?? 0),
  );
  return (
    <Card title={props.title} note={props.note}>
      <Problem message={error} />
      <ul className="legend">
        {GATEWAYS.map((g) => (
          <li key={g}>
            <GatewayName name={g} /> <strong>{props.format(last?.[g])}</strong>
          </li>
        ))}
      </ul>
      {points.length < 2 ? (
        <p className="empty" style={{ height: props.height ?? 220 }}>
          {data === null ? 'Loading' : 'No payments in this period. Start a scenario to see some.'}
        </p>
      ) : (
        <ResponsiveContainer width="100%" height={props.height ?? 220}>
          <LineChart data={points} margin={{ top: 20, right: 12, bottom: 0, left: 0 }}>
            <CartesianGrid vertical={false} stroke="var(--grid)" />
            <XAxis
              dataKey="t"
              type="number"
              scale="time"
              domain={[props.from * 1000, props.to === undefined ? 'dataMax' : props.to * 1000]}
              allowDataOverflow
              tickFormatter={(t: number) => time(t)}
              tick={{ fill: 'var(--ink-2)', fontSize: 12 }}
              stroke="var(--axis)"
              minTickGap={50}
            />
            <YAxis
              width={64}
              domain={[0, props.max ?? 'auto']}
              tickFormatter={(v: number) => props.format(v)}
              tick={{ fill: 'var(--ink-2)', fontSize: 12 }}
              stroke="none"
            />
            <Tooltip
              isAnimationActive={false}
              cursor={{ stroke: 'var(--axis)' }}
              content={({ active, payload }) => {
                const p = payload[0]?.payload as Point | undefined;
                if (!active || p === undefined) return null;
                return (
                  <div className="tooltip">
                    <div className="muted">{time(p.t)}</div>
                    {GATEWAYS.map((g) => (
                      <div key={g} className="row">
                        <strong>{props.format(p[g])}</strong> <GatewayName name={g} />
                      </div>
                    ))}
                  </div>
                );
              }}
            />
            {shown.map((m) => (
              <ReferenceLine
                key={m.t}
                x={m.t}
                stroke="var(--ink-2)"
                strokeWidth={1.5}
                strokeDasharray="6 4"
                label={{ value: m.label, position: 'top', fill: 'var(--ink-2)', fontSize: 12 }}
              />
            ))}
            {GATEWAYS.map((g) => (
              <Line
                key={g}
                dataKey={g}
                stroke={`var(--${g})`}
                strokeWidth={2}
                strokeLinecap="round"
                strokeLinejoin="round"
                dot={false}
                activeDot={{ r: 4, stroke: 'var(--surface)', strokeWidth: 2 }}
                isAnimationActive={false}
              />
            ))}
          </LineChart>
        </ResponsiveContainer>
      )}
      {points.length > 0 && (
        <details>
          <summary>Show as a table</summary>
          <div className="scroll tall">
            <table>
              <thead>
                <tr>
                  <th scope="col">Time</th>
                  {GATEWAYS.map((g) => (
                    <th key={g} scope="col">
                      {g}
                    </th>
                  ))}
                </tr>
              </thead>
              <tbody>
                {points.toReversed().map((p) => (
                  <tr key={p.t}>
                    <td>{time(p.t)}</td>
                    {GATEWAYS.map((g) => (
                      <td key={g}>{props.format(p[g])}</td>
                    ))}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </details>
      )}
    </Card>
  );
}
