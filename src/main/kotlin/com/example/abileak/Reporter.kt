package com.example.abileak

internal fun report(label: String, result: LeakResult): String = buildString {
  appendLine(label)
  appendLine()

  if (result.warnings.isNotEmpty()) {
    appendLine("  Warnings:")
    for (w in result.warnings) appendLine("    $w")
    appendLine()
  }

  if (result.missingExports.isEmpty()) {
    appendLine("  No ABI leaks detected. `exports` is correct.")
    return@buildString
  }

  appendLine("  ABI leaks not declared in `exports`:")
  for ((depLabel, classes) in result.missingExports) {
    val examples = classes.take(3).joinToString(", ")
    val suffix = if (classes.size > 3) " (and ${classes.size - 3} more)" else ""
    appendLine("    $depLabel")
    appendLine("      via: $examples$suffix")
  }

  appendLine()
  appendLine("  Suggested fix: add to exports = [")
  for (depLabel in result.missingExports.keys) {
    appendLine("      \"$depLabel\",")
  }
  appendLine("  ]")
}
