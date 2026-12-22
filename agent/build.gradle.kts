plugins {
    id("theseus.application")
    id("theseus.serialization")
}

application {
    mainClass = "theseus.agent.MainKt"
}

dependencies {
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.mcp.sdk.client)
    implementation(libs.tgbotapi)
    implementation(libs.hikari)
    implementation(libs.postgresql)
    implementation(libs.flyway.core)
    implementation(libs.flyway.postgresql)
    runtimeOnly(libs.logback)

    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.client.mock)
    // Eval использует настоящий домен core только в тестовом classpath.
    testImplementation(project(":core"))
    testImplementation(libs.ktor.server.test.host)
    testImplementation(platform(libs.testcontainers.bom))
    testImplementation(libs.testcontainers.postgresql)
}

testing {
    suites {
        register<JvmTestSuite>("integrationTest") {
            useJUnitJupiter(libs.versions.junit)
            dependencies {
                implementation(project())
                implementation(libs.kotlinx.coroutines.test)
                implementation(platform(libs.testcontainers.bom))
                implementation(libs.testcontainers.postgresql)
                implementation(libs.testcontainers.junit)
                implementation(libs.hikari)
                implementation(libs.kotlinx.serialization.json)
                runtimeOnly(libs.logback)
            }
            targets.all { testTask.configure { shouldRunAfter(tasks.test) } }
        }
    }
}
tasks.check { dependsOn(testing.suites.named("integrationTest")) }

tasks.test { useJUnitPlatform { excludeTags("expense-trips") } }
val expenseTripsTest =
    tasks.register<Test>("expenseTripsTest") {
        group = "verification"
        description = "Сквозные сценарии поездок с PostgreSQL и записанными ответами инструментов"
        testClassesDirs =
            sourceSets.test
                .get()
                .output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        useJUnitPlatform { includeTags("expense-trips") }
        shouldRunAfter(tasks.test)
    }
tasks.check { dependsOn(expenseTripsTest) }

// Платный прогон запускается явно; build только компилирует раннер и проверяет его фейками.
tasks.register<JavaExec>("eval") {
    group = "verification"
    description = "Eval: validate, smoke, expense-feedback, expense-trips, expense-steps, run или report"
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "theseus.agent.eval.EvalMainKt"
    workingDir = rootProject.projectDir
}
