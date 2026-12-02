import org.jetbrains.dokka.base.DokkaBase
import org.jetbrains.dokka.base.DokkaBaseConfiguration
import org.jetbrains.dokka.versioning.VersioningConfiguration
import org.jetbrains.dokka.versioning.VersioningPlugin

// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.detekt) apply false
    alias(libs.plugins.dokka)
    alias(libs.plugins.roborazzi) apply false
    alias(libs.plugins.openapi.generator) apply false
    alias(libs.plugins.binary.compatibility.validator)
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.vanniktech.maven.publish) apply false
    alias(libs.plugins.compose.compiler) apply false
}

buildscript {
    dependencies {
        classpath("org.jetbrains.dokka:dokka-base:1.9.20")
        classpath("org.jetbrains.dokka:versioning-plugin:1.9.20")

        /**
         * Aligning all Jackson modules through the BOM to avoid a conflict between the versions
         * used by Dokka and OpenAPI Generator, and to pick up security fixes.
         */
        classpath(platform("com.fasterxml.jackson:jackson-bom:2.18.11"))
    }
}

dependencies {
    dokkaHtmlMultiModulePlugin("org.jetbrains.dokka:versioning-plugin:1.9.20")
    dokkaHtmlMultiModulePlugin("org.jetbrains.dokka:android-documentation-plugin:1.9.20")
}

apiValidation {

    /**
     * Sub-projects that are excluded from API validation
     */
    ignoredProjects.addAll(listOf("demo-app", "uitestutils"))
}

val isTagBuild: Boolean = System.getenv("BUILDKITE_TAG")?.isNotEmpty() == true

val rawSdkVersion = providers.exec {
    commandLine("git", "describe", "--tags")
}.standardOutput.asText.get().trim()

extra["sdkVersion"] = rawSdkVersion + if (isTagBuild) "" else "-SNAPSHOT" // Add -SNAPSHOT suffix once 0.31.0 version is released

tasks.dokkaHtmlMultiModule {
    notCompatibleWithConfigurationCache("https://github.com/Kotlin/dokka/issues/2231")
    val mainDir = projectDir.resolve("docs/dokka/") // docs/dokka/
    val historyDir = mainDir.resolve("history/") // docs/dokka/history/ - all versions
    val currentDir = mainDir.resolve("current/") // docs/dokka/current/ - what we'll serve in github pages
    val newVersionDir = historyDir.resolve(rawSdkVersion) // docs/dokka/history/x.x.x/ - new version

    moduleName.set("Gravatar Android SDK")
    outputDirectory.set(newVersionDir)

    pluginConfiguration<DokkaBase, DokkaBaseConfiguration> {
        customAssets = listOf(file("./docs/images/dokka/logo-icon.svg"))
        footerMessage = "© Automattic Inc."
    }

    pluginConfiguration<VersioningPlugin, VersioningConfiguration> {
        version = rawSdkVersion
        olderVersionsDir = historyDir
    }

    doLast {
        // Delete the current directory, it will be replaced by the new version
        currentDir.deleteRecursively()
        // Copy the new version to the current directory
        newVersionDir.copyRecursively(currentDir)
        // Delete the "older" directory from the new version
        newVersionDir.resolve("older").deleteRecursively()
    }
}

/**
 * Dependabot sees every resolvable configuration, including Dokka's own runtime and plugin classpaths,
 * because `submit-gradle-dependencies.yml` submits the whole resolved build.
 */
tasks.register("checkJacksonVersions") {
    group = "verification"
    description = "Fails if any configuration in the build resolves Jackson below the patched version."
    notCompatibleWithConfigurationCache("Resolves the configurations of every project at execution time")

    val patchedVersion = "2.18.11"
    val checkedModules = setOf("jackson-core", "jackson-databind")

    doLast {
        fun String.versionParts() = split('.').map { part -> part.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        fun isBelowPatched(version: String): Boolean {
            val parts = version.versionParts()
            val floor = patchedVersion.versionParts()
            val firstDifference = parts.zip(floor).firstOrNull { (actual, required) -> actual != required }
            return firstDifference?.let { (actual, required) -> actual < required } ?: (parts.size < floor.size)
        }

        val configurations = allprojects.flatMap { project ->
            val buildscriptConfigurations = project.buildscript.configurations
                .map { "${project.path} buildscript ${it.name}" to it }
            val projectConfigurations = project.configurations.map { "${project.path} ${it.name}" to it }
            (buildscriptConfigurations + projectConfigurations).filter { (_, it) -> it.isCanBeResolved }
        }
        val violations = configurations.associate { (location, configuration) ->
            location to runCatching { configuration.incoming.resolutionResult.allComponents }
                .getOrDefault(emptySet())
                .mapNotNull { it.moduleVersion }
                .filter { it.group.startsWith("com.fasterxml.jackson") && it.name in checkedModules }
                .filter { isBelowPatched(it.version) }
                .map { "${it.group}:${it.name}:${it.version}" }
                .distinct()
        }.filterValues { it.isNotEmpty() }

        check(violations.isEmpty()) {
            "Jackson below $patchedVersion is still resolved by ${violations.size} configuration(s):\n" +
                violations.entries.joinToString("\n") { (location, modules) -> "$location: ${modules.joinToString()}" }
        }
    }
}
