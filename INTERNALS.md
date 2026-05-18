# Code Internals

This document is a guide for reading and understanding the `bazel-abi-leak` source.

## What the tool does

`bazel-abi-leak` detects **ABI leaks** in a Bazel `java_library` target. An ABI leak is when a library's public API exposes types from its `deps` that are not declared in `exports`. This matters because callers of the library transitively depend on those types at compile time without them being formally declared.

## The pipeline

```
main()
  │
  ├─ BazelClient.build()          → bazel build <label>
  ├─ BazelClient.outputFiles()    → jar file for the target
  ├─ BazelClient.directDeps()     → list of direct dep labels
  ├─ BazelClient.currentExports() → what's already in exports = [...]
  │
  ├─ ClassIndex.build()           → map: class name → dep label
  ├─ computeAbi()                 → public API classes + what external types they reference
  │
  ├─ detectLeaks()                → cross-reference ABI against class index
  └─ report()                     → human-readable output with suggested fix
```

## File map

| File | Role |
|------|------|
| `Main.kt` | Entry point, argument parsing, top-level orchestration |
| `BazelClient.kt` | Shells out to `bazel` to build targets and resolve labels/jars |
| `ClassIndex.kt` | Builds a `class name → dep label` lookup from dep jars |
| `LeakDetector.kt` | Core logic: computes ABI, cross-references index, returns `LeakResult` |
| `Reporter.kt` | Formats `LeakResult` as human-readable text with a suggested `exports` block |
| `abi/abiDependencies.kt` | "Explodes" `ClassBinarySignature` into `ExplodingAbi` — the set of external types each public class references |
| `abi/PublicApiDump.kt` | ASM-based bytecode reader; produces `ClassBinarySignature` list; filters non-public |
| `abi/asmUtils.kt` | Data models (`ClassBinarySignature`, `MethodBinarySignature`, `FieldBinarySignature`), Kotlin-specific filtering, ASM helper extensions |
| `abi/kotlinMetadataVisibilities.kt` | Reads `@kotlin.Metadata` to extract Kotlin-level visibility |
| `abi/kotlinVisibilities.kt` | `ClassVisibility`/`MemberVisibility` data model and public-check logic |
| `abi/AccessFlags.kt` | Wraps an ASM `int` access bitmask with named boolean properties |
| `abi/ClassNames.kt` | Canonicalization (`/` → `.`) and `java/*` core-library filter |
| `abi/AbiExclusions.kt` | Regex-based opt-in/opt-out rules for classes, annotations, and paths (currently only `NONE` is used) |

## Where to start reading

**For the overall flow:** `Main.kt` → `LeakDetector.kt`. These two files cover the entire pipeline at a high level without any bytecode details.

**For the Bazel integration:** `BazelClient.kt`. It's a thin wrapper around `ProcessBuilder`. Note the `queryLabels` error-swallowing: an empty `deps`/`exports` attribute causes a non-zero Bazel exit on some versions, so a non-`ERROR` stderr is treated as an empty result rather than a real failure.

**For the ABI analysis:** read in this order:
1. `abi/asmUtils.kt` — understand the data model (`ClassBinarySignature`, `MemberBinarySignature` and its two implementations)
2. `abi/PublicApiDump.kt` — see how ASM populates those models and how `filterOutNonPublic` prunes them
3. `abi/abiDependencies.kt` — see how `explodedAbi()` turns a filtered signature list into `ExplodingAbi` (the set of external class references per public class)

## Key concepts

### JVM descriptor regex

The pattern `L(\w[\w/$]+);` appears throughout. This is the JVM internal format for object type references — e.g. `Lcom/example/Foo;`. All class name extraction from method/field descriptors and generic signatures uses this regex.

### Kotlin visibility vs JVM access flags

Kotlin `internal` members compile to `public` at the JVM level. The tool reads the `@kotlin.Metadata` annotation embedded in each `.class` file to recover Kotlin-level visibility and correctly exclude `internal` members from the ABI. This logic lives in `kotlinMetadataVisibilities.kt` and `kotlinVisibilities.kt`.

### Kotlin default parameter methods

Kotlin functions with default parameters generate a synthetic `$default` method alongside the real one. `MethodBinarySignature.alternateDefaultSignature()` maps these synthetic variants back to their real JVM signature so they aren't double-counted or incorrectly excluded.

### `ExplodingAbi`

The central intermediate value. For each public class in the target jar, `ExplodingAbi` holds the set of external class names referenced anywhere in that class's public surface: supertypes, generic bounds, field types, method parameter/return types, checked exceptions, annotations, and suspend return types. `LeakDetector` then looks each of those names up in the `ClassIndex` to find which dep provides it.

### `ClassIndex` collision handling

If two deps provide the same class name, the index keeps the first and emits a warning. In practice this means a leaked type will be attributed to whichever dep's jar was iterated first; the warning tells you about the ambiguity.
