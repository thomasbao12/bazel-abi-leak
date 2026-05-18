package com.example.abileak.abi

/** Minimal no-op exclusions for v1. */
internal data class AbiExclusions(
  val annotationExclusions: Set<String> = emptySet(),
  val classExclusions: Set<String> = emptySet(),
  val pathExclusions: Set<String> = emptySet(),
) {
  private val annotationRegexes = annotationExclusions.map(String::toRegex)
  private val classRegexes = classExclusions.map(String::toRegex)

  fun includeAll(): Boolean = annotationExclusions.isEmpty() && classExclusions.isEmpty() && pathExclusions.isEmpty()

  fun excludesAnnotation(descriptor: String): Boolean = annotationRegexes.any { it.containsMatchIn(descriptor) }

  fun excludesClass(fqcn: String): Boolean = classRegexes.any { it.containsMatchIn(fqcn) }

  fun excludesPath(path: String): Boolean = pathExclusions.any { path.contains(it) }

  // No include-overrides in v1
  fun includesClass(fqcn: String): Boolean = false
  fun includesAnnotation(descriptor: String): Boolean = false

  companion object {
    val NONE = AbiExclusions()
  }
}
