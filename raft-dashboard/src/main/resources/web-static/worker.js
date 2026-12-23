// Online dashboard (DESIGN.md P2): one background thread running the project's Java, compiled to JavaScript.
'use strict';
importScripts('../raft.js');

// {fn, calls: [[args], ...]} -> {rows: [...]} or {error}
onmessage = e => {
  try {
    postMessage({ rows: e.data.calls.map(args => JSON.parse(self[e.data.fn](...args))) });
  } catch (err) {
    postMessage({ error: String(err && err.message || err) });
  }
};
