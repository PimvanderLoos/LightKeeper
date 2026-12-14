# LightKeeper documentation

- [Hosted website and its sources](https://github.com/PimvanderLoos/LightKeeper/tree/gh_pages): HTML guides and assets live exclusively on `gh_pages`.
- [Publishing and validation](../.github/scripts/README.md): versioned Javadocs, local previews, and branch-based Pages builds.
- [Documentation maintenance policy](../CONTRIBUTING.md): link code changes to a companion website PR targeting `gh_pages`.

- [Usage reference](usage-reference.md) covers the modules, lifecycle and test API.
- [IDE test setup](ide-testing.md) explains how JUnit prepares current artifacts through Maven.
- [Consumer validation](consumer-validation.md) maps consumer behavior to executable examples and acceptance checks.
- [Assertion coverage and decisions](assertion-coverage.md): existing assertions, recommended additions, explicit
  exclusions, observation gaps, and implementation priorities across the public API.

Public API changes must update the assertion coverage register in the same PR. Record an explicit decision even when
ordinary AssertJ assertions suffice or no custom assertion should be added. See the register's maintenance steps.

## Developing LightKeeper

- [Architecture](development/architecture.md) maps tasks to owners, helpers and implementation examples.
- [Testing](development/testing.md) covers test selection, fixtures, assertions and focused Maven commands.
- [Java conventions](development/java-conventions.md) records the project's review and formatting preferences.
