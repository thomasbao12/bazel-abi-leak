package com.example.abileak.abi

import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.AnnotationNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.Type
import java.io.File
import java.io.InputStream
import java.util.jar.JarFile
import kotlin.metadata.KmClassifier
import kotlin.metadata.KmType
import kotlin.metadata.isSuspend
import kotlin.metadata.jvm.JvmFieldSignature
import kotlin.metadata.jvm.JvmMethodSignature
import kotlin.metadata.jvm.KotlinClassMetadata
import kotlin.metadata.jvm.signature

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

// --- JVM descriptor helpers ---
// JVM generic signatures encode type references as `Ljava/lang/String;` sequences.
// DESC_REGEX extracts class names from those sequences; TYPE_REGEX pulls out the content inside
// angle brackets (generic parameters); FULL_DESC_REGEX captures full descriptor tokens from there.

private val DESC_REGEX = """L(\w[\w/$]+);""".toRegex()
private val TYPE_REGEX = """<(.+?)>""".toRegex()
private val FULL_DESC_REGEX = """(L\w[\w/$]+;)""".toRegex()

private fun Sequence<MatchResult>.allItems(): List<String> =
  flatMap { matchResult ->
    val groupValues = matchResult.groupValues
    if (groupValues.isNotEmpty()) groupValues.subList(1, groupValues.size).asSequence()
    else emptySequence()
  }.toList()

private fun String.genericTypes(): Set<String> = TYPE_REGEX.findAll(this)
  .allItems()
  .flatMapTo(mutableSetOf()) { FULL_DESC_REGEX.findAll(it).allItems() }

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
