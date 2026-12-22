/**
 * Every measured number on the landing page, with the sentence of docs/RESULTS.md it comes from.
 * A test compares them, so the page cannot keep a number that the results no longer support.
 */
export const MEASURED = {
  degradation: {
    values: ['95%', '65%'],
    source:
      'While one gateway is failing, live routing keeps success at about 95%, where fixed routing falls to about 65%. When nothing is wrong, it gains nothing.',
  },
  money: {
    values: ['283,782', '5,600'],
    source:
      '283,782 payments in ten scenario runs, about 5,600 of them with an uncertain charge: no invariant violation.',
  },
  load: {
    values: ['100', '210 ms'],
    source: '100 payments a second for five minutes with a p99 of 210 ms of our own time.',
  },
  missed: { values: ['100 ms'], source: 'The planned 100 ms was not reached.' },
  routing: {
    values: ['5 ms', '40'],
    source: 'Routing stays under 5 ms at p99 only at 40 payments a second',
  },
  speed: {
    values: ['10 to 15 seconds'],
    source: 'Traffic starts leaving the bad gateway within 10 to 15 seconds.',
  },
} as const;
