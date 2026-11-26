plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.dokka)
    `java-library`
    `maven-publish`
    `jvm-test-suite`
}

kotlin {
    explicitApi()
}

dependencies {
    api(project(":effect-core"))
    api(libs.exposed.core)
    api(libs.exposed.jdbc)

    compileOnly(platform(libs.spring.boot.bom))
    compileOnly(libs.spring.boot.autoconfigure)

    testImplementation(project(":effect-test"))
    testRuntimeOnly(platform(libs.spring.boot.bom))
    testRuntimeOnly(libs.h2)
}

testing {
    suites {
        register<JvmTestSuite>("springTest") {
            useJUnitJupiter()
            dependencies {
                implementation(project())
                implementation(project(":effect-test"))
                implementation(platform(libs.spring.boot.bom))
                implementation(libs.spring.boot.autoconfigure)
                implementation(libs.spring.boot.test)
                implementation(libs.assertj.core)
                implementation(libs.h2)
                implementation(platform(libs.junit.bom))
                implementation(libs.junit.jupiter)
                implementation(libs.kotlin.test)
                runtimeOnly(libs.junit.launcher)
                runtimeOnly(libs.logback.classic)
            }
        }
    }
}

tasks.named("check") {
    dependsOn(testing.suites.named("springTest"))
}

java {
    withSourcesJar()
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
        }
    }
}
