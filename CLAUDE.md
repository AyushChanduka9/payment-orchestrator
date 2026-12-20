# CLAUDE.md

Payment orchestration engine: routes each payment across simulated gateways, fails over only after an attempt is confirmed not charged, detects and reverses double charges, and explains every routing decision.

**The source of truth is [docs/SPEC.md](docs/SPEC.md).** Read it before starting any work. If this file and the spec disagree, the spec wins.

## Working rules

1. **One phase at a time, in order** (spec, "Build phases"). At the start of each phase, propose a short plan (files, interfaces, tests) and wait for approval before writing code. Don't start a phase until the previous one meets its exit check.
2. **Tests first for failure semantics.** Write the tests before the implementation and keep them failing until the code makes them pass.
3. **Never weaken, skip or delete a failing test to make it pass.** If a test seems wrong, explain why and ask.
4. **Ask before deviating from the spec:** changing the stack, dropping a requirement, or adding a dependency not listed in it.
5. **Small, focused commits** with clear messages.

## Teaching rules

The owner must be able to explain and defend every decision in interviews.

- Record every significant choice in `docs/DECISIONS.md`: problem, options considered, choice, tradeoff accepted.
- At the end of each phase, write a plain-language explainer in `docs/learn/`: what was built, why it works, what could go wrong.
- Before implementing the hardest pieces (unknown-outcome resolution, late-success reversal, state machine guards, Thompson sampling), walk through the design with the owner in simple terms first.
- Comment code only where the reasoning is not obvious, especially concurrency and idempotency.

## Honesty rules

- **Never invent or estimate benchmark numbers.** Every number in `docs/RESULTS.md` comes from a real run with a recorded command, seed and commit.
- Report bad results too, such as a strategy that loses in a scenario.
- Only simulated gateways with invented names (Alpha, Beta, Gamma). No real providers, card data or money.

## Code conventions (short form; full list in the spec)

- Java 21 + Spring Boot 3 for core services; records for value objects; sealed interfaces for outcomes.
- Money is `long` minor units plus an explicit currency. Never `double` or `float`.
- Domain logic in `libs/core` and `libs/routing` is plain Java: no Spring, no database code.
- Every state transition and lock is explicit SQL. No JPA/Hibernate for payment state.
- Every outbound HTTP call has explicit connect and read timeouts.
- Validate all external input (Jakarta Bean Validation in Java, Zod strict in TypeScript).
- Timestamps in UTC (`Instant`); IDs are UUIDv7.
