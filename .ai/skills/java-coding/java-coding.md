# Skill: Java Coding Standards

> Baseline Java coding standards for all implementation agents generating code in this project. Read and apply these rules before writing any Java source file.

---

## 1. Naming Conventions

| Element | Convention | Example |
|---------|-----------|---------|
| Packages | `com.soliscode.simulator.{module}` (all lowercase) | `com.soliscode.simulator.api`, `com.soliscode.simulator.session` |
| Modules | `simulator-{name}` | `simulator-api`, `simulator-session` |
| Classes | PascalCase, no abbreviations | `ClobMatchingEngine`, `OrderContextStore` |
| Interfaces | PascalCase, no `I` prefix, no `Impl` suffix on implementations | `MatchingEngine`, `Transport<C,E>` |
| Enums | PascalCase class, UPPER_SNAKE_CASE values | `Side.BUY`, `ExecType.PARTIAL_FILL` |
| Constants | UPPER_SNAKE_CASE | `METADATA_LENGTH`, `MAX_POOL_SIZE` |
| Methods | camelCase | `submitOrder()`, `checkTriggers()` |
| Parameters | camelCase | `orderId`, `instrumentId` |
| Test classes | `{ClassName}Test` | `ClobMatchingEngineTest` |

## 2. File and Class Structure

- **One top-level class per file.** File name matches the class name exactly.
- **No wildcard imports.** Always use explicit imports.
- **Import ordering** — enforced by checkstyle (`config/checkstyle/checkstyle.xml`). Violations fail the build.
  - **Non-static imports first**, grouped in this exact order with a blank line between groups:
    1. `java.*`
    2. `javax.*`
    3. `jakarta.*`
    4. `net.*`
    5. `org.*`
    6. `com.*`
    7. `quickfix.*`
  - **Static imports go at the BOTTOM** of the import block, separated from the non-static imports by a blank line. Within the static block, same group order applies.
  - Alphabetical within each group.
  - Example:
    ```java
    import java.time.Duration;
    import java.util.List;

    import org.junit.jupiter.api.BeforeEach;
    import org.junit.jupiter.api.Test;

    import com.soliscode.market.api.AdminCommand;
    import com.soliscode.market.api.AdminResponse;

    import static org.assertj.core.api.Assertions.assertThat;
    ```
  - **Common mistake:** placing `import static ...` at the top of the import block (above `import org....`). Checkstyle rejects this with `Wrong order for 'X' import. [ImportOrder]`.
- **Line length:** 120 characters maximum.
- **Indentation:** 4 spaces. No tabs.
- **Braces:** Required for all control flow blocks, even single-line `if`/`else`/`for`/`while`.

## 3. Annotation Confinement

Spring and framework annotations are confined to `market-app` only. All other modules are annotation-free.

| Rule | Detail |
|------|--------|
| `@Component`, `@Service`, `@Bean`, `@Autowired`, `@Configuration`, `@Scheduled` | Only in `com.soliscode.market.app` package |
| `@RestController` | Exception: `AdminRestController` in `market-admin` |
| `javax.inject.*`, `jakarta.inject.*` | Prohibited in all modules except `market-app` |
| Domain modules (`market-session`, `market-matching`, `market-rfq`, etc.) | Must compile with zero Spring/framework imports |


## 4. Error Handling

- **Never swallow exceptions silently.** Empty catch blocks are prohibited (unless documented with a comment explaining why).
- **No `System.out.println` or `System.err.println`.** Use structured logging (Log4j2).
- **No `Thread.sleep` in production code.** Use timers, scheduled executors, or event-driven approaches.
- **Fail fast at startup.** 

## 5. Code Quality Rules

- **No unused imports.** Remove any import not referenced in the file.
- **No `@SuppressWarnings` without justification.** If suppressing a warning, add a comment explaining why.
- **Prefer `final` for local variables and parameters** that are not reassigned.
- **Use records** for immutable value types (e.g., `TradeRecord`, `InjectionResult`).
- **Use sealed interfaces** where the set of implementations is closed and known.
- **Enum fields:** Include numeric wire values where applicable (e.g., `NEW_ORDER(1)`), with a `value()` accessor and a static `fromValue(int)` lookup method.

## 6. Test Conventions

- Test class name: `{ClassName}Test` in the same package under `src/test/java/`.
- Use JUnit 5 (`@Test`, `@BeforeEach`, `@ParameterizedTest`).
- Assertion library: AssertJ (`assertThat(...)`).
- Test method naming: `shouldDoSomething_whenCondition` pattern.
- No `Thread.sleep` in tests — use `Awaitility` or `CountDownLatch` for async assertions.
- Each test should be independent and not rely on execution order.

## 10. Module Dependency Rules

No circular dependencies. No module may reference a module from a higher tier.

## 12. NullAway (ErrorProne) Nullability Rules

NullAway runs on every module that has a `.errorprone` marker file at its root. It treats every unannotated reference type as `@NonNull` — adding `@Nullable` is an explicit opt-out, not an opt-in. Use `org.jspecify.annotations.Nullable` (already on the compile classpath via `market-api`).

### When to annotate `@Nullable`

| Situation | Fix |
|-----------|-----|
| Field that starts `null` and is assigned later (e.g., lazy-init, volatile cached ref, lifecycle-injected) | Annotate the field: `private volatile @Nullable SocketInitiator initiator;` |
| Method that legitimately returns `null` (e.g., "find or null" methods) | Annotate the return type: `public @Nullable Message awaitMessageOrNull(...)` |
| Optional builder field not set in the constructor | Annotate the field: `private @Nullable BigDecimal price;` |
| `@BeforeAll` / `@BeforeEach` / JUnit `@TempDir` static field | See dedicated rule below |

### When NOT to annotate `@Nullable` — use a default initializer instead

If a field is logically required (always set before use) but NullAway cannot prove it, initialize it at the declaration site rather than lying to NullAway by making it `@Nullable`:

```java
// BAD — marking required builder fields @Nullable forces .doubleValue() dereferences
//       to be null-checked even though callers are always expected to set them.
private @Nullable BigDecimal quantity;

// GOOD — default value satisfies NullAway; setup/builder methods overwrite it.
private BigDecimal quantity = BigDecimal.ZERO;
private String clOrdId = "";
```

The same applies to JMH `@State` benchmark fields initialized in `@Setup(Level.Trial)` — copy the initializer expression to the declaration so NullAway sees a non-null value.

### JUnit lifecycle fields (`@TempDir`, `@BeforeAll`)

NullAway does not understand JUnit 5 lifecycle ordering. For a `@TempDir` static field, add a placeholder initializer that JUnit will overwrite before any test runs:

```java
@TempDir
protected static Path persistenceDir = Path.of(System.getProperty("java.io.tmpdir"));
```

For `@BeforeAll`-initialized static fields in test base classes (e.g., shared FIX clients), annotate them `@Nullable` (they genuinely start null) and unwrap with `Objects.requireNonNull` when assigning to the `@NonNull` instance field in `@BeforeEach`:

```java
// In SharedClients inner class
static volatile @Nullable FixTestClient orderEntryClient;

// In @BeforeEach
this.orderEntryClient = Objects.requireNonNull(SharedClients.orderEntryClient);
```

### Bridging `@Nullable` → `@NonNull`

When you hold a `@Nullable` reference that is guaranteed non-null at a specific point (e.g., after a null-guarding `if` block that initializes it), use `Objects.requireNonNull` to inform NullAway and enforce the invariant at runtime:

```java
this.context = Objects.requireNonNull(cachedContext);
return Objects.requireNonNull(primaryContext);
```

Never use `@SuppressWarnings("NullAway")` — fix the actual nullability contract.

### Annotation placement

`@Nullable` must appear immediately before the type token, not before modifiers:

```java
private volatile @Nullable SessionID sessionId;    // correct
public @Nullable Message awaitMessageOrNull(...) { // correct — before return type
@Nullable private SessionID sessionId;              // wrong — before modifier
```

### Import ordering

`org.jspecify.annotations.Nullable` belongs in the `org.*` import group. Alphabetically, `jspecify` sorts before `junit` and `springframework`, so it goes first in that group:

```java
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.context.ConfigurableApplicationContext;
```

## 11. Low-Latency Reference Documents

Detailed low-latency design patterns, threading models, and JVM optimization guides are available in [references/](references/) within this skill:

| File | Contents |
|------|----------|
| [tactics.md](references/tactics.md) | Allocation-free design, object pooling, flyweights, pre-allocation, data structure selection, mechanical sympathy |
| [threading-and-queues.md](references/threading-and-queues.md) | Threading models, lock-free queues, backpressure, busy-wait vs. park, thread affinity, producer-consumer patterns |
| [jvm-optimization.md](references/jvm-optimization.md) | JIT compilation patterns, GC tuning, off-heap memory, cache-line awareness, escape analysis, benchmarking |
