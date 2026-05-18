package com.example.abileak.abi

import org.objectweb.asm.tree.AnnotationNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldNode
import org.objectweb.asm.tree.InnerClassNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.ModuleNode
import kotlin.metadata.*
import kotlin.metadata.jvm.*

// =================================================================================================
// Kotlin visibility types
//
// ClassVisibility / MemberVisibility: carry the Kotlin-level visibility (PUBLIC, INTERNAL, etc.)
// for a class and its members, derived from the @kotlin.Metadata annotation on each class.
// Used by the public API filter to correctly handle `internal` and `@PublishedApi` declarations.
// =================================================================================================

class ClassVisibility(
  val name: String,
  val visibility: Visibility?,
  val isCompanion: Boolean,
  val members: Map<JvmMemberSignature, MemberVisibility>,
  val facadeClassName: String? = null,
) {
  var companionVisibilities: ClassVisibility? = null
  val partVisibilities = mutableListOf<ClassVisibility>()
}

fun ClassVisibility.findMember(signature: JvmMemberSignature): MemberVisibility? =
  members[signature] ?: partVisibilities.firstNotNullOfOrNull { it.members[signature] }

data class MemberVisibility(
  val member: JvmMemberSignature,
  val visibility: Visibility,
  val isReified: Boolean,
)

private fun isPublic(visibility: Visibility?, isPublishedApi: Boolean): Boolean {
  return visibility == null
    || visibility == Visibility.PUBLIC
    || visibility == Visibility.PROTECTED
    || (isPublishedApi && visibility == Visibility.INTERNAL)
}

fun ClassVisibility.isPublic(isPublishedApi: Boolean) = isPublic(visibility, isPublishedApi)
fun MemberVisibility.isPublic(isPublishedApi: Boolean) = !isReified && isPublic(visibility, isPublishedApi)

// =================================================================================================
// ClassNode / AnnotationNode helpers
//
// These extension functions are used both by the Kotlin metadata reader below and by the bytecode
// reader in AbiExtractor.kt. They live here because KotlinVisibilities.kt is compiled first and
// AbiExtractor.kt imports them via the same package.
// =================================================================================================

val ClassNode.innerClassNode: InnerClassNode?
  get() = innerClasses.singleOrNull { it.name == name }

fun ClassNode.isLocal() = innerClassNode?.run { innerName == null && outerName == null } ?: false
fun ClassNode.isInner() = innerClassNode != null
fun ClassNode.isWhenMappings() = AccessFlags.isSynthetic(access) && name.endsWith("\$WhenMappings")

val ClassNode.effectiveAccess: Int get() = innerClassNode?.access ?: access
val ClassNode.outerClassName: String? get() = innerClassNode?.outerName

fun ClassNode.packageName() = name.split("/").let { it.subList(0, it.size - 1) }.joinToString(".")

fun ModuleNode.exportedPackages() = exports?.map { it.packaze.replace('/', '.') }

fun ClassNode.isEffectivelyPublic(classVisibility: ClassVisibility?) =
  AccessFlags.isPublic(access)
    && !isLocal()
    && !isWhenMappings()
    && (classVisibility?.isPublic(isPublishedApi()) ?: true)

const val publishedApiAnnotationName = "kotlin/PublishedApi"
fun ClassNode.isPublishedApi() = findAnnotation(publishedApiAnnotationName, includeInvisible = true) != null
fun MethodNode.isPublishedApi() = findAnnotation(publishedApiAnnotationName, includeInvisible = true) != null
fun FieldNode.isPublishedApi() = findAnnotation(publishedApiAnnotationName, includeInvisible = true) != null

fun ClassNode.isDefaultImpls(metadata: KotlinClassMetadata?) =
  isInner() && name.endsWith("\$DefaultImpls") && metadata.isSyntheticClass()

fun ClassNode.findAnnotation(annotationName: String, includeInvisible: Boolean = false) =
  findAnnotation(annotationName, visibleAnnotations, invisibleAnnotations, includeInvisible)

fun MethodNode.findAnnotation(annotationName: String, includeInvisible: Boolean = false) =
  findAnnotation(annotationName, visibleAnnotations, invisibleAnnotations, includeInvisible)

fun FieldNode.findAnnotation(annotationName: String, includeInvisible: Boolean = false) =
  findAnnotation(annotationName, visibleAnnotations, invisibleAnnotations, includeInvisible)

operator fun AnnotationNode.get(key: String): Any? = values?.annotationValue(key)

private fun List<Any>.annotationValue(key: String): Any? {
  for (index in (0 until size / 2)) {
    if (this[index * 2] == key) return this[index * 2 + 1]
  }
  return null
}

private fun findAnnotation(
  annotationName: String,
  visibleAnnotations: List<AnnotationNode>?,
  invisibleAnnotations: List<AnnotationNode>?,
  includeInvisible: Boolean,
): AnnotationNode? =
  visibleAnnotations?.firstOrNull { it.refersToName(annotationName) }
    ?: if (includeInvisible) invisibleAnnotations?.firstOrNull { it.refersToName(annotationName) } else null

fun AnnotationNode.refersToName(name: String) =
  desc.startsWith('L') && desc.endsWith(';') && desc.regionMatches(1, name, 0, name.length)

// =================================================================================================
// Kotlin metadata reader
//
// Reads the @kotlin.Metadata annotation embedded in each class file to reconstruct the Kotlin-level
// visibility for classes and members — bytecode alone only knows public/protected/private/package.
// =================================================================================================

val ClassNode.kotlinMetadata: KotlinClassMetadata?
  get() {
    val metadata = findAnnotation("kotlin/Metadata", false) ?: return null

    @Suppress("UNCHECKED_CAST")
    val header = with(metadata) {
      Metadata(
        kind = get("k") as Int?,
        metadataVersion = (get("mv") as List<Int>?)?.toIntArray(),
        data1 = (get("d1") as List<String>?)?.toTypedArray(),
        data2 = (get("d2") as List<String>?)?.toTypedArray(),
        extraString = get("xs") as String?,
        packageName = get("pn") as String?,
        extraInt = get("xi") as Int?,
      )
    }
    return KotlinClassMetadata.readLenient(header)
  }

fun KotlinClassMetadata?.isFileOrMultipartFacade() =
  this is KotlinClassMetadata.FileFacade || this is KotlinClassMetadata.MultiFileClassFacade

fun KotlinClassMetadata?.isSyntheticClass() = this is KotlinClassMetadata.SyntheticClass

fun KotlinClassMetadata.toClassVisibility(classNode: ClassNode): ClassVisibility {
  var visibility: Visibility? = null
  var isCompanion = false
  var _facadeClassName: String? = null
  val members = mutableListOf<MemberVisibility>()

  fun addMember(signature: JvmMemberSignature?, visibility: Visibility, isReified: Boolean) {
    if (signature != null) {
      members.add(MemberVisibility(signature, visibility, isReified))
    }
  }

  val container: KmDeclarationContainer? = when (this) {
    is KotlinClassMetadata.Class ->
      kmClass.also { klass ->
        visibility = klass.visibility
        isCompanion = klass.kind == ClassKind.COMPANION_OBJECT

        for (constructor in klass.constructors) {
          addMember(constructor.signature, constructor.visibility, isReified = false)
        }
      }

    is KotlinClassMetadata.FileFacade -> kmPackage
    is KotlinClassMetadata.MultiFileClassPart -> kmPackage.also { _facadeClassName = this.facadeClassName }
    else -> null
  }

  if (container != null) {
    fun List<KmTypeParameter>.containsReified() = any { it.isReified }

    for (function in container.functions) {
      addMember(function.signature, function.visibility, function.typeParameters.containsReified())
    }

    for (property in container.properties) {
      val isReified = property.typeParameters.containsReified()
      addMember(property.getterSignature, property.visibility, isReified)
      addMember(property.setterSignature, property.visibility, isReified)
      addMember(property.fieldSignature, property.visibility, isReified = false)
    }
  }

  return ClassVisibility(classNode.name, visibility, isCompanion, members.associateBy { it.member }, _facadeClassName)
}

fun ClassNode.toClassVisibility() = kotlinMetadata?.toClassVisibility(this)

fun Set<ClassNode>.readKotlinVisibilities(): Map<String, ClassVisibility> =
  mapNotNull { it.toClassVisibility() }
    .associateBy { it.name }
    .apply {
      values.asSequence().filter { it.isCompanion }.forEach {
        val containingClassName = it.name.substringBeforeLast('$')
        getValue(containingClassName).companionVisibilities = it
      }

      values.asSequence().filter { it.facadeClassName != null }.forEach {
        getValue(it.facadeClassName!!).partVisibilities.add(it)
      }
    }
