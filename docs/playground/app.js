// Draws the cluster and passes clicks on. The cluster itself is raft.js: the project's Java, compiled by
// TeaVM (./gradlew :raft-playground:site). Its functions (reset, advance, state, crash, ...) are globals.
(() => {
  "use strict";
  const raft = { reset, advance, state, crash, restart, setCutOff, put, get };
  const $ = id => document.getElementById(id);
  const CLIENT = { x: 80, y: 210 };

  let size = 3, speed = 0.2, paused = false;
  let s = null;                 // the latest state
  let owed = 0, lastFrame = 0;  // cluster ms not yet run; the previous frame's time
  let seenNews = 0, opsShown = "";
  let step = 0, mark = {};      // the guide: current step and what it remembers
  let views = [], packets = new Map();

  function el(tag, props = {}, ...kids) {
    const e = document.createElement(tag);
    Object.assign(e, props);
    e.append(...kids);
    return e;
  }
  function svg(tag, attrs, ...kids) {
    const e = document.createElementNS("http://www.w3.org/2000/svg", tag);
    for (const k in attrs) e.setAttribute(k, attrs[k]);
    e.append(...kids);
    return e;
  }
  const setText = (e, t) => { if (e.textContent !== t) e.textContent = t; };
  const setClass = (e, c) => { if (e.getAttribute("class") !== c) e.setAttribute("class", c); };

  // ------------------------------------------------------------ the guide
  const majority = () => size >> 1;            // more than this many must be up
  const upCount = () => s.nodes.filter(n => n.up).length;
  const wrote = since => s.ops.some(o => !o.read && o.ok && o.startedAt >= since);
  const settled = () => s.nodes.every(n => n.up && !n.cutOff && n.commit === n.last && n.last === s.nodes[0].last);
  const save = (k, v) => raft.put(k, v);

  const STEPS = [
    { title: "Save something",
      what: "Your request goes to the leader (yellow). It copies the data to the others and answers once a majority has it on disk.",
      after: "Confirmed only after a majority stored it.",
      go: "Save city = Bengaluru", ready: () => s.leader > 0, run: () => save("city", "Bengaluru"), done: () => wrote(0) },
    { title: "Crash the leader",
      what: "Pull the plug on the server in charge. The others notice the silence and elect a replacement.",
      after: "The others elected a new leader on their own.",
      go: "Crash the leader", ready: () => s.leader > 0, run: () => doCrash(s.leader),
      done: () => mark.crashed && s.leader > 0 && s.leader !== mark.crashed },
    { title: "Keep using it",
      what: "One server is still down. Saving works anyway.",
      after: "Saved with a server missing.",
      go: "Save food = dosa", ready: () => s.leader > 0, run: () => save("food", "dosa"), done: () => wrote(mark.since) },
    { title: "Bring the server back",
      what: "It recovers what it had from its own disk, then the leader sends what it missed.",
      after: "It caught up: every server has the same data again.",
      go: "Fix everything", run: heal, done: settled },
    { title: "Cut the leader off the network",
      what: "It is still running but cannot reach the others. Two servers must never both accept writes, so it has to step down.",
      after: "The connected majority chose a new leader.",
      go: "Cut off the leader", ready: () => s.leader > 0, run: () => doCut(s.leader, true),
      done: () => mark.cut && s.leader > 0 && s.leader !== mark.cut },
    { title: "Crash too many servers",
      what: "Without a majority, the cluster makes you wait. It will not confirm a write it might lose.",
      after: "Your write was held, then confirmed once a majority was back.",
      go: () => mark.held ? "Fix everything" : "Crash a majority and save",
      run: () => {
        if (mark.held) return heal();
        for (const n of s.nodes) if (upCount() > majority() && n.up) { raft.crash(n.id); refresh(); }
        mark.held = save("color", "green");
      },
      done: () => {
        const waiting = s.ops.find(o => !o.read && o.doneAt < 0 && o.startedAt >= 0);
        if (!mark.held && waiting && upCount() <= majority()) mark.held = waiting.n;
        return mark.held && s.ops.some(o => o.n === mark.held && o.ok);
      } },
  ];

  function buildGuide() {
    $("steps").replaceChildren(...STEPS.map((t, i) => {
      const b = el("button", { type: "button", onclick: () => { t.run(); refresh(); } });
      const li = el("li", {}, el("strong", { textContent: t.title }), el("p", { textContent: t.what }), b,
        el("p", { className: "after", textContent: t.after }));
      li.dataset.n = i + 1;
      return li;
    }));
  }
  function drawGuide() {
    while (step < STEPS.length && STEPS[step].done()) { step++; mark = { since: s.now }; }
    [...$("steps").children].forEach((li, i) => {
      setClass(li, i < step ? "done" : i === step ? "now" : "");
      if (i !== step) return;
      const t = STEPS[i], b = li.querySelector("button");
      setText(b, typeof t.go === "function" ? t.go() : t.go);
      b.disabled = !!t.ready && !t.ready();
    });
  }

  // ------------------------------------------------------------ actions
  function doCrash(id) { if (id === s.leader) mark.crashed = id; raft.crash(id); }
  function doCut(id, off) { if (off && id === s.leader) mark.cut = id; raft.setCutOff(id, off); }
  function heal() { for (const n of s.nodes) { raft.setCutOff(n.id, false); raft.restart(n.id); } }

  function restartAll() {
    raft.reset(1 + Math.floor(Math.random() * 1e9), size);
    seenNews = 0; opsShown = ""; step = 0; mark = {}; owed = 0;
    $("news").replaceChildren();
    $("ops").replaceChildren(el("li", { className: "mute", textContent: "Your saves and reads appear here." }));
    s = JSON.parse(raft.state());
    buildStage();
    buildGuide();
    refresh();
  }

  // ------------------------------------------------------------ drawing
  function buildStage() {
    packets.clear();
    const at = id => {
      const a = -Math.PI / 2 + (id - 1) * 2 * Math.PI / size;
      return { x: 500 + 175 * Math.cos(a), y: (size === 3 ? 235 : 215) + 145 * Math.sin(a) };
    };
    const links = svg("g", {}), discs = svg("g", {}), dots = svg("g", { id: "dots" });
    discs.append(svg("g", {}, svg("rect", { x: 38, y: 186, width: 84, height: 48, rx: 6, class: "disc" }),
      Object.assign(svg("text", { x: 80, y: 215 }), { textContent: "You" })));
    $("cards").replaceChildren();
    views = s.nodes.map(n => {
      const v = { id: n.id, ...at(n.id), links: [], shown: "" };
      v.name = svg("text", { x: v.x, y: v.y + 5, class: "name" });
      v.name.textContent = "Server " + n.id;
      v.role = svg("text", { x: v.x, y: v.y + 60, class: "role" });
      v.g = svg("g", { class: "n" }, svg("circle", { cx: v.x, cy: v.y, r: 40, class: "disc" }), v.name, v.role);
      discs.append(v.g);
      v.title = el("h3"); v.data = el("ul"); v.log = el("ul", { className: "log" });
      v.power = el("button", { type: "button", onclick: () => {
        if (s.nodes[n.id - 1].up) doCrash(n.id); else raft.restart(n.id);
        refresh();
      } });
      v.cut = el("button", { type: "button", onclick: () => { doCut(n.id, !s.nodes[n.id - 1].cutOff); refresh(); } });
      v.card = el("article", {}, v.title, el("h4", { textContent: "Data" }), v.data,
        el("h4", { textContent: "Log (● confirmed, ○ not yet)" }), v.log, el("div", { className: "btns" }, v.power, v.cut));
      $("cards").append(v.card);
      return v;
    });
    views.forEach((a, i) => views.slice(i + 1).forEach(b => {
      const line = svg("line", { x1: a.x, y1: a.y, x2: b.x, y2: b.y, class: "link" });
      links.append(line);
      a.links.push({ to: b.id, line });
    }));
    $("net").replaceChildren(links, discs, dots);
  }

  const ROLE = { LEADER: "leader", FOLLOWER: "follower", CANDIDATE: "asking for votes", PRE_CANDIDATE: "asking for votes" };

  function drawNodes() {
    for (const v of views) {
      const n = s.nodes[v.id - 1];
      for (const l of v.links) setClass(l.line, n.cutOff !== s.nodes[l.to - 1].cutOff ? "link off" : "link");
      const key = JSON.stringify(n);
      if (key === v.shown) continue;
      v.shown = key;
      const role = n.up ? ROLE[n.role] : "crashed";
      const electing = n.up && n.role.endsWith("CANDIDATE");
      setClass(v.g, "n" + (n.up ? "" : " down") + (n.role === "LEADER" ? " leader" : "") + (electing ? " electing" : "") + (n.cutOff ? " cut" : ""));
      setText(v.role, role + (n.cutOff ? ", cut off" : ""));
      setClass(v.card, "card" + (n.up ? "" : " down") + (n.role === "LEADER" ? " leader" : ""));
      v.title.replaceChildren("Server " + n.id + " ", el("span", { textContent: role + (n.up ? ", term " + n.term : "") + (n.cutOff ? ", cut off" : "") }));
      const data = Object.entries(n.data || {});
      v.data.replaceChildren(...(n.up ? data.length ? data.slice(-4).map(([k, x]) => el("li", { textContent: k + " = " + x }))
        : [el("li", { className: "mute", textContent: "empty" })] : [el("li", { className: "mute", textContent: "Memory is gone. The disk is safe." })]));
      v.log.replaceChildren(...(n.log || []).slice(-4).map(e => el("li", { className: e.committed ? "c" : "", textContent: e.text + " (term " + e.term + ")" })));
      setText(v.power, n.up ? "Crash" : "Restart");
      setText(v.cut, n.cutOff ? "Reconnect" : "Cut off");
    }
  }

  function drawPackets() {
    const live = new Set();
    for (const p of s.packets) {
      live.add(p.id);
      let c = packets.get(p.id);
      if (!c) {
        c = svg("circle", { r: p.kind === "heartbeat" ? 5 : 8, class: "pk k-" + p.kind });
        packets.set(p.id, c);
        $("dots").append(c);
      }
      const a = p.from ? views[p.from - 1] : CLIENT, b = p.to ? views[p.to - 1] : CLIENT;
      let t = Math.min(1, Math.max(0, (s.now - p.sentAt) / (p.arrivesAt - p.sentAt)));
      if (p.lost) { c.style.opacity = 1 - t; t /= 2; }          // fades out half way
      const dx = b.x - a.x, dy = b.y - a.y, d = Math.hypot(dx, dy);
      const f = (42 + t * (d - 84)) / d;                         // from edge to edge
      c.setAttribute("cx", a.x + dx * f - dy / d * 7);           // keep right, so opposite messages do not overlap
      c.setAttribute("cy", a.y + dy * f + dx / d * 7);
    }
    for (const [id, c] of packets) if (!live.has(id)) { c.remove(); packets.delete(id); }
  }

  function drawStatus() {
    const main = s.nodes.filter(n => n.up);
    const side = Math.max(main.filter(n => n.cutOff).length, main.filter(n => !n.cutOff).length);
    setText($("status"), s.leader ? `Server ${s.leader} is the leader (term ${s.nodes[s.leader - 1].term})`
      : side > majority() ? "No leader yet: electing one" : "No majority: writes wait until servers return");
    setText($("safety"), s.violation ? s.violation : `${s.eventsChecked.toLocaleString("en")} events checked, 0 safety violations`);
    setClass($("safety"), s.violation ? "bad" : "");
  }

  function drawOps() {
    const key = JSON.stringify(s.ops);
    if (!s.ops.length || key === opsShown) return;
    opsShown = key;
    $("ops").replaceChildren(...s.ops.slice(-5).reverse().map(o => {
      const what = o.read ? `Read ${o.key}` : `Save ${o.key} = ${o.value}`;
      const tries = o.attempts > 1 ? `, ${o.attempts} tries` : "";
      return el("li", {}, what + ": ", o.doneAt < 0
        ? el("span", { className: "wait", textContent: o.startedAt < 0 ? "queued" : "waiting" + tries })
        : el("span", { className: "ok", textContent: o.read ? (o.result === null ? "no such key" : o.result) : "confirmed" }),
        o.doneAt < 0 ? "" : ` in ${o.doneAt - o.startedAt} ms of cluster time${tries}`);
    }));
  }

  function drawNews() {
    for (const w of s.news) {
      if (w.id <= seenNews) continue;
      seenNews = w.id;
      $("news").prepend(el("li", { className: w.kind }, el("time", { textContent: (w.at / 1000).toFixed(2) + " s" }),
        el("span", { textContent: w.text })));
    }
    while ($("news").children.length > 200) $("news").lastChild.remove();
  }

  function refresh() {
    s = JSON.parse(raft.state());
    drawGuide(); drawNodes(); drawPackets(); drawStatus(); drawOps(); drawNews();
  }

  function frame(t) {
    // At most 100 ms per frame: a tab coming back from the background does not jump ahead.
    if (!paused) owed += Math.min(100, t - lastFrame) * speed;
    lastFrame = t;
    const ms = Math.floor(owed);
    if (ms > 0) {
      owed -= ms;
      raft.advance(ms);
      refresh();
    }
    requestAnimationFrame(frame);
  }

  // ------------------------------------------------------------ controls
  $("form").onsubmit = e => { e.preventDefault(); save($("key").value, $("value").value); refresh(); };
  $("read").onclick = () => { if ($("key").reportValidity()) { raft.get($("key").value); refresh(); } };
  $("pause").onclick = () => { paused = !paused; setText($("pause"), paused ? "Resume" : "Pause"); };
  $("speed").onchange = e => { speed = Number(e.target.value); };
  $("size").onchange = e => { size = Number(e.target.value); restartAll(); };
  $("heal").onclick = () => { heal(); refresh(); };
  $("reset").onclick = restartAll;

  $("speed").value = "0.2"; $("size").value = "3";   // browsers restore old form values on reload
  restartAll();
  requestAnimationFrame(t => { lastFrame = t; frame(t); });
})();
