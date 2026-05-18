package com.example.abileak

import com.example.abileak.abi.AbiExclusions
import com.example.abileak.abi.ClassApiInfo
import com.example.abileak.abi.computeAbi
import java.io.File

data class LeakResult(
  /** Deps that appear in the target's public ABI but are not declared in `exports`. */
  val missingExports: Map<String, List<String>>,
  /** Warnings from index construction (e.g. missing jars). */
  val warnings: List<String>,
)

fun detectLeaks(
  targetJar: File,
  directDeps: List<String>,
  depJars: Map<String, List<File>>,
  currentExports: Set<String>,
): LeakResult {
  val warnings = mutableListOf<String>()
  val index = ClassIndex.build(depJars, warnings)

  val abi: Set<ClassApiInfo> = computeAbi(targetJar, AbiExclusions.NONE)

  // For each class in the target's public ABI, look up which dep label provides it.
  val labelToAbiClasses = mutableMapOf<String, MutableList<String>>()

  for (classApiInfo in abi) {
    for (exposedClass in classApiInfo.exposedClasses) {
      val label = index.labelFor(exposedClass) ?: continue
      labelToAbiClasses.getOrPut(label) { mutableListOf() } += exposedClass
    }
  }

  // Only report deps that are not already exported
  val missingExports = labelToAbiClasses
    .filterKeys { it !in currentExports }
    .mapValues { (_, classes) -> classes.distinct().sorted() }
    .toSortedMap()

  return LeakResult(missingExports, warnings)
}
