# References

Third-party material kept here for reference while reading [`EXPLANATION.pdf`](../EXPLANATION.pdf) and the
code. It is **not** part of this project's own work, and its authors keep all credit for it.

## The Raft paper

| | |
|---|---|
| **File** | [`raft-paper-ongaro-ousterhout-2014.pdf`](raft-paper-ongaro-ousterhout-2014.pdf) |
| **Title** | *In Search of an Understandable Consensus Algorithm (Extended Version)* |
| **Authors** | Diego Ongaro and John Ousterhout, Stanford University |
| **Year** | 2014 |
| **Source** | <https://raft.github.io/raft.pdf>, downloaded 2026-11-29 |
| **SHA-256** | `5a5c679b6a7c88007faeff8c3eef19a77e9e5caa8bd7390922584fe8ecf0ce1f` |
| **License** | [Creative Commons Attribution 3.0 Unported (CC BY 3.0)](https://creativecommons.org/licenses/by/3.0/), as stated on [raft.github.io](https://raft.github.io/), which publishes the paper |
| **Changes** | None. The file is the original, byte for byte (same SHA-256 as the source); only the file name was changed |

A shorter version of this paper appeared in the *Proceedings of the 2014 USENIX Annual Technical Conference
(USENIX ATC '14)*, where it received a Best Paper Award:
<https://www.usenix.org/conference/atc14/technical-sessions/presentation/ongaro>.

**How to cite it:**

> Diego Ongaro and John Ousterhout. *In Search of an Understandable Consensus Algorithm (Extended Version).*
> Stanford University, 2014. <https://raft.github.io/raft.pdf>

## Where this project uses it

The paper's sections and figures are cited throughout the code's Javadoc and the docs, for example
"Figure 2" (the protocol summary), "§5.4.2 / Figure 8" (the commit rule) and "§7 / Figure 13"
(snapshots). Sections marked "thesis" refer to Diego Ongaro's PhD dissertation, *Consensus: Bridging Theory
and Practice* (Stanford University, 2014), which is not included here:
<https://github.com/ongardie/dissertation>.

The Raft KV Store project is an independent implementation and is not affiliated with or endorsed by the
authors.
