'use client';

import { useEffect, useState, type CSSProperties, type ReactNode } from 'react';

type Place = 'shop' | 'engine' | 'alpha' | 'beta' | 'gamma';
type Tone = 'pay' | 'doubt' | 'ask' | 'good';

/** Positions on the floor, in units. The engine is in the middle, one neighbour on each axis. */
const PLACES: Record<Place, readonly [x: number, y: number]> = {
  shop: [-8, 0],
  engine: [0, 0],
  alpha: [8, 0],
  beta: [0, 8],
  gamma: [0, -8],
};

interface Beat {
  text: string;
  alpha: 'ok' | 'bad';
  ms: number;
  /** Dots that travel, and when they start. */
  moves: { from: Place; to: Place; tone: Tone; at: number }[];
}

const BEATS: Beat[] = [
  {
    text: 'Alpha has the best recent results, so it gets the payments.',
    alpha: 'ok',
    ms: 3600,
    moves: [
      { from: 'shop', to: 'engine', tone: 'pay', at: 0 },
      { from: 'engine', to: 'alpha', tone: 'pay', at: 800 },
      { from: 'shop', to: 'engine', tone: 'pay', at: 1200 },
      { from: 'engine', to: 'alpha', tone: 'pay', at: 2000 },
    ],
  },
  {
    text: 'Alpha stops answering. Was this customer charged or not?',
    alpha: 'bad',
    ms: 3400,
    moves: [
      { from: 'shop', to: 'engine', tone: 'pay', at: 0 },
      { from: 'engine', to: 'alpha', tone: 'doubt', at: 800 },
    ],
  },
  {
    text: 'The engine does not guess. It asks Alpha before anything else.',
    alpha: 'bad',
    ms: 3400,
    moves: [
      { from: 'engine', to: 'alpha', tone: 'ask', at: 0 },
      { from: 'alpha', to: 'engine', tone: 'ask', at: 1100 },
    ],
  },
  {
    text: 'Not charged. Only now may Beta try, and the payment goes through.',
    alpha: 'bad',
    ms: 3200,
    moves: [{ from: 'engine', to: 'beta', tone: 'good', at: 200 }],
  },
  {
    text: 'New payments avoid Alpha until it works again.',
    alpha: 'bad',
    ms: 4200,
    moves: [
      { from: 'shop', to: 'engine', tone: 'pay', at: 0 },
      { from: 'engine', to: 'beta', tone: 'pay', at: 800 },
      { from: 'shop', to: 'engine', tone: 'pay', at: 900 },
      { from: 'engine', to: 'gamma', tone: 'pay', at: 1700 },
      { from: 'shop', to: 'engine', tone: 'pay', at: 1800 },
      { from: 'engine', to: 'beta', tone: 'pay', at: 2600 },
    ],
  },
];

const UNIT = 40;
/** Isometric projection: x runs down to the right, y down to the left, z up. */
function at(x: number, y: number, z = 0): readonly [number, number] {
  return [
    Math.round((500 + (x - y) * 0.866 * UNIT) * 10) / 10,
    Math.round((262 + (x + y) * 0.5 * UNIT - z * UNIT) * 10) / 10,
  ];
}
const points = (...corners: (readonly [number, number])[]): string =>
  corners.map((c) => c.join(',')).join(' ');

/** A box standing at height `z`: top, left and right side. */
function Box(props: {
  x: number;
  y: number;
  z?: number;
  w: number;
  h: number;
  name?: string;
}): ReactNode {
  const { x, y, z = 0, h } = props;
  const r = props.w / 2;
  const top = z + h;
  return (
    <g className={`box ${props.name ?? ''}`}>
      <polygon
        className="left"
        points={points(
          at(x - r, y + r, top),
          at(x + r, y + r, top),
          at(x + r, y + r, z),
          at(x - r, y + r, z),
        )}
      />
      <polygon
        className="right"
        points={points(
          at(x + r, y - r, top),
          at(x + r, y + r, top),
          at(x + r, y + r, z),
          at(x + r, y - r, z),
        )}
      />
      <polygon
        className="roof"
        points={points(
          at(x - r, y - r, top),
          at(x + r, y - r, top),
          at(x + r, y + r, top),
          at(x - r, y + r, top),
        )}
      />
    </g>
  );
}

function Road({ to }: { to: Place }): ReactNode {
  const [x, y] = PLACES[to];
  const side = 0.42;
  const [dx, dy] = x === 0 ? [side, 0] : [0, side];
  return (
    <polygon
      className={`road ${to}`}
      points={points(at(-dx, -dy), at(x - dx, y - dy), at(x + dx, y + dy), at(dx, dy))}
    />
  );
}

function Building({ place, label, bad }: { place: Place; label: string; bad: boolean }): ReactNode {
  const [x, y] = PLACES[place];
  const [lx, ly] = at(x, y);
  return (
    <g className={`building ${place} ${bad ? 'bad' : ''}`}>
      <Box x={x} y={y} w={3.4} h={1} />
      {[-0.75, 0.75].flatMap((dx) =>
        [-0.75, 0.75].map((dy) => (
          <Box
            key={`${String(dx)}${String(dy)}`}
            x={x + dx}
            y={y + dy}
            z={1}
            w={1.05}
            h={0.35}
            name="cap"
          />
        )),
      )}
      <text x={lx} y={ly + 96}>
        {label}
      </text>
    </g>
  );
}

const CELLS = [-1.2, -0.6, 0, 0.6, 1.2];

/** The story of the project in five steps. Runs by itself until somebody picks a step. */
export function HeroScene(): ReactNode {
  const [step, setStep] = useState(0);
  const [playing, setPlaying] = useState(false);
  useEffect(() => {
    const still = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    if (still) setStep(2); // the step that matters most, as a picture
    setPlaying(!still);
  }, []);
  useEffect(() => {
    if (!playing) return;
    const timer = setTimeout(() => {
      setStep((s) => (s + 1) % BEATS.length);
    }, BEATS[step]?.ms);
    return () => {
      clearTimeout(timer);
    };
  }, [playing, step]);

  const beat = BEATS[step];
  if (beat === undefined) return null;
  const bad = beat.alpha === 'bad';
  return (
    <figure className="scene">
      <svg viewBox="0 -36 1000 596" role="img" aria-label={beat.text}>
        <defs>
          <radialGradient id="glow">
            <stop offset="0" stopColor="#5b8dff" stopOpacity="0.38" />
            <stop offset="1" stopColor="#5b8dff" stopOpacity="0" />
          </radialGradient>
        </defs>
        <ellipse cx="500" cy="270" rx="430" ry="230" fill="url(#glow)" />
        {(['shop', 'gamma', 'alpha', 'beta'] as const).map((p) => (
          <Road key={p} to={p} />
        ))}
        <g key={step}>
          {beat.moves.map((m, i) => {
            const [x0, y0] = at(...PLACES[m.from], 0.15);
            const [x1, y1] = at(...PLACES[m.to], 0.15);
            const style = {
              '--from': `translate(${String(x0)}px, ${String(y0)}px)`,
              '--to': `translate(${String(x1)}px, ${String(y1)}px)`,
              animationDelay: `${String(m.at)}ms`,
            } as CSSProperties;
            return (
              <g key={i} className={`dot ${m.tone}`} style={style}>
                <circle r="17" className="halo" />
                <circle r="7.5" />
              </g>
            );
          })}
        </g>
        <Building place="shop" label="Shop" bad={false} />
        <Building place="gamma" label="Gamma" bad={false} />
        <Box x={0} y={0} w={4.6} h={1.5} name="engine" />
        <Box x={0} y={0} z={1.5} w={3.6} h={0.3} name="plate" />
        {CELLS.flatMap((x, i) =>
          CELLS.map((y, j) => {
            const r = 0.25;
            return (
              <polygon
                key={`${String(i)}${String(j)}`}
                className="cell"
                style={{ animationDelay: `${String(((i * 7 + j * 11) % 13) * -230)}ms` }}
                points={points(
                  at(x - r, y - r, 1.8),
                  at(x + r, y - r, 1.8),
                  at(x + r, y + r, 1.8),
                  at(x - r, y + r, 1.8),
                )}
              />
            );
          }),
        )}
        <Building place="beta" label="Beta" bad={false} />
        <Building place="alpha" label={bad ? 'Alpha: no answer' : 'Alpha'} bad={bad} />
      </svg>
      <figcaption>
        <p>{beat.text}</p>
        <span className="beats" role="group" aria-label="Steps of the story">
          {BEATS.map((b, i) => (
            <button
              key={b.text}
              type="button"
              aria-label={`Step ${String(i + 1)}: ${b.text}`}
              aria-pressed={i === step}
              onClick={() => {
                setPlaying(false);
                setStep(i);
              }}
            />
          ))}
          <button
            type="button"
            className="play"
            onClick={() => {
              setPlaying(!playing);
            }}
          >
            {playing ? 'Pause' : 'Play'}
          </button>
        </span>
      </figcaption>
    </figure>
  );
}
