plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.spring.boot)
}

springBoot {
    mainClass.set("shop.ShopApplicationKt")
}

dependencies {
    implementation(platform(libs.spring.boot.bom))
    implementation(project(":effect-core"))
    implementation(project(":effect-spring"))
    implementation(project(":effect-exposed"))
    implementation(libs.spring.boot.starter.webmvc)
    implementation(libs.jackson.module.kotlin)
    runtimeOnly(libs.h2)

    testImplementation(platform(libs.spring.boot.bom))
    testImplementation(project(":effect-test"))
    testImplementation(project(":effect-jedis"))
    testImplementation(testFixtures(project(":effect-jedis")))
    testImplementation(libs.spring.boot.starter.webmvc.test)
    testImplementation(libs.spring.jdbc)
    testImplementation(libs.spring.security.core)
    testImplementation(libs.micrometer.context.propagation)
    testImplementation(libs.h2)
}

configurations.testImplementation {
    exclude(group = "org.mockito")
}

tasks.register<JavaExec>("runStandaloneCheckout") {
    group = "application"
    description = "Runs the checkout wired by hand, without a container."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("shop.StandaloneCheckoutKt")
}
