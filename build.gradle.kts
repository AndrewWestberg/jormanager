import com.github.benmanes.gradle.versions.updates.DependencyUpdatesTask
import java.io.ByteArrayOutputStream
import java.util.Locale
import org.gradle.api.artifacts.dsl.LockMode
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.springframework.boot.gradle.tasks.bundling.BootJar
import org.springframework.boot.gradle.tasks.run.BootRun

plugins {
    java
    id("org.springframework.boot") version Versions.SPRING_BOOT
    id("io.spring.dependency-management") version Versions.SPRING_DEPENDENCY
    id("io.github.ben-manes.versions") version Versions.VERSIONS
    id("org.jlleitschuh.gradle.ktlint") version Versions.KTLINT_PLUGIN
    kotlin("jvm") version Versions.KOTLIN
    kotlin("plugin.spring") version Versions.KOTLIN
    kotlin("plugin.jpa") version Versions.KOTLIN
}

noArg {
    invokeInitializers = true
}

group = "com.swiftmako"
version = "12.0.0"
java.sourceCompatibility = JavaVersion.VERSION_21
java.targetCompatibility = JavaVersion.VERSION_21

repositories {
    mavenLocal()
    mavenCentral()
}

dependencyLocking {
    lockAllConfigurations()
    lockMode.set(LockMode.STRICT)
}

configurations.configureEach {
    resolutionStrategy.eachDependency {
        if (requested.group == "org.jetbrains.kotlinx" && requested.name.startsWith("kotlinx-coroutines")) {
            useVersion(Versions.COROUTINES)
            because("Keep coroutines modules aligned for Ktor socket shutdown compatibility")
        }
        if (requested.group == "com.google.guava" && requested.name == "guava") {
            useVersion(Versions.GUAVA)
            because("Remediate GHSA-5mg8-w23w-74h3, GHSA-7g45-4rm6-3mm3, and GHSA-xxph-c9ww-hj94")
        }
        if (requested.group == "org.bouncycastle" && requested.name.endsWith("-jdk18on")) {
            useVersion(Versions.BOUNCY_CASTLE)
            because("Keep Bouncy Castle jdk18on modules aligned and remediate CVE-2026-103605..CVE-2026-103617")
        }
        if (requested.group == "org.apache.tomcat.embed") {
            useVersion(Versions.TOMCAT)
            because("Keep Tomcat embed modules aligned and remediate GHSA-hjgg-fgrg-v37h")
        }
    }
}

configurations.matching { it.name.startsWith("ktlint") }.configureEach {
    resolutionStrategy.deactivateDependencyLocking()
    resolutionStrategy.eachDependency {
        if (requested.group == "org.jetbrains.kotlin" && requested.name == "kotlin-compiler-embeddable") {
            useVersion("2.2.0")
            because("Prevent Spring/Kotlin BOM from overriding ktlint's bundled kotlin-compiler-embeddable with Kotlin 2.4+ (KT-87267)")
        }
    }
}

ktlint {
    version.set(Versions.KTLINT)
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-websocket")
    implementation("tools.jackson.module:jackson-module-kotlin")

    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("org.jetbrains.kotlin:kotlin-stdlib-jdk8")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:${Versions.COROUTINES}")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-jdk8:${Versions.COROUTINES}")

    implementation("io.github.oshai:kotlin-logging:${Versions.KOTLIN_LOGGING}")

    implementation("com.hierynomus:sshj:${Versions.SSHJ}")
    implementation("org.jsoup:jsoup:${Versions.JSOUP}")
    implementation("com.squareup.okio:okio:${Versions.OKIO}")

    implementation("io.ktor:ktor-network:${Versions.KTOR}")

    implementation("org.springframework.security:spring-security-core:${Versions.SPRING_SECURITY}")
    implementation("org.bouncycastle:bcprov-jdk18on:${Versions.BOUNCY_CASTLE}")

    implementation("org.liquibase:liquibase-core:${Versions.LIQUIBASE}")
    developmentOnly("org.springframework.boot:spring-boot-devtools")
    implementation("org.postgresql:postgresql:${Versions.POSTGRESQL}")
    implementation("org.jetbrains.exposed:exposed-core:${Versions.EXPOSED}")
    implementation("org.jetbrains.exposed:exposed-jdbc:${Versions.EXPOSED}")
    implementation("com.zaxxer:HikariCP:${Versions.HIKARI}")
    implementation("com.github.ben-manes.caffeine:caffeine:${Versions.CAFFEINE}")

    implementation("technology.westberg:kotlinx-cbor:${Versions.KOTLINX_CBOR}")
    implementation("technology.westberg:kotlinx-cbor-dsl:${Versions.KOTLINX_CBOR}")
    implementation("technology.westberg:kotlinx-cbor-cardano:${Versions.KOTLINX_CBOR}")
    implementation("technology.westberg:kotlinx-cbor-cardano-dsl:${Versions.KOTLINX_CBOR}")
    implementation("org.json:json:${Versions.JSON}")
    compileOnly("com.google.errorprone:error_prone_annotations:${Versions.ERROR_PRONE}")
    compileOnly("org.checkerframework:checker-qual:${Versions.CHECKER_FRAMEWORK}")
    compileOnly("com.google.code.findbugs:jsr305:3.0.2")
    implementation("io.newm:com.muquit.libsodiumjna.libsodium-jna:${Versions.LIBSODIUM_JNA}")
    implementation("com.bloxbean.cardano:cardano-client-lib:${Versions.CARDANO_CLIENT_LIB}")
    // implementation("com.squareup.jnagmp:jnagmp:3.0.0")

    testImplementation("org.springframework.boot:spring-boot-starter-test") {
        exclude(group = "org.junit.vintage", module = "junit-vintage-engine")
    }
    testImplementation("io.mockk:mockk:${Versions.MOCKK}")
    testImplementation("com.google.truth:truth:${Versions.GOOGLE_TRUTH}")
    testImplementation("org.junit.jupiter:junit-jupiter:${Versions.JUNIT}")
}

fun isNonStable(version: String): Boolean {
    val stableKeyword = listOf("RELEASE", "FINAL", "GA").any { version.uppercase(Locale.getDefault()).contains(it) }
    val regex = "^[0-9,.v-]+(-r)?$".toRegex()
    val isStable = stableKeyword || regex.matches(version)
    return isStable.not()
}

tasks.withType<DependencyUpdatesTask> {
    rejectVersionIf {
        isNonStable(candidate.version) && !isNonStable(currentVersion)
    }
    filterConfigurations =
        Spec<Configuration> {
            it.name.contains("ktlint", ignoreCase = true).not()
        }
}

tasks.withType<Test> {
    useJUnitPlatform()
    maxHeapSize = "1g"
    jvmArgs("-XX:-OmitStackTraceInFastThrow")
}

tasks.withType<KotlinCompile> {
    compilerOptions {
        freeCompilerArgs =
            listOf(
                "-Xjsr305=strict",
                "-opt-in=kotlin.RequiresOptIn",
            )
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

@CacheableTask
abstract class BuildVueTask
    @Inject
    constructor(
        private val execOperations: ExecOperations,
    ) : DefaultTask() {
        @get:InputFiles
        @get:PathSensitive(PathSensitivity.RELATIVE)
        abstract val vueSources: ConfigurableFileCollection

        @get:OutputDirectory
        abstract val distDir: DirectoryProperty

        init {
            group = "build"
            description = "Builds the Vue.js frontend"
        }

        @TaskAction
        fun buildVue() {
            execOperations.exec {
                commandLine("/bin/bash", "./vue/deploy.sh")
            }
        }
    }

val buildVue =
    tasks.register<BuildVueTask>("buildVue") {
        vueSources.from(
            fileTree("vue/src"),
            fileTree("vue/public"),
            fileTree("vue/tests"),
            "vue/index.html",
            "vue/package.json",
            "vue/bun.lock",
            "vue/bunfig.toml",
            "vue/tsconfig.json",
            "vue/playwright.config.ts",
            "vue/vite.config.ts",
            "vue/deploy.sh",
        )
        distDir.set(layout.projectDirectory.dir("vue/dist"))
    }

@CacheableTask
abstract class TestVueTask
    @Inject
    constructor(
        private val execOperations: ExecOperations,
    ) : DefaultTask() {
        @get:InputFiles
        @get:PathSensitive(PathSensitivity.RELATIVE)
        abstract val vueTestSources: ConfigurableFileCollection

        @get:Internal
        abstract val vueDirectory: DirectoryProperty

        @get:OutputDirectory
        abstract val reportsDir: DirectoryProperty

        init {
            group = "verification"
            description = "Runs Vue.js frontend unit tests"
        }

        private fun isSupportedBunVersion(candidate: File): Boolean {
            val output = ByteArrayOutputStream()
            val result =
                execOperations.exec {
                    commandLine(candidate.absolutePath, "--version")
                    standardOutput = output
                    errorOutput = ByteArrayOutputStream()
                    isIgnoreExitValue = true
                }
            if (result.exitValue != 0) {
                return false
            }
            val parts =
                output
                    .toString(Charsets.UTF_8)
                    .trim()
                    .split(".")
            val major = parts.getOrNull(0)?.toIntOrNull() ?: return false
            val minor = parts.getOrNull(1)?.toIntOrNull() ?: return false
            return major > 1 || (major == 1 && minor >= 4)
        }

        private fun resolveBunExecutable(): File {
            val isWindows =
                System
                    .getProperty("os.name", "")
                    .lowercase(Locale.ROOT)
                    .contains("win")
            val binaryNames = if (isWindows) listOf("bun.exe", "bun.cmd", "bun") else listOf("bun")
            val searchDirs = mutableListOf<File>()
            System
                .getenv("BUN_INSTALL")
                ?.takeIf { it.isNotBlank() }
                ?.let { searchDirs.add(File(it, "bin")) }
            System
                .getenv("PATH")
                ?.split(File.pathSeparator)
                ?.filter { it.isNotBlank() }
                ?.forEach { searchDirs.add(File(it)) }
            System
                .getProperty("user.home")
                ?.takeIf { it.isNotBlank() }
                ?.let { searchDirs.add(File(it, ".bun/bin")) }

            val seenPaths = mutableSetOf<String>()
            for (dir in searchDirs) {
                for (name in binaryNames) {
                    val candidate = File(dir, name)
                    if (seenPaths.add(candidate.absolutePath) && candidate.isFile && candidate.canExecute()) {
                        if (isSupportedBunVersion(candidate)) {
                            return candidate
                        }
                    }
                }
            }
            throw GradleException(
                "Bun >= 1.4.0 is required to run Vue unit tests and was not found on PATH, BUN_INSTALL/bin, or ~/.bun/bin.",
            )
        }

        @TaskAction
        fun testVue() {
            val vueDir = vueDirectory.get().asFile
            val reportDirectory = reportsDir.get().asFile
            reportDirectory.mkdirs()

            val bunExecutable = resolveBunExecutable()
            val bunBinDir = bunExecutable.parentFile.absolutePath
            val currentPath = System.getenv("PATH").orEmpty()
            val updatedPath =
                if (currentPath.isEmpty()) {
                    bunBinDir
                } else {
                    "$bunBinDir${File.pathSeparator}$currentPath"
                }

            val lockfile = File(vueDir, "bun.lock")
            val nodeModulesDir = File(vueDir, "node_modules")
            val lockStamp = File(nodeModulesDir, ".bun.lock.synced")
            val needsInstall =
                !nodeModulesDir.isDirectory ||
                    !lockStamp.isFile ||
                    !lockfile.readBytes().contentEquals(lockStamp.readBytes())
            if (needsInstall) {
                execOperations.exec {
                    workingDir = vueDir
                    environment("PATH", updatedPath)
                    commandLine(bunExecutable.absolutePath, "install", "--frozen-lockfile")
                }
                lockfile.copyTo(lockStamp, overwrite = true)
            }

            execOperations.exec {
                workingDir = vueDir
                environment("PATH", updatedPath)
                commandLine(bunExecutable.absolutePath, "run", "test")
            }

            File(reportDirectory, "result.stamp").writeText("passed\n")
        }
    }

val testVue =
    tasks.register<TestVueTask>("testVue") {
        vueTestSources.from(
            fileTree("vue/src"),
            fileTree("vue/tests/unit"),
            fileTree("vue") {
                include("tsconfig*.json")
            },
            "vue/package.json",
            "vue/bun.lock",
            "vue/bunfig.toml",
            "vue/vitest.config.ts",
        )
        vueDirectory.set(layout.projectDirectory.dir("vue"))
        reportsDir.set(layout.buildDirectory.dir("reports/vue-tests"))
    }

abstract class InstallGitHooksTask
    @Inject
    constructor(
        private val execOperations: ExecOperations
    ) : DefaultTask() {
        @get:Input
        abstract val ciEnvironment: Property<Boolean>

        @get:Input
        abstract val gitDirectoryPresent: Property<Boolean>

        init {
            group = "setup"
            description = "Configures git core.hooksPath to use repository .githooks"
        }

        @TaskAction
        fun installGitHooks() {
            if (ciEnvironment.get() || !gitDirectoryPresent.get()) {
                return
            }
            execOperations.exec {
                commandLine("git", "config", "--local", "core.hooksPath", ".githooks")
            }
        }
    }
tasks.register<InstallGitHooksTask>("installGitHooks") {
    ciEnvironment.set(
        providers
            .environmentVariable("CI")
            .map { it.isNotBlank() }
            .orElse(false)
    )
    gitDirectoryPresent.set(
        layout.projectDirectory
            .dir(".git")
            .asFile
            .exists()
    )
}

tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

val usePrebuiltFrontend =
    providers
        .gradleProperty("prebuiltFrontend")
        .map { it.toBoolean() }
        .orElse(
            providers
                .environmentVariable("CI")
                .map { ci ->
                    val indexHtml =
                        layout.projectDirectory
                            .file("vue/dist/index.html")
                            .asFile
                    ci.isNotBlank() && indexHtml.isFile
                }.orElse(false)
        )

tasks.named<BootJar>("bootJar") {
    val frontendDist =
        if (usePrebuiltFrontend.get()) {
            layout.projectDirectory.dir("vue/dist")
        } else {
            buildVue.flatMap { it.distDir }
        }
    val frontendIndexHtml =
        layout.projectDirectory
            .file("vue/dist/index.html")
            .asFile
    bootInf {
        into("classes/static") {
            from(frontendDist)
        }
    }
    doFirst {
        if (!frontendIndexHtml.isFile) {
            throw GradleException(
                "Frontend build output missing at ${frontendIndexHtml.path}. Run './gradlew buildVue' or provide prebuilt assets in vue/dist."
            )
        }
    }
}

tasks.named<BootRun>("bootRun") {
    dependsOn(buildVue)
    systemProperty(
        "spring.web.resources.static-locations",
        "classpath:/META-INF/resources/,classpath:/resources/,classpath:/static/,classpath:/public/,file:./vue/dist/",
    )
}

springBoot {
    buildInfo {
        excludes.set(setOf("time"))
    }
}
