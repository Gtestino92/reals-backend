---
apply: always
---

# Tests

- Automated tests live under `src/test/kotlin` (unit, service and Spring/PostgreSQL integration tests). Follow existing test patterns and fixtures.
- Run only exact affected test classes or methods with the Maven Wrapper, for example `./mvnw -Dtest=ExampleServiceTest test` (`mvnw.cmd` on Windows). Never run unfiltered `./mvnw test` or `clean` as routine validation; CI runs the complete suite.
- Cover success, rejection, temporal boundaries (before, equal, after), idempotent replay, duplicate calls, stale candidates, scheduler replay, competing transitions and unrelated behavior when relevant.
- Use the authoritative or injected test clock; no arbitrary sleeps.
- Verify native SQL/JDBC temporal scalar types with a real database integration test.
- When an endpoint must commit a lifecycle transition and then return a conflict, cross the real transaction boundary (`Propagation.NOT_SUPPORTED`, committed setup through `TransactionTemplate`, verification in a new transaction).
- Report exact commands and results. If tests were not run, say so and describe the verification performed.
