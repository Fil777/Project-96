// Один модуль на весь курс. Примеры лежат плоско в examples/, по файлу на пример,
// без пакетов: так требуют компактные исходники Java (JEP 512) и так короче листинг.
//
// Запуск примера:  ./gradlew ex001
// Задача на каждый файл заводится сама — этот файл под новый урок править не нужно.

plugins { java }

java { toolchain { languageVersion = JavaLanguageVersion.of(26) } }

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.add("-Xlint:deprecation") // JEP 512 support
    options.compilerArgs.add("--enable-preview")   // JEP 512 support
}

// убираем надоедливые warnings от JVM
tasks.withType<JavaExec>().configureEach {
    jvmArgs = listOf(
        "--sun-misc-unsafe-memory-access=allow",
        "--enable-native-access=ALL-UNNAMED"
    )
} //Fil

sourceSets.main { java.setSrcDirs(listOf("programs")) }

repositories { mavenCentral() }

dependencies {
    implementation(libs.langchain4j)
    implementation(libs.langchain4j.ollama)
    implementation(libs.langchain4j.open.ai)
    implementation(libs.jackson.databind)
    implementation(libs.langchain4j.qdrant)
    implementation(libs.langchain4j.mcp)
    implementation(libs.mcp.core)
    implementation(libs.opentelemetry.sdk)
    implementation(libs.opentelemetry.exporter.otlp)
    runtimeOnly(libs.slf4j.nop)
}

// Fil
listOf("programs" to "programs").forEach { (dir, groupName) ->
    file(dir).listFiles()?.filter { it.name.endsWith(".java") }?.sorted()?.forEach { f ->
        val cls = f.name.removeSuffix(".java")
        tasks.register<JavaExec>(cls.take(5).lowercase()) {
            group = groupName
            description = "Запуск $cls"
            mainClass = cls
            classpath = sourceSets["main"].runtimeClasspath
            standardInput = System.`in`   // консольные примеры интерактивны
        }
    }
}

// Pr96 — рефакторинг: файлы в поддиректориях
mapOf(
    "Pr961McpServer" to "server.McpServer",
    "Pr962HttpAgent" to "agent.HttpAgent",
    "Pr963McpReader" to "client.McpReader"
).forEach { (taskName, cls) ->
    val desc = when (taskName) {
        "Pr961McpServer" -> "MCP-сервер инструментов школы"
        "Pr962HttpAgent" -> "HTTP-агент с инструментами MCP"
        "Pr963McpReader" -> "CLI-клиент к MCP-серверу"
        else -> ""
    }
    tasks.register<JavaExec>(taskName.take(5).lowercase()) {
        group = "pr96"
        description = desc
        mainClass = cls
        classpath = sourceSets["main"].runtimeClasspath
        standardInput = System.`in`
    }
}

