package com.example.abileak.abi

import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AnnotationNode
import org.objectweb.asm.tree.ClassNode
import java.io.File
import java.io.InputStream
import java.util.jar.JarFile
import kotlin.metadata.KmClassifier
import kotlin.metadata.KmType
import kotlin.metadata.isSuspend
import kotlin.metadata.jvm.JvmFieldSignature
import kotlin.metadata.jvm.JvmMemberSignature
import kotlin.metadata.jvm.JvmMethodSignature
import kotlin.metadata.jvm.KotlinClassMetadata
import kotlin.metadata.jvm.signature

// =================================================================================================
// Data types
//
// ClassBinarySignature: the public shape of a single class (supertypes, members, annotations).
// MemberBinarySignature: a single field or method visible in the public API.
// Produced by the bytecode reader below; consumed by the filter and extractor.
// =================================================================================================

/**
 * Represents the public shape of a single class as read from its bytecode: its name, supertype
 * hierarchy, generic type parameters, visible members, access flags, and annotations.
 * Produced by [getBinaryAPI]; filtered by [filterOutNonPublic].
 */
data class ClassBinarySignature(
  val name: String,
  val superName: String,
  val outerName: String?,
  val supertypes: List<String>,
  val genericTypes: Set<String>,
  val memberSignatures: List<MemberBinarySignature>,
  val access: AccessFlags,
  val isEffectivelyPublic: Boolean,
  val isNotUsedWhenEmpty: Boolean,
  val annotations: Set<String>,
  val invisibleAnnotations: Set<String>,
  val sourceFile: String?,
) {
  val canonicalName = name.replace('/', '.')
  val signature: String
    get() = buildString {
      if (genericTypes.isNotEmpty()) appendLine("<${genericTypes.joinToString()}>")
      append("${access.getModifierString()} class $name")
      if (supertypes.isNotEmpty()) append(" : ${supertypes.joinToString()}")
    }
}

interface MemberBinarySignature {
  val jvmMember: JvmMemberSignature
  val name: String get() = jvmMember.name
  val desc: String get() = jvmMember.descriptor
  val genericTypes: Set<String>
  val annotations: Set<String>
  val invisibleAnnotations: Set<String>
  val access: AccessFlags
  val isPublishedApi: Boolean

  fun isEffectivelyPublic(classAccess: AccessFlags, packageIsExported: Boolean, classVisibility: ClassVisibility?) =
    packageIsExported && access.isPublic && !(access.isProtected && classAccess.isFinal)
      && (findMemberVisibility(classVisibility)?.isPublic(isPublishedApi) ?: true)

  fun findMemberVisibility(classVisibility: ClassVisibility?): MemberVisibility? {
    return classVisibility?.findMember(jvmMember)
  }

  val signature: String
}

data class MethodBinarySignature(
  override val jvmMember: JvmMethodSignature,
  override val genericTypes: Set<String>,
  override val annotations: Set<String>,
  override val invisibleAnnotations: Set<String>,
  override val isPublishedApi: Boolean,
  override val access: AccessFlags,
  val parameterAnnotations: List<String>,
  val typeAnnotations: List<String>,
  val exceptions: List<String>,
) : MemberBinarySignature {

  override val signature: String
    get() = "${access.getModifierString()} fun $name $desc$throws"

  private val throws = if (exceptions.isEmpty()) "" else exceptions.joinToString(prefix = " throws ") { "L$it;" }

  override fun isEffectivelyPublic(
    classAccess: AccessFlags,
    packageIsExported: Boolean,
    classVisibility: ClassVisibility?,
  ) = super.isEffectivelyPublic(classAccess, packageIsExported, classVisibility)
    && !isAccessOrAnnotationsMethod()
    && !isDummyDefaultConstructor()

  override fun findMemberVisibility(classVisibility: ClassVisibility?): MemberVisibility? {
    return super.findMemberVisibility(classVisibility)
      ?: classVisibility?.let { alternateDefaultSignature(it.name)?.let(it::findMember) }
  }

  private fun isAccessOrAnnotationsMethod() =
    access.isSynthetic && (name.startsWith("access\$") || name.endsWith("\$annotations"))

  private fun isDummyDefaultConstructor() =
    access.isSynthetic && name == "<init>" && desc == "(Lkotlin/jvm/internal/DefaultConstructorMarker;)V"

  private fun alternateDefaultSignature(className: String): JvmMethodSignature? {
    return when {
      !access.isSynthetic -> null
      name == "<init>" && "ILkotlin/jvm/internal/DefaultConstructorMarker;" in desc ->
        JvmMethodSignature(name, desc.replace("ILkotlin/jvm/internal/DefaultConstructorMarker;", ""))
      name.endsWith("\$default") && "ILjava/lang/Object;)" in desc ->
        JvmMethodSignature(
          name.removeSuffix("\$default"),
          desc.replace("ILjava/lang/Object;)", ")").replace("(L$className;", "("),
        )
      else -> null
    }
  }
}

data class FieldBinarySignature(
  override val jvmMember: JvmFieldSignature,
  override val genericTypes: Set<String>,
  override val annotations: Set<String>,
  override val invisibleAnnotations: Set<String>,
  override val isPublishedApi: Boolean,
  override val access: AccessFlags,
) : MemberBinarySignature {
  override val signature: String get() = "${access.getModifierString()} field $name $desc"

  override fun findMemberVisibility(classVisibility: ClassVisibility?): MemberVisibility? {
    return super.findMemberVisibility(classVisibility)
      ?: takeIf { access.isStatic }?.let { super.findMemberVisibility(classVisibility?.companionVisibilities) }
  }
}

private val MemberBinarySignature.kind: Int
  get() = when (this) {
    is FieldBinarySignature -> 1
    is MethodBinarySignature -> 2
    else -> error("Unsupported $this")
  }

val MEMBER_SORT_ORDER = compareBy<MemberBinarySignature>(
  { it.kind },
  { it.name },
  { it.desc },
)

// =================================================================================================
// Bytecode reader
//
// getBinaryAPI(): reads every class from a jar or file set and returns a ClassBinarySignature for
// each, describing its public members, supertypes, annotations, and generics.
// =================================================================================================

fun JarFile.classEntries() = Sequence { entries().iterator() }.filter {
  !it.isDirectory && it.name.endsWith(".class") && !it.name.startsWith("META-INF/")
}

/**
 * Reads every class in [jar] and returns a [ClassBinarySignature] for each, describing its public
 * members, supertypes, annotations, and generics. Call [filterOutNonPublic] on the result to keep
 * only the classes that form part of the public ABI.
 */
fun getBinaryAPI(jar: JarFile, visibilityFilter: (String) -> Boolean = { true }): List<ClassBinarySignature> =
  getBinaryAPI(jar.classEntries().map { entry -> jar.getInputStream(entry) }, visibilityFilter)

fun getBinaryAPI(
  classes: Set<File>,
  visibilityFilter: (String) -> Boolean = { true },
): List<ClassBinarySignature> =
  getBinaryAPI(classes.asSequence().map { it.inputStream() }, visibilityFilter)

fun getBinaryAPI(
  classStreams: Sequence<InputStream>,
  visibilityFilter: (String) -> Boolean = { true },
): List<ClassBinarySignature> {
  val classNodes = classStreams.map {
    it.use { stream ->
      val classNode = ClassNode()
      ClassReader(stream).accept(classNode, ClassReader.SKIP_CODE)
      classNode
    }
  }.toSet()

  val moduleInfo = classNodes.find { it.name == "module-info" }
  val exportedPackages = moduleInfo?.module?.exportedPackages()

  val visibilityMapNew = classNodes.readKotlinVisibilities().filterKeys(visibilityFilter)

  return classNodes
    .filter { it != moduleInfo }
    .map { clazz ->
      with(clazz) {
        val metadata = kotlinMetadata

        val kmFunctions = when (val md = metadata) {
          is KotlinClassMetadata.Class -> md.kmClass.functions
          is KotlinClassMetadata.FileFacade -> md.kmPackage.functions
          is KotlinClassMetadata.MultiFileClassPart -> md.kmPackage.functions
          else -> null
        }.orEmpty()
        val jvmFunctionMap = kmFunctions.filter { it.signature != null }.associateBy { it.signature!! }

        val mVisibility = visibilityMapNew[name]
        val classAccess = AccessFlags(effectiveAccess and Opcodes.ACC_STATIC.inv())

        val supertypes = listOf(superName) - "java/lang/Object" + interfaces.sorted()

        val memberSignatures = (
          fields.map { field ->
            with(field) {
              FieldBinarySignature(
                jvmMember = JvmFieldSignature(name, desc),
                genericTypes = signature?.genericTypes().orEmpty(),
                annotations = visibleAnnotations.annotationTypes(),
                invisibleAnnotations = invisibleAnnotations.annotationTypes(),
                isPublishedApi = isPublishedApi(),
                access = AccessFlags(access),
              )
            }
          } + methods.map { method ->
            with(method) {
              val parameterAnnotations = visibleParameterAnnotations.orEmpty()
                .filterNotNull()
                .flatMap { annos -> annos.filterNotNull().mapNotNull { it.desc } }

              val typeAnnotations = visibleTypeAnnotations.orEmpty()
                .filterNotNull()
                .map { it.desc }

              MethodBinarySignature(
                jvmMember = JvmMethodSignature(name, desc),
                genericTypes = signature?.genericTypes().orEmpty(),
                annotations = visibleAnnotations.annotationTypes(),
                invisibleAnnotations = invisibleAnnotations.annotationTypes(),
                parameterAnnotations = parameterAnnotations,
                typeAnnotations = typeAnnotations,
                isPublishedApi = isPublishedApi(),
                access = AccessFlags(access),
                exceptions = exceptions,
              )
            }
          }
        ).filter {
          it.isEffectivelyPublic(classAccess, exportedPackages?.contains(clazz.packageName()) ?: true, mVisibility)
        }

        val genericTypes = signature?.genericTypes().orEmpty()
          .filterNotTo(mutableSetOf()) { it.startsWith("Ljava/lang") }

        val suspendReturnTypes = methods.mapNotNull { methodNode ->
          jvmFunctionMap[JvmMethodSignature(methodNode.name, methodNode.desc)]
        }.filter { kmFunction ->
          kmFunction.isSuspend
        }.flatMap { kmFunction ->
          extractClassesAsDescriptors(kmFunction.returnType)
        }.toSet()

        ClassBinarySignature(
          name = name,
          superName = superName,
          outerName = outerClassName,
          supertypes = supertypes,
          genericTypes = genericTypes + suspendReturnTypes,
          memberSignatures = memberSignatures,
          access = classAccess,
          isEffectivelyPublic = isEffectivelyPublic(mVisibility),
          isNotUsedWhenEmpty = metadata.isFileOrMultipartFacade() || isDefaultImpls(metadata),
          annotations = visibleAnnotations.annotationTypes(),
          invisibleAnnotations = invisibleAnnotations.annotationTypes(),
          sourceFile = clazz.sourceFile,
        )
      }
    }
    .asIterable()
    .sortedBy { it.name }
}

// =================================================================================================
// Public API filter
//
// filterOutNonPublic(): narrows the raw class list from getBinaryAPI() to only those classes that
// are truly part of the public ABI: effectively public, not excluded, outer class accessible, and
// non-empty (facade classes with no members are dropped).
// =================================================================================================

/**
 * Filters a raw class list (from [getBinaryAPI]) down to only the classes that belong to the
 * public ABI: effectively-public, not excluded, outer class also accessible, and — for facade
 * classes with no members — dropped entirely since they contribute nothing visible.
 */
fun List<ClassBinarySignature>.filterOutNonPublic(
  exclusions: AbiExclusions = AbiExclusions.NONE,
): List<ClassBinarySignature> {
  val classByName = associateBy { it.name }

  fun ClassBinarySignature.isIncluded(): Boolean {
    return exclusions.includeAll() ||
      exclusions.includesClass(canonicalName) ||
      annotations.any(exclusions::includesAnnotation) ||
      invisibleAnnotations.any(exclusions::includesAnnotation) ||
      memberSignatures.any { it.annotations.any(exclusions::includesAnnotation) }
  }

  fun ClassBinarySignature.isExcluded(): Boolean {
    return (sourceFile?.let(exclusions::excludesPath) ?: false) ||
      exclusions.excludesClass(canonicalName) ||
      annotations.any(exclusions::excludesAnnotation) ||
      invisibleAnnotations.any(exclusions::excludesAnnotation) ||
      memberSignatures.any { it.annotations.any(exclusions::excludesAnnotation) }
  }

  fun ClassBinarySignature.isPublicAndAccessible(): Boolean =
    isEffectivelyPublic &&
      (outerName == null || classByName[outerName]?.let { outerClass ->
        !(this.access.isProtected && outerClass.access.isFinal) && outerClass.isPublicAndAccessible()
      } ?: true)

  fun supertypes(superName: String) = generateSequence({ classByName[superName] }, { classByName[it.superName] })

  fun ClassBinarySignature.flattenNonPublicBases(): ClassBinarySignature {
    val nonPublicSupertypes = supertypes(superName).takeWhile { !it.isPublicAndAccessible() }.toList()
    if (nonPublicSupertypes.isEmpty()) return this

    val inheritedStaticSignatures = nonPublicSupertypes.flatMap { it.memberSignatures.filter { it.access.isStatic } }
    return this.copy(
      memberSignatures = memberSignatures + inheritedStaticSignatures,
      supertypes = supertypes - superName,
    )
  }

  return filter {
    it.isIncluded() && !it.isExcluded() && it.isPublicAndAccessible()
  }.map {
    it.flattenNonPublicBases()
  }.filterNot {
    it.isNotUsedWhenEmpty && it.memberSignatures.isEmpty()
  }
}

// =================================================================================================
// ABI extraction
//
// computeAbi(): top-level entry point. Reads a jar, filters to public classes, then collects every
// external class name referenced in each class's public surface into a ClassApiInfo.
// =================================================================================================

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

// --- JVM descriptor helpers ---
// JVM generic signatures encode type references as `Ljava/lang/String;` sequences.
// DESC_REGEX extracts class names from those sequences; TYPE_REGEX pulls out the content inside
// angle brackets (generic parameters); FULL_DESC_REGEX captures full descriptor tokens from there.

private val TYPE_REGEX = """<(.+?)>""".toRegex()
private val FULL_DESC_REGEX = """(L\w[\w/$]+;)""".toRegex()

private fun String.genericTypes(): Set<String> = TYPE_REGEX.findAll(this)
  .captureGroups()
  .flatMapTo(mutableSetOf()) { FULL_DESC_REGEX.findAll(it).captureGroups() }

private fun List<AnnotationNode>?.annotationTypes(): Set<String> {
  if (this == null) return emptySet()
  val types = mutableSetOf<String>()
  forEach { anno ->
    types.add(anno.desc)
    anno.values.orEmpty().filter { it is Type || it is List<*> }.forEach { value ->
      when (value) {
        is Type -> types.add(value.descriptor)
        is List<*> -> value.filterIsInstance<Type>().forEach { type -> types.add(type.descriptor) }
      }
    }
  }
  return types
}

private fun extractClassesAsDescriptors(type: KmType): Set<String> {
  val descriptors = mutableSetOf<String>()
  when (val classifier = type.classifier) {
    is KmClassifier.Class -> descriptors.add("L${classifier.name};")
    else -> Unit
  }
  type.arguments.forEach { argument ->
    argument.type?.let { descriptors.addAll(extractClassesAsDescriptors(it)) }
  }
  return descriptors
}
