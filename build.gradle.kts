import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import org.gradle.api.file.DuplicatesStrategy

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktor)
    jacoco
    alias(libs.plugins.sonarqube)
}

group = "kz.global"
version = "0.1.0"

application {
    mainClass.set("kz.global.api.ApplicationKt")
    applicationDefaultJvmArgs = listOf("-Dio.ktor.development=${project.ext.has("development")}")
}

kotlin {
    jvmToolchain(25)
}

repositories {
    mavenCentral()
}

val swaggerUiAssets by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}

dependencies {
    swaggerUiAssets(libs.swagger.ui)
    runtimeOnly(libs.janino)

    implementation(libs.bundles.ktor.server)
    implementation(libs.bundles.exposed)
    implementation(libs.bundles.flyway)
    implementation(libs.bundles.koin)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.datetime)
    implementation(libs.hikari)
    implementation(libs.postgresql)
    implementation(libs.logback)
    implementation(libs.logstash.logback.encoder)
    implementation(libs.ktor.server.metrics.micrometer)
    implementation(libs.micrometer.registry.prometheus)
    implementation(platform(libs.aws.bom))
    implementation(libs.aws.s3)
    implementation(libs.zstd.jni)

    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.client.cio)
    testImplementation(libs.ktor.client.websockets)
    testImplementation(libs.h2)
    testImplementation(kotlin("test-junit5"))
    testImplementation(libs.mockk)
    testImplementation(libs.koin.test)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.processResources {
    from(swaggerUiAssets.elements.map { archives -> zipTree(archives.single().asFile) }) {
        include("**/swagger-ui.css", "**/swagger-ui-bundle.js", "**/swagger-ui-bundle.js.LICENSE.txt")
        eachFile { path = "public-docs/$name" }
        includeEmptyDirs = false
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
    compilerOptions {
        freeCompilerArgs.addAll(
            "-opt-in=kotlin.uuid.ExperimentalUuidApi",
        )
    }
}

tasks.test {
    useJUnitPlatform { excludeTags("postgres") }
    jvmArgs(
        "-XX:+EnableDynamicAgentLoading",
        "-Xshare:off",
        // MockK / Byte Buddy: JDK 24+ class file versions need experimental mode until Byte Buddy catches up.
        "-Dnet.bytebuddy.experimental=true",
    )
}

tasks.register<Test>("postgresTest") {
    description = "Tests Flyway and record concurrency against a dedicated PostgreSQL database"
    group = "verification"
    val tests = sourceSets.test.get()
    testClassesDirs = tests.output.classesDirs
    classpath = tests.runtimeClasspath
    useJUnitPlatform { includeTags("postgres") }
    jvmArgs(tasks.test.get().jvmArgs.orEmpty())
    outputs.upToDateWhen { false }
}

tasks.jacocoTestReport {
    reports {
        xml.required.set(true)
        html.required.set(false)
    }
}

tasks.named("sonar") {
    dependsOn(tasks.jacocoTestReport)
}

sonar {
    properties {
        property("sonar.projectKey", "kreedzcom_kz-global-api")
        property("sonar.organization", "kreedzcom")
        property("sonar.host.url", "https://sonarcloud.io")

        property("sonar.sourceEncoding", "UTF-8")
        property("sonar.sources", "src/main/kotlin")
        property("sonar.tests", "src/test/kotlin")

        val buildDir = layout.buildDirectory.get().asFile
        property(
            "sonar.java.binaries",
            buildDir.resolve("classes/kotlin/main").absolutePath.replace('\\', '/'),
        )
        property(
            "sonar.java.test.binaries",
            buildDir.resolve("classes/kotlin/test").absolutePath.replace('\\', '/'),
        )

        val jacocoXml = tasks.jacocoTestReport.get().reports.xml.outputLocation.asFile.get()
        property(
            "sonar.coverage.jacoco.xmlReportPaths",
            jacocoXml.absolutePath.replace('\\', '/'),
        )
    }
}

ktor {
    fatJar {
        archiveFileName.set("kz-global-api.jar")
    }
}

// Flyway + flyway-database-postgresql both ship META-INF/services/org.flywaydb.core.extensibility.Plugin.
// Shadow merges must combine them or the fat jar loses classpath: location handlers (Flyway 11.13+ / Ktor 3.3+).
tasks.withType<ShadowJar>().configureEach {
    mergeServiceFiles {
        include("META-INF/services/org.flywaydb.core.extensibility.Plugin")
    }
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
}
