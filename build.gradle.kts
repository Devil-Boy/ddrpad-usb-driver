import org.gradle.api.tasks.application.CreateStartScripts
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaToolchainService
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  kotlin("jvm") version "2.1.20"
  application
}

group = "in.kerv.ddrpad.usbdriver"
version = "1.0.0"

repositories {
  mavenCentral()
}

dependencies {
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
  implementation("net.codecrete.usb:java-does-usb:1.2.1")
  implementation("uk.co.bithatch:linuxio4j:2.1")
  implementation("io.github.oshai:kotlin-logging-jvm:7.0.3")
  implementation("org.slf4j:slf4j-simple:2.0.3")

  testImplementation(kotlin("test"))
}

tasks.test {
  useJUnitPlatform()
  jvmArgs("--enable-native-access=ALL-UNNAMED")
}

application {
  mainClass.set("in.kerv.ddrpad.usbdriver.MainKt")
  applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

kotlin {
  compilerOptions {
    jvmTarget = JvmTarget.JVM_23
  }
  jvmToolchain(23)
}

tasks.named<CreateStartScripts>("startScripts") {
  doLast {
    // Prefer the bundled minimal JRE ($APP_HOME/runtime) when running from the standalone release
    // bundle so Steam Deck / Linux users don't need JDK 23 installed on the host.
    val marker = "# Determine the Java command to use to start the JVM."
    val bundledRuntimeHook =
        """
        if [ -x "${'$'}APP_HOME/runtime/bin/java" ] ; then
            JAVA_HOME="${'$'}APP_HOME/runtime"
        fi
        $marker
        """
            .trimIndent()
    val content = unixScript.readText()
    check(content.contains(marker)) { "Expected marker not found in generated Unix start script" }
    unixScript.writeText(content.replaceFirst(marker, bundledRuntimeHook))
  }
}

val javaToolchains = extensions.getByType<JavaToolchainService>()
val jdk23Launcher =
    javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(23)) }

val createMinimalRuntime by
    tasks.registering(Exec::class) {
      description = "Creates a minimal custom JDK 23 runtime image via jlink."
      group = "distribution"

      val outputDir = layout.buildDirectory.dir("jlink-runtime")
      outputs.dir(outputDir)

      doFirst {
        delete(outputDir)
        val jdkHome = jdk23Launcher.get().metadata.installationPath.asFile
        val jlinkExecutable =
            jdkHome.resolve("bin/jlink").takeIf { it.exists() }
                ?: jdkHome.resolve("bin/jlink.exe")
        commandLine(
            jlinkExecutable.absolutePath,
            "--add-modules",
            "java.base,java.logging,jdk.unsupported",
            "--strip-debug",
            "--no-man-pages",
            "--no-header-files",
            "--compress=zip-6",
            "--output",
            outputDir.get().asFile.absolutePath,
        )
      }
    }

val installStandaloneDist by
    tasks.registering(Sync::class) {
      description =
          "Assembles a self-contained distribution with bundled JRE, udev rules, systemd unit, and installer scripts."
      group = "distribution"
      dependsOn(tasks.named("installDist"), createMinimalRuntime)

      into(layout.buildDirectory.dir("standalone/ddrpad-usb-driver"))

      from(layout.buildDirectory.dir("install/${project.name}"))
      from(createMinimalRuntime) { into("runtime") }
      from("linux") { into("linux") }
      from("scripts") {
        into("scripts")
        filePermissions { unix("rwxr-xr-x") }
      }
      from("README.md", "LICENSE")
    }

tasks.register<Tar>("standaloneDistTar") {
  description = "Packages the self-contained Linux distribution into a .tar.gz archive."
  group = "distribution"
  dependsOn(installStandaloneDist)

  archiveBaseName.set("ddrpad-usb-driver")
  archiveVersion.set(project.version.toString())
  archiveClassifier.set("linux-x86_64")
  archiveExtension.set("tar.gz")
  compression = Compression.GZIP

  into("ddrpad-usb-driver-${project.version}") {
    from(layout.buildDirectory.dir("standalone/ddrpad-usb-driver"))
  }
}