# Test migration

The Java suite migrates JiuwenSwarm 0.2.5 behavior contracts rather than matching
the Python test count one-for-one.

- Module unit and compatibility tests live beside their production module.
- This module owns cross-module compatibility, integration, system, and golden-fixture tests.
- `mvn test` runs unit and compatibility tests.
- `mvn verify -Pintegration` runs local integration tests tagged `integration`.
- `mvn verify -Psystem-test` runs tests tagged `system-test`; each test must use an
  assumption with an actionable reason when credentials or infrastructure are absent.
- `mvn test -Pslow` selects explicitly tagged slow tests.

Python fixtures map to `@BeforeEach`, fixture objects, and `@TempDir`;
`pytest.mark.parametrize` maps to JUnit parameterized sources; async mocks return
completed or failed `CompletableFuture` values; global monkeypatching is replaced
with injected environment, clock, filesystem, or transport interfaces.
