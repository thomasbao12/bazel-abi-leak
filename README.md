# bazel-abi-leak

Detects when a `java_library` target leaks a direct dependency into its public ABI without declaring it in `exports`.

In Bazel, if your `java_library` exposes a type from one of its `deps` in a public method signature, supertype, or field, downstream consumers can only see that type if the dep is listed in `exports`. This tool finds those leaks and tells you what to add.

## Usage

```sh
bazel run //:bazel_abi_leak -- //your/target:lib [--workspace /path/to/ws] [--bazel bazel]
```

Example output:

```
//foo:lib

  ABI leaks not declared in `exports`:
    //bar:bar
      via: bar.Bar

  Suggested fix: add to exports = [
      "//bar:bar",
  ]
```

## Build

Requires Bazel 7+ and a JDK 21.

```sh
bazel build //:bazel_abi_leak
bazel test //:tests
```

## How it works

1. Runs `bazel build` on the target to ensure outputs are up to date.
2. Resolves the target's output jar and direct `deps` via `bazel cquery --output=files`.
3. Builds a class-name → label index by scanning each dep's jar.
4. Computes the target's public ABI by scanning its own jar for types referenced in public method signatures, supertypes, field types, generic parameters, and annotations on public members.
5. Intersects the ABI class references against the dep index to find leaking labels.
6. Diffs against the current `exports` list and reports what's missing.

## Scope (v1)

- `java_library` targets only
- Report-only (no BUILD file edits)
- `neverlink = True` deps may appear in results (v2 will filter them)
- Transitive `exports` chains are not walked — a dep that re-exports the leaked class may still be reported

## Acknowledgements

The ABI bytecode extraction logic (`src/main/kotlin/com/example/abileak/abi/`) is derived from
[dependency-analysis-gradle-plugin](https://github.com/autonomousapps/dependency-analysis-gradle-plugin)
by Tony Robalik, used under the Apache License 2.0.

## License

Apache License 2.0 — see [LICENSE](LICENSE).
