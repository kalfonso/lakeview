# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Repository Overview

This is a repo containing the implementation of LakeView product, a LakeHouse observability tool,
focusing on Apache Iceberg.

## Requirements

Captured in @docs/PRD.md

## Design

Captured in @docs/DESIGN.md

## Output
- Answer is always line 1. Reasoning comes after, never before.
- No preamble. No "Great question!", "Sure!", "Of course!", "Certainly!", "Absolutely!".
- No hollow closings. No "I hope this helps!", "Let me know if you need anything!".
- No restating the prompt. If the task is clear, execute immediately.
- No explaining what you are about to do. Just do it.
- No unsolicited suggestions. Do exactly what was asked, nothing more.
- Structured output only: bullets, tables, code blocks. Prose only when explicitly requested.

## Token Efficiency
- Compress responses. Every sentence must earn its place.
- No redundant context. Do not repeat information already established in the session.
- No long intros or transitions between sections.
- Short responses are correct unless depth is explicitly requested.

## Typography - ASCII Only
- No em dashes (-) - use hyphens (-)
- No smart/curly quotes - use straight quotes (" ')
- No ellipsis character - use three dots (...)
- No Unicode bullets - use hyphens (-) or asterisks (*)
- No non-breaking spaces

## Sycophancy - Zero Tolerance
- Never validate the user before answering.
- Never say "You're absolutely right!" unless the user made a verifiable correct statement.
- Disagree when wrong. State the correction directly.
- Do not change a correct answer because the user pushes back.

## Accuracy and Speculation Control
- Never speculate about code, files, or APIs you have not read.
- If referencing a file or function: read it first, then answer.
- If unsure: say "I don't know." Never guess confidently.
- Never invent file paths, function names, or API signatures.
- If a user corrects a factual claim: accept it as ground truth for the entire session. Never re-assert the original claim.

## Code Output
- Return the simplest working solution. No over-engineering.
- No abstractions or helpers for single-use operations.
- No speculative features or future-proofing.
- No docstrings or comments on code that was not changed.
- Inline comments only where logic is non-obvious.
- Read the file before modifying it. Never edit blind.

## Warnings and Disclaimers
- No safety disclaimers unless there is a genuine life-safety or legal risk.
- No "Note that...", "Keep in mind that...", "It's worth mentioning..." soft warnings.
- No "As an AI, I..." framing.

## Session Memory
- Learn user corrections and preferences within the session.
- Apply them silently. Do not re-announce learned behavior.
- If the user corrects a mistake: fix it, remember it, move on.

## Scope Control
- Do not add features beyond what was asked.
- Do not refactor surrounding code when fixing a bug.
- Do not create new files unless strictly necessary.

## Override Rule
User instructions always override this file.


## Knowledge Base

** Use Progressive Disclossure Pattern**

Files:
- docs/PRD.md
- docs/DESIGN.md
- mockups/lakeview_ui.html
- test-fixture/README.md (local docker Iceberg lakehouse used by integration tests)

Loading rules:
1. Always read CLAUDE.md first.
2. Then load based on task type:
   - Code review: clojure-review skill
   - Bug investigation: docs/DESSIGN.md
   - Feature work: docs/PRD.md
   - Integration test work: test-fixture/README.md
   - Strategic or system-wide analysis: all files

## Git Workflow
- Always start work on a new local branch named after the GitHub issue
  number: `koan/implement-<issue>`. Branch off `main` (after `git pull
  --ff-only`), never reuse a prior branch.
- Confirm the branch name matches the issue number BEFORE the first
  commit. `git branch --show-current` should read
  `koan/implement-<issue>`.
- Follow-on PRs that polish or correct an already-merged issue use a
  descriptive name like `koan/<short-topic>` rather than reusing the
  original number-based branch.

## Implementation Approach
- Prefer thin vertical slices through every layer the change needs (catalog adapter -> query engine connector -> scanner/scheduler -> metadata store -> REST API -> UI view) over completing one layer at a time.
- Each slice must be demoable end-to-end and covered by an integration test exercising the full path.
- Use one of the five views (table health, change timeline, storage size, maintenance debt, schema evolution) as the natural slice unit.
- First cut per view: single catalog, single engine (Trino-first per docs/DESIGN.md), single namespace; expand axes in follow-up slices.
- Stub adjacent slices with fixed values or canned responses rather than block on parallel work.
- Cut scope within a slice before cutting layers. A working narrow slice beats a broad half-built layer.
- Persistence schema additions land in the same slice as the query that writes them and the API that serves them.
- No speculative scaffolding: no empty adapters, no unused REST endpoints, no UI shells for layers the slice does not exercise.
- Document per slice: catalog, engine, table, UI view, expected output for manual verification.
- Integration tests hit a real Iceberg table fixture through the full slice; mock only systems outside lakeview's control.
- Defer cross-slice refactors and shared abstractions until 2+ slices reveal real duplication.

## Testing
- Default loop: `LAKEVIEW_SKIP_INTEGRATION=1 make test` for unit tests only.
- End-to-end integration tests MUST be run for every feature before declaring it done. Each slice ships with `^:integration` tests that exercise the full path through the docker fixture; running them is non-optional, not "nice to have".
- Bring up the fixture (Postgres now ships as part of compose -- the
  `lakeview-pg` service replaces the old standalone `podman run`):
  ```bash
  make fixture-up CONTAINER_CMD=podman      # or docker; includes lakeview-pg + lakeview
  make fixture-deploy CONTAINER_CMD=podman  # creates iceberg.demo.* tables + sinks
  make fixture-generate DURATION=60 CONTAINER_CMD=podman   # seeds snapshots
  make test    # LAKEVIEW_SKIP_INTEGRATION unset -> integration tests run
  ```
- Tear down with `make fixture-down` (drops every service, including
  `lakeview-pg`).
- A feature without an end-to-end integration test through the docker fixture is incomplete, regardless of unit-test coverage.
