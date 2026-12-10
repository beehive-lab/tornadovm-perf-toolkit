# Expected results (golden data)

The `expected.json` files here (and in `app/src/test/resources/parity`) hold the results the tests
expect on recorded inputs: findings, Compare and before/after on recorded sessions (`advisor`),
sweeps (`sweeps`), the session view's correlation (`correlation`), the command line's help, errors
and JSON (`app/.../cli`), and the parsers of vendor tools and apps (`vendor`, `apps`). `compat.json`
holds the compatibility matrix's answer for each tool, target and system. The recorded
sessions are named after what they show (`advisor/sessions/heavy`, `sweeps/sessions/crossover-128-…`).

They were first written by the retired Python edition (before `868faff`); since then the tests
update them on request (below).

## When behaviour changes on purpose

```bash
cd java
mvn test -Dtornado.perf.updateFixtures=true    # the tests record what the code now gives
git diff                                       # review: only the values that changed
mvn test                                       # and the tests pass again
```

Commit the code change and the updated expected results together, and say in the message why the
results changed. The advisor, sweep, correlation, command-line and compatibility tests support this (the last also
rewrites `docs/COMPATIBILITY.md`) (`Golden` in
`core/src/test/java`); `GoldenTest` keeps every `expected.json` and `compat.json` in the format it writes, so an
update never reformats a file. A test that changes behaviour by accident fails with the place and
both values, e.g. `plain.runs[0].findings[0].title ==> expected: <...> but was: <...>`.

Tests work on copies of the recorded sessions (`Golden.copyTree`), never on these folders.
