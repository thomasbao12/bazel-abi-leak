package com.example.abileak.abi

import com.example.abileak.abi.ClassNames.canonicalize
import org.objectweb.asm.tree.*
import kotlin.metadata.jvm.JvmFieldSignature
import kotlin.metadata.jvm.JvmMemberSignature
import kotlin.metadata.jvm.JvmMethodSignature
import kotlin.metadata.jvm.KotlinClassMetadata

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

fun ClassNode.isEffectivelyPublic(classVisibility: ClassVisibility?) =
  AccessFlags.isPublic(access)
    && !isLocal()
    && !isWhenMappings()
    && (classVisibility?.isPublic(isPublishedApi()) ?: true)

val ClassNode.innerClassNode: InnerClassNode?
  get() = innerClasses.singleOrNull { it.name == name }

fun ClassNode.isLocal() = innerClassNode?.run { innerName == null && outerName == null } ?: false
fun ClassNode.isInner() = innerClassNode != null
fun ClassNode.isWhenMappings() = AccessFlags.isSynthetic(access) && name.endsWith("\$WhenMappings")

val ClassNode.effectiveAccess: Int get() = innerClassNode?.access ?: access
val ClassNode.outerClassName: String? get() = innerClassNode?.outerName

fun ClassNode.packageName() = name.split("/").let { it.subList(0, it.size - 1) }.joinToString(".")

fun ModuleNode.exportedPackages() = exports?.map { canonicalize(it.packaze) }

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
