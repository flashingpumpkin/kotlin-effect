pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "kotlin-effect"

include("effect-core", "effect-test", "effect-spring", "effect-exposed", "effect-jedis", "examples")
