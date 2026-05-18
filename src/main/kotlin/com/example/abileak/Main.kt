package com.example.abileak

import java.io.File

fun main(args: Array<String>) {
  val parsed = parseArgs(args)
  if (parsed == null) {
    System.err.println(
      """
      Usage: bazel-abi-leak <label> [--workspace <path>] [--bazel <cmd>]

        <label>               Bazel label of the java_library to analyse (e.g. //foo:lib)
        --workspace <path>    Path to the Bazel workspace root (default: current directory)
        --bazel <cmd>         Bazel binary to use (default: bazel)
      """.trimIndent()
    )
    System.exit(1)
    return
  }

  val (label, workspace, bazelBin) = parsed
  val client = BazelClient(workspace, bazelBin)

  System.err.println("Building $label...")
  client.build(label)

  System.err.println("Resolving target jar...")
  val targetJars = client.outputFiles(label).filter { it.extension == "jar" }
  if (targetJars.isEmpty()) {
    System.err.println("No jar output found for $label")
    System.exit(1)
    return
  }
  val targetJar = targetJars.first()

  System.err.println("Resolving direct deps...")
  val directDeps = client.directDeps(label)

  System.err.println("Resolving exports...")
  val currentExports = client.currentExports(label).toSet()

  System.err.println("Building class index for ${directDeps.size} deps...")
  val depJars = directDeps.associateWith { dep ->
    client.outputFiles(dep).filter { it.extension == "jar" }
  }

  System.err.println("Analysing ABI...")
  val result = detectLeaks(targetJar, directDeps, depJars, currentExports)

  println(report(label, result))
}

private data class ParsedArgs(val label: String, val workspace: File, val bazelBin: String)

private fun parseArgs(args: Array<String>): ParsedArgs? {
  if (args.isEmpty()) return null
  val label = args[0]
  var workspace = File(".")
  var bazelBin = "bazel"
  var i = 1
  while (i < args.size) {
    val flag = args[i]
    val value = args.getOrNull(i + 1)
    when (flag) {
      "--workspace" -> { workspace = File(value ?: return null); i += 2 }
      "--bazel"     -> { bazelBin = value ?: return null; i += 2 }
      else          -> { System.err.println("Unknown argument: $flag"); return null }
    }
  }
  return ParsedArgs(label, workspace, bazelBin)
}
