# Code Internals

This document is a guide for reading and understanding the `bazel-abi-leak` source.

## What the tool does

`bazel-abi-leak` detects **ABI leaks** in a Bazel `java_library` target. An ABI leak is when a
library's public API exposes types that come from its `deps` but are not listed in `exports`. This
matters because callers of the library transitively depend on those types at compile time, yet Bazel
does not formally expose them — so callers are relying on an undeclared transitive dependency that
could break silently if the `deps` list ever changes.

**Example:** `//foo:lib` has `deps = ["//bar:bar"]` and `exports = []`. If `Lib.java` contains
`public Bar get() { ... }`, then any caller that uses the return value of `get()` needs `bar.Bar`
at compile time but cannot see it unless `//bar:bar` is in `exports`.

## The pipeline

```
main()
  │
  ├─ BazelClient.build(label)
  │     └─ bazel build <label>   (ensures the output jar exists on disk)
  │
  ├─ BazelClient.outputFiles(label)
  │     └─ bazel cquery <label> --output=files   → List<File> (the target's jars)
  │
  ├─ BazelClient.directDeps(label)
  │     └─ bazel query 'labels("deps", <label>)' --output=label   → List<String>
  │
  ├─ BazelClient.currentExports(label)
  │     └─ bazel query 'labels("exports", <label>)' --output=label   → List<String>
  │
  ├─ for each directDep: BazelClient.outputFiles(dep)   → Map<label, List<File>>
  │
  ├─ ClassIndex.build(depJars)
  │     └─ scan each dep's jar, record: className → depLabel
  │
  ├─ computeAbi(targetJar)
  │     ├─ getBinaryAPI(jar)        → List<ClassBinarySignature>   (raw: all classes)
  │     ├─ filterOutNonPublic()     → List<ClassBinarySignature>   (public API only)
  │     └─ extractClassApiInfo()   → Set<ClassApiInfo>
  │           (for each public class: which external types appear in its public surface?)
  │
  ├─ detectLeaks(targetJar, directDeps, depJars, currentExports)
  │     ├─ for each ClassApiInfo.exposedClass: look up ClassIndex → depLabel
  │     ├─ group: depLabel → [list of exposed class names]
  │     └─ remove labels already in currentExports → LeakResult.missingExports
  │
  └─ report(label, result)
        └─ prints human-readable output with suggested exports = [...] block
```

## File map

### Main package (`com.example.abileak`)

| File | Role |
|------|------|
| `Main.kt` | Entry point, argument parsing, top-level orchestration |
| `BazelClient.kt` | Subprocess wrapper: shells out to `bazel` to build targets and resolve jars/labels |
| `ClassIndex.kt` | Scans dep jars to build a `className → depLabel` lookup table |
| `LeakDetector.kt` | Core diff logic: drives ABI analysis, intersects with ClassIndex, returns `LeakResult` |
| `Reporter.kt` | Formats `LeakResult` as human-readable text with a suggested `exports` block |

### ABI analysis package (`com.example.abileak.abi`)

| File | Role |
|------|------|
| `AbiExtractor.kt` | Everything needed to extract the public ABI from a jar: data types, ClassNode helpers, bytecode reader, public API filter, and top-level `computeAbi()` |
| `KotlinVisibilities.kt` | Reads `@kotlin.Metadata` to recover Kotlin-level visibility; provides `ClassVisibility`/`MemberVisibility` types and `ClassNode` annotation helpers |
| `AccessFlags.kt` | Wraps an ASM `int` access bitmask with named boolean properties (`isPublic`, `isFinal`, etc.) |
| `ClassNames.kt` | `canonicalize()` (`/` → `.`) and `isCoreJava()` filter |
| `AbiExclusions.kt` | Regex-based opt-in/opt-out rules for classes, annotations, and paths (only `AbiExclusions.NONE` is used in v1) |

## Where to start reading

**For the overall flow:** `Main.kt` → `LeakDetector.kt`. These two files cover the entire pipeline
without any bytecode details.

**For the Bazel integration:** `BazelClient.kt`. It is a thin wrapper around `ProcessBuilder`.
See the `queryLabels` section for the error-swallowing behaviour: an empty `deps` or `exports`
attribute causes a non-zero Bazel exit on some versions, so a response with no `ERROR` in stderr
is treated as an empty list rather than a real failure.

**For the ABI analysis:** read `AbiExtractor.kt` top to bottom — it is structured with section
headers in the order you need to understand it:
1. *Data types* — `ClassBinarySignature`, `MemberBinarySignature`, `MethodBinarySignature`, `FieldBinarySignature`
2. *ClassNode helpers* — small extension functions used by the bytecode reader
3. *Bytecode reader* — `getBinaryAPI()` and `filterOutNonPublic()`
4. *ABI extraction* — `computeAbi()`, `ClassApiInfo`, `extractClassApiInfo()`

## Key data structures

### `ClassBinarySignature`

Represents the bytecode-visible shape of a single class. Produced by `getBinaryAPI()` for every
class in the jar (public or not). Fields of interest:

| Field | Contents |
|-------|----------|
| `name` | JVM internal name, e.g. `com/example/Foo` |
| `canonicalName` | Dot-separated, e.g. `com.example.Foo` |
| `supertypes` | Superclass + interfaces (excluding `java/lang/Object`) |
| `genericTypes` | Generic type parameter descriptors from the class's JVM signature |
| `memberSignatures` | Only the members that passed `isEffectivelyPublic()` |
| `annotations` | Descriptor strings for visible annotations |
| `isEffectivelyPublic` | Combines JVM access flags with Kotlin visibility metadata |
| `isNotUsedWhenEmpty` | True for Kotlin file facades and `$DefaultImpls` — dropped if they have no members |

### `ClassApiInfo`

The output of `extractClassApiInfo()` for a single public class. It distils `ClassBinarySignature`
down to the one thing `LeakDetector` needs: the set of external class names referenced anywhere in
the class's public surface. Fields:

| Field | Contents |
|-------|----------|
| `className` | Dot-separated name of the class being analysed |
| `exposedClasses` | Every external type referenced in the public surface (sorted, JDK types removed) |

`exposedClasses` is built by scanning six different locations in the class signature (see
[ABI surface coverage](#abi-surface-coverage) below).

### `LeakResult`

The output of `detectLeaks()`.

| Field | Contents |
|-------|----------|
| `missingExports` | `Map<depLabel, List<exposedClassName>>` — deps that need to be in `exports` |
| `warnings` | Informational messages (e.g. missing jars, duplicate classes across deps) |

## How `getBinaryAPI()` works

`getBinaryAPI()` reads every `.class` entry from a jar using ASM's `ClassReader` with
`SKIP_CODE` (no method bodies — only the class structure is needed). For each `ClassNode` it:

1. Checks for a `module-info` class and extracts exported packages from it (for JPMS modules).
2. Calls `readKotlinVisibilities()` to build a name → `ClassVisibility` map from `@kotlin.Metadata`.
3. For each non-module class:
   - Builds `FieldBinarySignature` entries for each field.
   - Builds `MethodBinarySignature` entries for each method, including parameter/type annotations
     and checked exceptions.
   - Filters members by `isEffectivelyPublic()`.
   - Extracts generic type bounds from the class's JVM signature string.
   - For Kotlin `suspend` functions, also extracts the real return type (which is erased to
     `Object` at the JVM level) from the `@kotlin.Metadata` function table.
4. Returns the list sorted by class name for determinism.

## How `filterOutNonPublic()` works

Starting from the full class list produced by `getBinaryAPI()`, `filterOutNonPublic()` applies
three filters and one fixup:

1. **Inclusion/exclusion check** — respects `AbiExclusions` annotation/class/path rules.
2. **Accessibility check** (`isPublicAndAccessible`) — a class must itself be `isEffectivelyPublic`
   *and* its enclosing outer class (if it has one) must also be `isPublicAndAccessible`. This
   correctly handles `public` inner classes inside package-private outer classes.
3. **Empty-facade pruning** — Kotlin file facades (`MyFileKt`) and `$DefaultImpls` classes are
   dropped if they end up with no public members, since they contribute nothing to the ABI.
4. **Non-public base flattening** (`flattenNonPublicBases`) — if a class's immediate superclass is
   not publicly accessible, its static members are pulled up into the subclass so they're not lost.

## ABI surface coverage

`extractClassApiInfo()` collects external class references from the following locations in each
public `ClassBinarySignature`:

| Source | What is captured |
|--------|-----------------|
| `supertypes` | Direct superclass and all implemented interfaces |
| `genericTypes` (class-level) | Type parameters on the class declaration (e.g. `class Foo<T extends Bar>`) |
| `memberSignatures[*].desc` | JVM method/field descriptor — captures parameter types and return types |
| `memberSignatures[*].genericTypes` | Generic bounds on method type parameters |
| `annotations` | Annotation types on the class itself |
| `memberSignatures[*].annotations` | Annotation types on each member |
| `MethodBinarySignature.parameterAnnotations` | Annotation types on method parameters |
| `MethodBinarySignature.typeAnnotations` | Type-use annotations on method signatures |
| `MethodBinarySignature.exceptions` | Checked exception types in `throws` |

All names are canonicalized (`/` → `.`) and JDK types (`java/*`) are filtered out before the set
is returned — so `ClassIndex` lookups only ever see non-JDK external class names.

## JVM descriptor format

The pattern `L(\w[\w/$]+);` appears throughout `AbiExtractor.kt`. This is the JVM internal
encoding for object type references in method descriptors and generic signatures:

```
Ljava/util/List;   →  java.util.List
Lcom/example/Foo;  →  com.example.Foo
```

Generic signatures use a second layer — `<Lcom/example/Bar;>` — so the code first pulls out the
content between `<>` with `TYPE_REGEX`, then applies `DESC_REGEX` to each chunk to find the
actual class references.

## Kotlin-specific handling

### `internal` visibility

Kotlin `internal` members compile to `public` at the JVM level. The tool reads the
`@kotlin.Metadata` annotation embedded in each `.class` file to recover Kotlin-level visibility
and correctly exclude `internal` members from the ABI. `readKotlinVisibilities()` in
`KotlinVisibilities.kt` builds a `Map<className, ClassVisibility>` that `filterOutNonPublic()`
consults when deciding whether each member is effectively public.

### Default parameter methods

Kotlin functions with default parameters generate a synthetic `$default` companion method at the
JVM level (e.g. `foo$default(int flags, Object mask)`). `MethodBinarySignature.alternateDefaultSignature()`
maps these synthetic variants back to the real JVM signature so that Kotlin visibility metadata
(which is keyed to the real signature) can be looked up correctly, and so `$default` methods
are not double-counted as separate ABI entries.

### Suspend functions

Kotlin `suspend` functions erase the real return type to `Continuation` at the JVM level. The
tool recovers the real return type by consulting the `@kotlin.Metadata` function table, which
records it as a `KmType`. `extractClassesAsDescriptors()` walks the `KmType` tree (including
generic arguments) to collect all referenced class names so they appear in `exposedClasses`.

## `ClassIndex` and collision handling

`ClassIndex.build()` scans every jar for every direct dep and records `className → depLabel`.
If two deps provide the same class name (can happen with shading or split packages), the index
keeps the first occurrence and emits a warning. The practical consequence is that the leaked type
will be attributed to whichever dep's jar was iterated first; the warning in `LeakResult.warnings`
tells you about the ambiguity.

Inner class names are stored with `$` replaced by `.` to match the canonicalization applied to
names extracted from JVM descriptors.

## Known limitations (v1)

- **`neverlink = True` deps** — these are compile-only deps that are intentionally absent at
  runtime. The tool may advise adding them to `exports`, which would be wrong. A future version
  should skip `neverlink` deps.
- **Transitive `exports` chains** — a dep may itself re-export the leaked class via its own
  `exports`. The tool does not walk `exports` chains, so it may over-report. In practice this
  means you might get advice to export a dep that is already transitively visible to callers.
- **`kt_jvm_library` and `android_library`** — only `java_library` is supported. The Bazel
  commands and jar resolution are the same for Kotlin targets, but this is untested.
- **Multiple output jars** — if a target produces more than one jar, the tool uses only the first.
