import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.spring) apply false
    alias(libs.plugins.spring.boot) apply false
    alias(libs.plugins.dokka)
    alias(libs.plugins.maven.publish) apply false
}

dependencies {
    dokka(project(":effect-core"))
    dokka(project(":effect-test"))
    dokka(project(":effect-spring"))
    dokka(project(":effect-exposed"))
    dokka(project(":effect-jedis"))
}

dokka {
    moduleName.set("kotlin-effect")
    dokkaPublications.configureEach {
        failOnWarning.set(true)
    }
}

subprojects {
    plugins.withId("org.jetbrains.dokka") {
        extensions.configure<org.jetbrains.dokka.gradle.DokkaExtension> {
            dokkaPublications.configureEach {
                failOnWarning.set(true)
            }
            dokkaSourceSets.configureEach {
                reportUndocumented.set(true)
                sourceLink {
                    localDirectory.set(projectDir.resolve("src/main/kotlin"))
                    remoteUrl("https://github.com/flashingpumpkin/kotlin-effect/tree/main/${project.name}/src/main/kotlin")
                    remoteLineSuffix.set("#L")
                }
            }
        }
    }
}

abstract class VerifyNoSuspension : DefaultTask() {
    @get:InputFiles
    abstract val classes: ConfigurableFileCollection

    @get:Input
    abstract val runtimeArtifacts: ListProperty<String>

    @TaskAction
    fun verify() {
        val continuation = "kotlin/coroutines/Continuation".toByteArray()
        val suspendingClasses = classes.asFileTree
            .matching { include("**/*.class") }
            .files
            .filter { it.readBytes().containsSequence(continuation) }
            .map { it.name }
        val coroutineArtifacts = runtimeArtifacts.get().filter { it.startsWith("kotlinx-coroutines") }
        if (suspendingClasses.isNotEmpty() || coroutineArtifacts.isNotEmpty()) {
            throw GradleException(
                "kotlin-effect must not suspend. Suspending classes: $suspendingClasses. Coroutine artifacts: $coroutineArtifacts",
            )
        }
    }

    private fun ByteArray.containsSequence(needle: ByteArray): Boolean =
        (0..size - needle.size).any { start -> needle.indices.all { this[start + it] == needle[it] } }
}

val coroutineFreeModules = setOf("effect-core", "effect-test", "effect-spring")

allprojects {
    group = "io.effectivelabs"
}

subprojects {
    plugins.withId("maven-publish") {
        extensions.configure<PublishingExtension> {
            repositories {
                maven {
                    name = "GitHubPackages"
                    url = uri("https://maven.pkg.github.com/flashingpumpkin/kotlin-effect")
                    credentials {
                        username = providers.environmentVariable("GITHUB_ACTOR").orNull
                        password = providers.environmentVariable("GITHUB_TOKEN").orNull
                    }
                }
            }
            publications.withType<MavenPublication>().configureEach {
                pom {
                    name.set(project.name)
                    description.set("Typed, composable effects for Kotlin on the JVM. Nothing suspends.")
                    url.set("https://flashingpumpkin.github.io/kotlin-effect/")
                    licenses {
                        license {
                            name.set("Apache-2.0")
                            url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                            distribution.set("repo")
                        }
                    }
                    developers {
                        developer {
                            id.set("flashingpumpkin")
                            name.set("Alen Mujezinovic")
                            url.set("https://github.com/flashingpumpkin")
                        }
                    }
                    scm {
                        url.set("https://github.com/flashingpumpkin/kotlin-effect")
                        connection.set("scm:git:https://github.com/flashingpumpkin/kotlin-effect.git")
                        developerConnection.set("scm:git:ssh://git@github.com/flashingpumpkin/kotlin-effect.git")
                    }
                }
            }
        }
    }

    plugins.withId("com.vanniktech.maven.publish") {
        extensions.configure<com.vanniktech.maven.publish.MavenPublishBaseExtension> {
            publishToMavenCentral()
            signAllPublications()
        }
    }
}

subprojects {
    plugins.withId("maven-publish") {
        tasks.withType<Jar>().configureEach {
            from(rootProject.files("LICENSE", "NOTICE")) {
                into("META-INF")
            }
        }
    }
}

subprojects {
    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<KotlinJvmProjectExtension> {
            jvmToolchain(21)
            compilerOptions {
                allWarningsAsErrors.set(true)
            }
        }

        dependencies {
            "testImplementation"(platform(rootProject.libs.junit.bom))
            "testImplementation"(rootProject.libs.junit.jupiter)
            "testImplementation"(rootProject.libs.kotlin.test)
            "testRuntimeOnly"(rootProject.libs.junit.launcher)
        }

        tasks.withType<Test>().configureEach {
            useJUnitPlatform()
            systemProperty("junit.jupiter.execution.timeout.default", "60s")
            testLogging {
                events("failed")
                exceptionFormat = TestExceptionFormat.FULL
            }
        }

        val sourceSets = extensions.getByType<SourceSetContainer>()
        val verifyNoSuspension = tasks.register<VerifyNoSuspension>("verifyNoSuspension") {
            group = "verification"
            description = "Fails if any class suspends, or if kotlinx-coroutines reaches the runtime classpath of a coroutine-free module."
            classes.from(sourceSets.named("main").map { it.output.classesDirs })
            runtimeArtifacts.set(
                configurations.named("runtimeClasspath").map { classpath ->
                    if (project.name in coroutineFreeModules) classpath.resolvedConfiguration.resolvedArtifacts.map { it.name } else emptyList()
                },
            )
        }
        tasks.named("check") { dependsOn(verifyNoSuspension) }
    }
}
