package com.example.abileak.abi

import java.io.File
import java.util.jar.JarFile

internal data class ExplodingAbi(
  val className: String,
  val sourceFile: String?,
  /** Every external class referenced in the public API of [className]. */
  val exposedClasses: Set<String>,
) : Comparable<ExplodingAbi> {
  override fun compareTo(other: ExplodingAbi): Int = className.compareTo(other.className)
}

internal fun computeAbi(
  jarFile: File,
  exclusions: AbiExclusions = AbiExclusions.NONE,
): Set<ExplodingAbi> = getBinaryAPI(JarFile(jarFile)).explodedAbi(exclusions)

private val DESC_REGEX = """L(\w[\w/$]+);""".toRegex()

private fun Sequence<MatchResult>.allItems(): List<String> =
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

private fun List<ClassBinarySignature>.explodedAbi(exclusions: AbiExclusions): Set<ExplodingAbi> {
  return filterOutNonPublic(exclusions)
    .asSequence()
    .map { classSignature ->
      val exposedClasses = sortedSetOf<String>()

      exposedClasses += classSignature.supertypes
      exposedClasses += classSignature.genericTypes
        .flatMapToSet { DESC_REGEX.findAll(it).allItems() }
      exposedClasses += classSignature.memberSignatures
        .map { it.desc }
        .flatMapToSet { DESC_REGEX.findAll(it).allItems() }
      exposedClasses += classSignature.memberSignatures
        .flatMap { it.genericTypes }
        .flatMapToSet { DESC_REGEX.findAll(it).allItems() }
      exposedClasses += classSignature.annotations
        .map { DESC_REGEX.find(it)?.groupValues?.get(1) ?: it }

      classSignature.memberSignatures.forEach { sig ->
        sig.annotations.flatMapTo(exposedClasses) { DESC_REGEX.findAll(it).allItems() }
        if (sig is MethodBinarySignature) {
          sig.parameterAnnotations.flatMapTo(exposedClasses) { DESC_REGEX.findAll(it).allItems() }
          sig.typeAnnotations.flatMapTo(exposedClasses) { DESC_REGEX.findAll(it).allItems() }
          exposedClasses.addAll(sig.exceptions)
        }
      }

      ExplodingAbi(
        className = classSignature.canonicalName,
        sourceFile = classSignature.sourceFile,
        exposedClasses = exposedClasses.asSequence()
          .filterNot(ClassNames::isCoreJava)
          .map(ClassNames::canonicalize)
          .toSortedSet(),
      )
    }.toSortedSet()
}
