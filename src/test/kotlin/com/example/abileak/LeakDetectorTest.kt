package com.example.abileak

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URI
import javax.tools.DiagnosticCollector
import javax.tools.JavaFileObject
import javax.tools.ToolProvider

/**
 * Tests for [detectLeaks] using in-memory compiled Java sources so no `bazel` binary is needed.
 */
class LeakDetectorTest {

  @TempDir
  lateinit var tmp: File

  // ------------------------------------------------------------------
  // 1. Leak detected: public method returns a type from a dep
  // ------------------------------------------------------------------
  @Test
  fun `detects dep leaked into public return type`() {
    val barJar = compileJar(
      tmp, "bar.jar",
      "bar/Bar.java" to """
        package bar;
        public class Bar { public String value; }
      """.trimIndent()
    )
    val libJar = compileJar(
      tmp, "lib.jar",
      "foo/Lib.java" to """
        package foo;
        import bar.Bar;
        public class Lib { public Bar get() { return new Bar(); } }
      """.trimIndent(),
      classpath = listOf(barJar)
    )

    val result = detectLeaks(
      targetJar = libJar,
      directDeps = listOf("//bar:bar"),
      depJars = mapOf("//bar:bar" to listOf(barJar)),
      currentExports = emptySet(),
    )

    assertTrue(result.missingExports.containsKey("//bar:bar")) {
      "Expected //bar:bar in missingExports but got: ${result.missingExports}"
    }
    assertTrue(result.missingExports["//bar:bar"]!!.any { it.contains("bar.Bar") }) {
      "Expected bar.Bar in the leaked classes"
    }
  }

  // ------------------------------------------------------------------
  // 2. No leak: Bar only appears in a private field
  // ------------------------------------------------------------------
  @Test
  fun `no leak when dep class is only in private field`() {
    val barJar = compileJar(
      tmp, "bar_private.jar",
      "bar/Bar.java" to """
        package bar;
        public class Bar { public String value; }
      """.trimIndent()
    )
    val libJar = compileJar(
      tmp, "lib_private.jar",
      "foo/Lib.java" to """
        package foo;
        import bar.Bar;
        public class Lib {
          private Bar bar = new Bar();
          public String getValue() { return bar.value; }
        }
      """.trimIndent(),
      classpath = listOf(barJar)
    )

    val result = detectLeaks(
      targetJar = libJar,
      directDeps = listOf("//bar:bar"),
      depJars = mapOf("//bar:bar" to listOf(barJar)),
      currentExports = emptySet(),
    )

    assertFalse(result.missingExports.containsKey("//bar:bar")) {
      "Expected no leak for private usage but got: ${result.missingExports}"
    }
  }

  // ------------------------------------------------------------------
  // 3. Already exported: no advice when dep is already in exports
  // ------------------------------------------------------------------
  @Test
  fun `no advice when dep is already in exports`() {
    val barJar = compileJar(
      tmp, "bar_exported.jar",
      "bar/Bar.java" to """
        package bar;
        public class Bar { public String value; }
      """.trimIndent()
    )
    val libJar = compileJar(
      tmp, "lib_exported.jar",
      "foo/Lib.java" to """
        package foo;
        import bar.Bar;
        public class Lib { public Bar get() { return new Bar(); } }
      """.trimIndent(),
      classpath = listOf(barJar)
    )

    val result = detectLeaks(
      targetJar = libJar,
      directDeps = listOf("//bar:bar"),
      depJars = mapOf("//bar:bar" to listOf(barJar)),
      currentExports = setOf("//bar:bar"),  // already exported
    )

    assertTrue(result.missingExports.isEmpty()) {
      "Expected no advice when dep is already exported but got: ${result.missingExports}"
    }
  }

  // ------------------------------------------------------------------
  // 4. JDK not flagged: java.util.List in public signature
  // ------------------------------------------------------------------
  @Test
  fun `JDK types in public signature do not produce advice`() {
    val libJar = compileJar(
      tmp, "lib_jdk.jar",
      "foo/Lib.java" to """
        package foo;
        import java.util.List;
        public class Lib { public List<String> get() { return null; } }
      """.trimIndent()
    )

    val result = detectLeaks(
      targetJar = libJar,
      directDeps = emptyList(),
      depJars = emptyMap(),
      currentExports = emptySet(),
    )

    assertTrue(result.missingExports.isEmpty()) {
      "JDK classes should not be flagged: ${result.missingExports}"
    }
  }

  // ------------------------------------------------------------------
  // 5. Supertype leak: dep class used as supertype
  // ------------------------------------------------------------------
  @Test
  fun `detects dep leaked as supertype`() {
    val baseJar = compileJar(
      tmp, "base.jar",
      "base/Base.java" to """
        package base;
        public class Base { public void doWork() {} }
      """.trimIndent()
    )
    val libJar = compileJar(
      tmp, "lib_super.jar",
      "foo/Lib.java" to """
        package foo;
        public class Lib extends base.Base { }
      """.trimIndent(),
      classpath = listOf(baseJar)
    )

    val result = detectLeaks(
      targetJar = libJar,
      directDeps = listOf("//base:base"),
      depJars = mapOf("//base:base" to listOf(baseJar)),
      currentExports = emptySet(),
    )

    assertTrue(result.missingExports.containsKey("//base:base")) {
      "Expected //base:base in missingExports for supertype leak: ${result.missingExports}"
    }
  }

  // ------------------------------------------------------------------
  // Helpers
  // ------------------------------------------------------------------

  private fun compileJar(
    dir: File,
    jarName: String,
    vararg sources: Pair<String, String>,
    classpath: List<File> = emptyList(),
  ): File {
    val srcDir = File(dir, jarName.removeSuffix(".jar") + "_src").also { it.mkdirs() }
    val classDir = File(dir, jarName.removeSuffix(".jar") + "_classes").also { it.mkdirs() }

    val sourceFiles = sources.map { (path, code) ->
      File(srcDir, path).also { it.parentFile.mkdirs(); it.writeText(code) }
    }

    val compiler = ToolProvider.getSystemJavaCompiler()!!
    val diagnostics = DiagnosticCollector<JavaFileObject>()
    val fm = compiler.getStandardFileManager(diagnostics, null, null)

    val classpathArg = if (classpath.isEmpty()) emptyList()
    else listOf("-cp", classpath.joinToString(File.pathSeparator))

    val task = compiler.getTask(
      null, fm, diagnostics,
      classpathArg + listOf("-d", classDir.absolutePath),
      null,
      fm.getJavaFileObjectsFromFiles(sourceFiles)
    )
    assertTrue(task.call()) {
      "Compilation failed:\n" + diagnostics.diagnostics.joinToString("\n") { it.getMessage(null) }
    }

    val jarFile = File(dir, jarName)
    val entries = classDir.walkTopDown().filter { it.isFile && it.extension == "class" }.toList()

    java.util.jar.JarOutputStream(jarFile.outputStream()).use { jos ->
      for (classFile in entries) {
        val entryName = classFile.relativeTo(classDir).path.replace(File.separatorChar, '/')
        jos.putNextEntry(java.util.jar.JarEntry(entryName))
        jos.write(classFile.readBytes())
        jos.closeEntry()
      }
    }

    return jarFile
  }
}
