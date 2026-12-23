// Online dashboard (DESIGN.md P2): adds up the rows the workers return, exactly as SimJob.run and BlindTest.run do
// on the JVM. LabParityTest (raft-playground) runs this file in Node.js and compares it with the Java.
(root => {
  'use strict';
  const sum = (rows, k) => rows.reduce((n, r) => n + r[k], 0);
  const bySeed = rows => [...rows].sort((a, b) => a.seed - b.seed);
  const count = (rows, k) => rows.reduce((m, r) => { m[r[k]] = (m[r[k]] || 0) + 1; return m; }, {});
  const SUMMED = ['elections', 'crashes', 'midWriteCrashes', 'partitions', 'pauses', 'ops', 'writes', 'reads', 'timeouts',
    'dedupHits', 'snapshotsTaken', 'snapshotsInstalled', 'events'];

  function simResult(settings, unsorted, wallMs) {
    const rows = bySeed(unsorted);
    const totals = { maxTerm: rows.reduce((m, r) => Math.max(m, r.maxTerm), 0) };
    for (const k of SUMMED) totals[k] = sum(rows, k);
    const outcomes = count(rows, 'outcome');
    return { settings, seeds: rows.length, passed: outcomes.passed || 0, outcomes, totals, rows, wallMs };
  }

  /** bugs: the bug list from options(), for each bug's description. */
  function blindResult(spec, planSeed, unsorted, wallMs, bugs) {
    const rows = bySeed(unsorted);
    const verdicts = count(rows, 'verdict');
    const perBug = Object.keys(spec.bugs).sort().filter(name => spec.bugs[name] > 0).map(name => {
      const mine = rows.filter(r => r.bug === name), caught = mine.filter(r => r.flagged);
      const at = caught.map(r => r.stats.failedAtMs).filter(t => t >= 0).sort((a, b) => a - b);
      return { bug: name, what: bugs.find(b => b.name === name).what, profile: mine[0].profile, planted: mine.length,
        caught: caught.length, caughtBy: count(caught, 'outcome'), medianCaughtAtMs: at.length ? at[at.length >> 1] : -1,
        firstCaughtAtMs: at.length ? at[0] : -1, lastCaughtAtMs: at.length ? at[at.length - 1] : -1 };
    });
    const planted = (verdicts.caught || 0) + (verdicts.missed || 0);
    return { spec, planSeed, seeds: rows.length, planted, clean: rows.length - planted, caught: verdicts.caught || 0,
      missed: verdicts.missed || 0, falseAlarms: verdicts['false alarm'] || 0, cleanPasses: verdicts['clean pass'] || 0,
      perBug, rows, wallMs };
  }

  /** The arguments every simRow / blindRow / blindPlan call ends with. An empty mix = each bug's own profile. */
  const simArgs = s => [s.nodes, s.mix, s.preVote, s.checkQuorum, s.batchWindowMs, s.mutation];
  const fixedArgs = f => f ? [f.mix, f.preVote, f.checkQuorum, f.batchWindowMs] : ['', true, true, 0];
  const bugArg = bugs => Object.entries(bugs).map(([k, n]) => k + '=' + n).join(',');

  const api = { simResult, blindResult, simArgs, fixedArgs, bugArg };
  if (typeof module !== 'undefined' && module.exports) module.exports = api;
  else root.raftResults = api;
})(this);
