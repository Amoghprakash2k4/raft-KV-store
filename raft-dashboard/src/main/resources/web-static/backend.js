// Online dashboard (DESIGN.md P2): answers the page's /api calls without a server. Simulations run in Web Workers
// (worker.js); the benchmark runs are recorded ones, because a browser cannot start servers or kill -9 them.
(() => {
  'use strict';
  const { simResult, blindResult, simArgs, fixedArgs, bugArg } = window.raftResults;
  const $ = sel => document.querySelector(sel);
  const THREADS = Math.min(8, Math.max(1, (navigator.hardwareConcurrency || 2) - 1));
  const CHUNK = 2;                         // seeds per message: small, so progress moves and Cancel is quick

  let recorded = null;                     // summaries of the recorded runs
  const mine = [];                         // this visit's runs, newest first; gone on reload
  let options = null, job = null, workers = [], ready = false;

  function ask(worker, fn, calls) {
    return new Promise((resolve, reject) => {
      worker.onmessage = e => e.data.error ? reject(new Error(e.data.error)) : resolve(e.data.rows);
      worker.onerror = e => reject(new Error(e.message || 'the simulator could not be loaded'));
      worker.postMessage({ fn, calls });
    });
  }
  const pool = () => workers.length ? workers : (workers = Array.from({ length: THREADS }, () => new Worker('worker.js')));
  async function one(fn, ...args) {
    const r = (await ask(pool()[0], fn, [args]))[0];
    if (r.error) throw new Error(r.error);
    return r;
  }

  /** Runs every call, spread over the workers; onRows sees each batch as it arrives. */
  async function runAll(fn, calls, onRows) {
    let next = 0;
    await Promise.all(pool().map(async w => {
      while (next < calls.length && !job.cancelled) {
        const batch = calls.slice(next, next += CHUNK);
        onRows(await ask(w, fn, batch));
      }
    }));
  }

  function begin(kind, label, settings, fn, calls, finish) {
    const rows = [], started = performance.now(), progress = { done: 0, of: calls.length, passed: 0, failed: 0, flagged: 0 };
    const mineNow = job = { kind, label, state: 'running', started, progress, cancelled: false };
    runAll(fn, calls, batch => {
      for (const r of batch) {
        rows.push(r);
        if (r.outcome === 'passed') progress.passed++;
        else { progress.failed++; progress.flagged++; }
      }
      progress.done = rows.length;
    }).then(() => {
      if (rows.length) {
        const result = finish(rows, Math.round(performance.now() - started));
        const id = kind + '-browser-' + Date.now();
        mine.unshift({ id, kind, label, createdAt: new Date().toISOString(), gitCommit: 'run in your browser', settings, result });
        mineNow.resultId = id;
      }
      mineNow.state = mineNow.cancelled ? 'cancelled' : 'done';
    }).catch(e => {
      mineNow.state = 'failed';
      mineNow.error = e.message;
      workers.forEach(w => w.terminate());
      workers = [];
    });
  }

  async function startSim(s) {
    const { label } = await one('checkSim', s.nodes, s.seeds, s.firstSeed, s.mix, s.preVote, s.checkQuorum, s.batchWindowMs, s.mutation);
    const calls = Array.from({ length: s.seeds }, (_, i) => [s.firstSeed + i, ...simArgs(s)]);
    begin('sim', label, s, 'simRow', calls, (rows, wallMs) => simResult(s, rows, wallMs));
  }

  async function startBlind(s) {
    const planSeed = s.planSeed || 1 + Math.floor(Math.random() * 999999999);
    const { label, plan } = await one('blindPlan', s.nodes, s.seeds, s.firstSeed, planSeed, bugArg(s.bugs), ...fixedArgs(s.settings));
    const calls = plan.map(p => [p.seed, p.bug, p.profile, s.nodes, ...fixedArgs(s.settings)]);
    begin('blind', label, s, 'blindRow', calls, (rows, wallMs) => blindResult(s, planSeed, rows, wallMs, options.bugs));
  }

  /** The run list's short version, as DashboardServer.summary. */
  function summary(r) {
    const x = r.result;
    const headline = r.kind === 'sim' ? { seeds: x.seeds, passed: x.passed, outcomes: x.outcomes, wallMs: x.wallMs }
      : { seeds: x.seeds, planted: x.planted, caught: x.caught, missed: x.missed, falseAlarms: x.falseAlarms };
    return { id: r.id, kind: r.kind, label: r.label, createdAt: r.createdAt, gitCommit: r.gitCommit, settings: r.settings, headline };
  }

  async function file(path) {
    const r = await fetch(path);
    if (!r.ok) throw new Error('could not load ' + path);
    return r.json();
  }

  window.raftBackend = async (path, opts = {}) => {
    if (path === '/api/options') return options = await one('options');
    if (path === '/api/job') {
      if (!ready) { ready = true; onReady(); }       // the page polls this once everything else is set up
      return job ? { ...job, elapsedMs: performance.now() - job.started } : { state: 'idle' };
    }
    if (path === '/api/job/cancel') { if (job) job.cancelled = true; return {}; }
    if (path.startsWith('/api/run/')) {
      if (job && job.state === 'running') throw new Error('another run is in progress');
      const body = JSON.parse(opts.body);
      await (path.endsWith('/sim') ? startSim(body) : startBlind(body));
      return {};
    }
    if (path === '/api/runs') {
      recorded ??= await file('runs/index.json');
      return [...mine.map(summary), ...recorded];
    }
    const id = path.slice('/api/runs/'.length), at = mine.findIndex(r => r.id === id);
    if (opts.method === 'DELETE') { if (at >= 0) mine.splice(at, 1); return {}; }
    return at >= 0 ? mine[at] : file('runs/' + encodeURIComponent(id) + '.json');
  };

  // ------------------------------------------------------------ what differs on the page

  const tabButton = name => $(`.tabs button[data-tab="${name}"]`);

  function recordedOnly(tab, title, text) {
    const form = $(`#tab-${tab} .form`), list = form.querySelector('h3');
    for (const e of [...form.children]) {
      if (e === list) break;
      e.style.display = 'none';
    }
    list.insertAdjacentHTML('beforebegin', `<h2>${title}</h2><p class="hint">${text}</p>
      <p class="hint">To run it live, clone <a href="https://github.com/Amoghprakash2k4/raft-KV-store#dashboard">the repository</a>
      and start the dashboard: <code>./gradlew :raft-dashboard:run</code></p>`);
    list.textContent = 'Recorded runs';
  }

  document.title = 'Raft KV Lab (online)';
  $('.brand .sub').textContent = 'The project’s Java code, running in your browser';
  $('.tabs').insertAdjacentHTML('afterbegin', '<a class="tablink" href="../">← Cluster playground</a>');
  document.head.insertAdjacentHTML('beforeend', `<style>
    .tablink { color: var(--muted); padding: 8px 14px; font-weight: 600; text-decoration: none; border-radius: 8px; }
    .tablink:hover { background: var(--accent-soft); color: var(--text); }
    .hint a { color: var(--accent); }
    .runlist:is([data-kind="load"], [data-kind="failover"]) .del { display: none; }
  </style>`);
  recordedOnly('load', 'Recorded benchmarks', 'These are measurements of real <code>raft-server</code> processes (real gRPC, real fsync) on one MacBook. A browser cannot start servers, so this tab shows saved runs. Pick one below.');
  recordedOnly('failover', 'Recorded failover tests', 'In each run the leader of a real cluster was killed with <code>kill -9</code> again and again while a client kept writing. A browser cannot do that, so this tab shows saved runs. Pick one below.');
  $('#sim-seeds').value = 100;
  $('#bl-seeds').value = 200;
  $('#sim-results .empty').innerHTML = 'Press <b>Run simulation</b> to put the cluster through 100 disasters, on your own computer.<br>Then choose a deliberate bug, such as <b>SKIP_DEDUP</b>, and run again to see it caught.';
  $('#bl-results .empty').innerHTML = 'Press <b>Plant bugs and run</b>. Bugs are hidden among clean seeds, and the answer key appears at the end.';

  /** The page has filled in its forms: preselect a useful blind test and open the tab named in the link. */
  function onReady() {
    $('#tab-blind .seg[data-name="blmode"] button[value="auto"]').click();
    $('#bl-each10').click();
    document.querySelectorAll('.tabs button').forEach(b => b.addEventListener('click', () => history.replaceState(null, '', '#' + b.dataset.tab)));
    const open = () => { const b = /^#[a-z]+$/.test(location.hash) && tabButton(location.hash.slice(1)); if (b) b.click(); };
    window.addEventListener('hashchange', open);
    open();
  }
})();
