package com.example.abileak

import java.io.File
import java.util.jar.JarFile

/**
 * Builds a map from class name (dot-separated, e.g. `com.example.Foo`) to the Bazel label that provides it.
 * Used to resolve which dep a leaked ABI class comes from.
 */
internal class ClassIndex private constructor(
  private val classToLabel: Map<String, String>,
) {

  /** Returns the label that provides [className], or null if not found in any direct dep. */
  fun labelFor(className: String): String? = classToLabel[className]

  companion object {
    fun build(depJars: Map<String, List<File>>, warnings: MutableList<String> = mutableListOf()): ClassIndex {
      val index = mutableMapOf<String, String>()

      for ((label, jars) in depJars) {
        for (jar in jars) {
          if (!jar.exists()) {
            warnings += "jar not found for $label: ${jar.path}"
            continue
          }
          JarFile(jar).use { zf ->
            zf.entries().asSequence()
              .filter { !it.isDirectory && it.name.endsWith(".class") && !it.name.startsWith("META-INF/") }
              .forEach { entry ->
                val className = entry.name.removeSuffix(".class").replace('/', '.').replace('$', '.')
                if (className !in index) {
                  index[className] = label
                } else if (index[className] != label) {
                  warnings += "class $className provided by both ${index[className]} and $label; keeping first"
                }
              }
          }
        }
      }

      return ClassIndex(index)
    }
  }
}
