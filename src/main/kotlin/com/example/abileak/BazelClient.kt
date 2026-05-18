package com.example.abileak

import java.io.File

/** Shells out to the `bazel` binary to resolve labels and build outputs. */
internal class BazelClient(
  private val workspace: File,
  private val bazelBin: String = "bazel",
) {

  /** Runs `bazel build <label>` to ensure the target's output jar exists. */
  fun build(label: String) {
    exec("build", label)
  }

  /** Returns the output file(s) for [label] via `cquery --output=files`. */
  fun outputFiles(label: String): List<File> {
    val output = exec("cquery", label, "--output=files")
    return output.lines()
      .map { it.trim() }
      .filter { it.isNotEmpty() }
      .map { File(workspace, it) }
  }

  /** Returns the labels listed in `deps` of [label] (direct only, not transitive). */
  fun directDeps(label: String): List<String> {
    return queryLabels("deps", label)
  }

  /** Returns the labels listed in `exports` of [label]. */
  fun currentExports(label: String): List<String> {
    return queryLabels("exports", label)
  }

  private fun queryLabels(attr: String, label: String): List<String> {
    return try {
      val output = exec("query", "labels(\"$attr\", $label)", "--output=label")
      output.lines()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    } catch (e: BazelException) {
      // Empty attribute returns a non-zero exit on some versions — treat as empty.
      if ("ERROR" !in e.stderr) emptyList()
      else throw e
    }
  }

  private fun exec(vararg args: String): String {
    val cmd = listOf(bazelBin) + args.toList()
    val proc = ProcessBuilder(cmd)
      .directory(workspace)
      .redirectErrorStream(false)
      .start()

    val stdout = proc.inputStream.bufferedReader().readText()
    val stderr = proc.errorStream.bufferedReader().readText()
    val exit = proc.waitFor()

    if (exit != 0) throw BazelException(cmd.joinToString(" "), exit, stderr)
    return stdout.trim()
  }
}

internal class BazelException(
  val command: String,
  val exitCode: Int,
  val stderr: String,
) : RuntimeException("bazel command failed (exit $exitCode): $command\n$stderr")
