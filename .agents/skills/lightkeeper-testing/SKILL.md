---
name: lightkeeper-testing
description: Write, review or diagnose LightKeeper tests. Choose fixtures, assertions and focused Maven checks for JUnit, RPC, Paper/Spigot, or direct IDE and consumer launches.
---

# Testing LightKeeper

Use the relevant section of the [testing guide](../../../docs/development/testing.md) and follow a linked
test in the same module. For a review or diagnosis, keep the work within the requested scope.

1. State the observable behavior and pick the smallest test that reaches the failing path. For a startup
   problem, identify [which launch path ran](../../../docs/development/architecture.md#server-startup-and-ownership)
   before choosing a reproducer. Explicit manifests bypass automatic Maven preparation.
2. Check [fixtures and isolation](../../../docs/development/testing.md#fixtures-and-isolation) before adding
   setup code. Decide whether the test needs a value, a stopped server, a new process or a clean class session.
3. For an assertion, check the [decision register](../../../docs/assertion-coverage.md) and
   [existing matchers](../../../docs/development/testing.md#assertions-and-retries). For retries,
   re-read the observation without repeating the action.
4. For test changes, apply the [JUnit and Mockito conventions](../../../docs/development/testing.md#junit-and-mockito)
   and adapt the [focused commands](../../../docs/development/testing.md#focused-commands). Verify the intended
   selector ran. Check each backend's report for live tests.
5. Report what the evidence covers and any untested paths. For a failure, use the
   [diagnosis guide](../../../docs/development/testing.md#diagnosing-failures) to locate the first failing boundary.
