plugins {
  application
  kotlin("jvm") version "2.1.0"
}

repositories {
  mavenCentral()
}

dependencies {
  implementation("org.ow2.asm:asm:9.7")
  implementation("org.ow2.asm:asm-tree:9.7")
  implementation("org.jetbrains.kotlin:kotlin-metadata-jvm:2.2.21")

  testImplementation(kotlin("test"))
  testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
}

application {
  mainClass.set("com.example.abileak.MainKt")
}

tasks.test {
  useJUnitPlatform()
}

kotlin {
  jvmToolchain(21)
}
