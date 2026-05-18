package com.example.abileak.abi

import java.io.File
import java.util.jar.JarFile

/**
 * Records which external classes appear in the public API of a single class in the target jar.
 * Used downstream to look up which Bazel dep provides each exposed class.
 */
data class ClassApiInfo(
  val className: String,
  val sourceFile: String?,
  /** Every external class referenced in the public API surface of [className]. */
  val exposedClasses: Set<String>,
) : Comparable<ClassApiInfo> {
  override fun compareTo(other: ClassApiInfo): Int = className.compareTo(other.className)
}

/** Reads [jarFile] and returns the public ABI info for each class it contains. */
fun computeAbi(
  jarFile: File,
  exclusions: AbiExclusions = AbiExclusions.NONE,
): Set<ClassApiInfo> = getBinaryAPI(JarFile(jarFile)).extractClassApiInfo(exclusions)

// Matches a JVM type descriptor of the form `Lcom/example/Foo;` and captures the class name.
private val DESC_REGEX = """L(\w[\w/$]+);""".toRegex()

/** Collects all non-empty capture groups from a sequence of regex matches. */
private fun Sequence<MatchResult>.captureGroups(): List<String> =
  flatMap { matchResult ->
    val groupValues = matchResult.groupValues
    if (groupValues.isNotEmpty()) groupValues.subList(1, groupValues.size).asSequence()
    else emptySequence()
  }.toList()

private fun <T, R> Iterable<T>.flatMapToSet(transform: (T) -> Iterable<R>): Set<R> {
  val result = mutableSetOf<R>()
  for (item in this) result.addAll(transform(item))
  return result
}

/**
 * Converts a list of public class signatures into [ClassApiInfo] entries by extracting every
 * external class name referenced in supertypes, member descriptors, generics, annotations, and
 * thrown exceptions.
 */
private fun List<ClassBinarySignature>.extractClassApiInfo(exclusions: AbiExclusions): Set<ClassApiInfo> {
  return filterOutNonPublic(exclusions)
    .asSequence()
    .map { classSignature ->
      val exposedClasses = sortedSetOf<String>()

      exposedClasses += classSignature.supertypes
      exposedClasses += classSignature.genericTypes
        .flatMapToSet { DESC_REGEX.findAll(it).captureGroups() }
      exposedClasses += classSignature.memberSignatures
        .map { it.desc }
        .flatMapToSet { DESC_REGEX.findAll(it).captureGroups() }
      exposedClasses += classSignature.memberSignatures
        .flatMap { it.genericTypes }
        .flatMapToSet { DESC_REGEX.findAll(it).captureGroups() }
      exposedClasses += classSignature.annotations
        .map { DESC_REGEX.find(it)?.groupValues?.get(1) ?: it }

      classSignature.memberSignatures.forEach { sig ->
        sig.annotations.flatMapTo(exposedClasses) { DESC_REGEX.findAll(it).captureGroups() }
        if (sig is MethodBinarySignature) {
          sig.parameterAnnotations.flatMapTo(exposedClasses) { DESC_REGEX.findAll(it).captureGroups() }
          sig.typeAnnotations.flatMapTo(exposedClasses) { DESC_REGEX.findAll(it).captureGroups() }
          exposedClasses.addAll(sig.exceptions)
        }
      }

      ClassApiInfo(
        className = classSignature.canonicalName,
        sourceFile = classSignature.sourceFile,
        exposedClasses = exposedClasses.asSequence()
          .filterNot(ClassNames::isCoreJava)
          .map(ClassNames::canonicalize)
          .toSortedSet(),
      )
    }.toSortedSet()
}
