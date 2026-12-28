# Java conventions

Apply review feedback throughout the changed code. Leave unrelated formatting alone. When older examples disagree,
follow these conventions for new code. See [testing](testing.md) for JUnit and Mockito practices.

## Static analysis

Three automated gates enforce Java quality in CI:

- **Checkstyle** — rules in [checkstyle.xml](../../coderules/checkstyle.xml), with suppressions in
  [checkstyle-suppressions.xml](../../coderules/checkstyle-suppressions.xml) and
  [checkstyle-file-suppressions.xml](../../coderules/checkstyle-file-suppressions.xml). Runs in `verify`.
- **PMD** — ruleset in [pmd-ruleset.xml](../../coderules/pmd-ruleset.xml). Runs in `verify`.
- **ErrorProne and NullAway** — enabled with `-Perrorprone` in [pom.xml](../../pom.xml). NullAway checks
  `nl.pim16aap2` packages using JSpecify `@Nullable`; suppress with `@SuppressWarnings("NullAway")` only when
  flow analysis cannot prove non-nullness.

See [focused commands](testing.md#focused-commands) to run these gates on a single module without the full pipeline.

## Design and naming

- Document classes, fields and public methods. Give each package a `package-info.java` summary covering its purpose,
  where to start reading and an example when useful. Preserve nullness annotations.
- Keep responsibilities focused. Aim for fewer than 400 lines per production class where practical. Test classes
  are exempt. Extract code when responsibilities diverge or callers share behavior.
- Use `*Handle` for live objects, `*Snapshot` for frozen observations and `*Spec` for immutable inputs.
  Pair `I*Builder` with `Default*Builder`. Agent handlers use `*Actions`, Maven goals `*Mojo` and provisioning
  backends `*Provider`.
- Validate caller inputs at the public boundary. Use `IllegalArgumentException` for invalid arguments and
  `IllegalStateException` for runtime or lifecycle failures. Preserve established exceptions and nullable contracts.
- Log once at the boundary responsible for a transition or failure. Include the action, relevant identifiers,
  paths and protocol versions. Keep authentication tokens and sensitive inputs out of diagnostics.

## Javadoc and layout

- In assertion base classes use `S` for the self type and `A` for the actual subject throughout bounds, return types
  and Javadocs. Explain those meanings in the type parameter descriptions.
- Put each `@param` and `@throws` description on the next line, four spaces beyond the leading `* `. Keep the name
  or exception type beside the tag. Include generic parameters and record components.
- Keep `(` on the opening line of a multiline call or declaration. Indent arguments or parameters one level,
  usually one per line. Close standalone calls with `);` and declarations with `)` on their own lines.
  Keep key/value pairs together in `Map.of`. Nested fixtures can finish together with `)));` on the inner line.
  A lambda argument can have its own line even if the call fits.
- Keep short, readable chains inline, including assignments and lambda bodies such as
  `() -> selected.asString().isEqualTo("dirt")`. Split longer chains one operation per line. Keep instance
  builder and stream creation together, e.g. `framework.bots().builder()` or `player.chatComponents().stream()`.
  Static factories can split after `IntStream` before `.range(...)`.
- Format comparable assertions consistently. Separate independent multiline assertions with a blank line.
  Parallel one-line assertions can stay adjacent. Use blank lines between validation, observation, computation
  and results, and between result assertions and Mockito interaction checks.

## Control flow and comments

- Use Allman braces for every control-flow body, including a single statement. Put both braces on their own lines.
- Leave `&&` and `||` at the end of the preceding line. Keep short predicates intact, e.g.
  `!click.path("action").asString().isBlank()`.
- Parenthesize compound ternary branches when grouping helps, e.g. `context.isEmpty() ? field : (context + "." + field)`.
- Put suppression explanations on their own line after the annotation, indented one extra level.

  ```java
  @Test
  @SuppressWarnings("NullAway")
      // Deliberately tests the non-null input boundary.
  void plugin_shouldRejectNullNameBeforeLookup()
  ```

## Imports and nullability

- Sort normal imports within the existing groups. Keep static imports separate. In tests prefer wildcard static
  imports for AssertJ `Assertions`, Mockito `Mockito` and `ArgumentMatchers`, even for one helper.
  When combining AssertJ's wildcard with custom assertions, explicitly import
  `LightkeeperAssertions.assertThat` statically and call `assertThat(...)` unqualified.
- Express nullability on fields, parameters, return types and type arguments. Let flow analysis handle locals.
  A nullable initializer alone does not justify broadening a method's contract.
- Choose `getKeyOrNull()` when absence should yield no match and `getKeyOrThrow()` when a registered key is required.
  Avoid deprecated `getKey()`. A named helper can simplify a nested lookup.
- Keep semantic changes separate from formatting. For example, `MenuItemSnapshot.matchesMaterial(null)` returns
  false. Preserve that behavior without extending it to unrelated APIs.
