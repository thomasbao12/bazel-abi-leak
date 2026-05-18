package com.example.abileak.abi

object ClassNames {
  fun canonicalize(className: String): String = className.replace('/', '.')
  fun isCoreJava(className: String): Boolean = className.startsWith("java/")
}
