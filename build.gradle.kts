plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.20"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "fr.codafine"
version = "0.4.10"

repositories {
    mavenCentral()
    intellijPlatform { defaultRepositories() }
}

// Compile with whatever JDK runs Gradle (PyCharm's bundled JBR works), but target Java 21.
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21) } }
java { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21 }

dependencies {
    testImplementation("junit:junit:4.13.2")
    intellijPlatform {
        local(providers.gradleProperty("localIde"))
        bundledPlugin("com.intellij.modules.jcef")
    }
}

intellijPlatform {
    buildSearchableOptions = false
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "251"
            untilBuild = provider { null }
        }
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
}

// ./gradlew runIde -PopenProject=/path/to/repo  → the sandbox PyCharm opens that project
tasks.named<org.jetbrains.intellij.platform.gradle.tasks.RunIdeTask>("runIde") {
    providers.gradleProperty("openProject").orNull?.let { args(it.split(" ")) }
}

tasks.test { listOf("dumpPreview", "dumpRoot", "dumpFile").forEach { k -> System.getProperty(k)?.let { systemProperty(k, it) } } }
