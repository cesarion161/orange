buildscript {
    repositories { mavenCentral() }
    dependencies {
        // Used at build time by the jOOQ codegen task to spin up an ephemeral
        // Postgres + run Flyway against it before invoking the generator.
        // embedded-postgres ships native Postgres binaries — no Docker required
        // for builds. (Tests still use Testcontainers; this is build-time only.)
        classpath("io.zonky.test:embedded-postgres:2.1.0")
        // 18.6.0, not 18.0.0: the 18.0.0 darwin-arm64v8 artifact ships x86_64 binaries,
        // which fail with "Bad CPU type" on Apple Silicon without Rosetta. 18.6.0 is universal.
        classpath(platform("io.zonky.test.postgres:embedded-postgres-binaries-bom:18.6.0"))
        classpath("io.zonky.test.postgres:embedded-postgres-binaries-darwin-amd64")
        classpath("io.zonky.test.postgres:embedded-postgres-binaries-darwin-arm64v8")
        classpath("io.zonky.test.postgres:embedded-postgres-binaries-linux-amd64")
        classpath("io.zonky.test.postgres:embedded-postgres-binaries-linux-arm64v8")
        classpath("org.flywaydb:flyway-core:11.1.0")
        classpath("org.flywaydb:flyway-database-postgresql:11.1.0")
        classpath("org.postgresql:postgresql:42.7.5")
    }
}

plugins {
    java
    id("org.springframework.boot") version "4.0.9"
    id("io.spring.dependency-management") version "1.1.7"
    id("nu.studer.jooq") version "10.0"
    // The web app (orange/web): its own Node, so a build never depends on the host's.
    id("com.github.node-gradle.node") version "7.1.0"
}

group = "org.dev"
version = "0.0.1-SNAPSHOT"
description = "orange"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(27)
    }
}

repositories {
    mavenCentral()
}


dependencies {
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.springframework.boot:spring-boot-starter-jooq")
    implementation("org.springframework.boot:spring-boot-starter-opentelemetry")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.flywaydb:flyway-database-postgresql")
    implementation("org.kohsuke:github-api:1.330")
    // Worker MCP endpoint (/mcp/worker): the SDK's stateless servlet transport, with Jackson 2
    // bindings to match the rest of the code base.
    implementation("io.modelcontextprotocol.sdk:mcp-core:2.1.0")
    implementation("io.modelcontextprotocol.sdk:mcp-json-jackson2:2.1.0")
    compileOnly("org.projectlombok:lombok")
    developmentOnly("org.springframework.boot:spring-boot-devtools")
    developmentOnly("org.springframework.boot:spring-boot-docker-compose")
    runtimeOnly("io.micrometer:micrometer-registry-prometheus")
    // Postgres driver: needed at compile time so PgListenerService can use the
    // vendor-specific PGConnection / PGNotification types for LISTEN/NOTIFY.
    implementation("org.postgresql:postgresql")
    annotationProcessor("org.springframework.boot:spring-boot-configuration-processor")
    annotationProcessor("org.projectlombok:lombok")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-actuator-test")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
    testImplementation("org.springframework.boot:spring-boot-starter-jooq-test")
    testImplementation("org.springframework.boot:spring-boot-starter-opentelemetry-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.springframework.security:spring-security-test")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testCompileOnly("org.projectlombok:lombok")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testAnnotationProcessor("org.projectlombok:lombok")

    // jOOQ code generator runs against the embedded Postgres provisioned in
    // the generateJooq doFirst (see below). It only needs the JDBC driver here.
    jooqGenerator("org.postgresql:postgresql")
}

// The jOOQ Gradle plugin defaults to a newer jOOQ codegen than Spring Boot's BOM
// pins for jooq/jooq-meta, which causes NoSuchMethodError between the two. Pin
// every org.jooq:* artifact on the codegen classpath to the BOM-managed version.
configurations.named("jooqGenerator") {
    resolutionStrategy.eachDependency {
        if (requested.group == "org.jooq") useVersion("3.19.32")
    }
}


// Load .env into the bootRun task and tests so secrets stay out of source/control
// while still being picked up by `./gradlew bootRun` and `./gradlew test`.
fun parseDotEnv(): Map<String, String> {
    val f = file(".env")
    if (!f.exists()) return emptyMap()
    return f.readLines()
        .map { it.trim() }
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .mapNotNull { line ->
            val idx = line.indexOf('=')
            if (idx < 1) null
            else {
                val key = line.substring(0, idx).trim()
                val rawValue = line.substring(idx + 1).trim()
                val value = when {
                    rawValue.startsWith("\"") && rawValue.endsWith("\"") -> rawValue.substring(1, rawValue.length - 1)
                    rawValue.startsWith("'") && rawValue.endsWith("'") -> rawValue.substring(1, rawValue.length - 1)
                    else -> rawValue
                }
                key to value
            }
        }
        .toMap()
}

// orange's layer of every worker image: the image builder reads it from the classpath.
tasks.named<ProcessResources>("processResources") {
    from("worker") {
        include("orange-layer.Dockerfile", "entry")
        into("worker")
    }
}

tasks.named<org.springframework.boot.gradle.tasks.run.BootRun>("bootRun") {
    parseDotEnv().forEach { (k, v) -> environment(k, v) }
}

tasks.withType<Test> {
    // The operator's own orange settings (the plugin's ORANGE_URL and ORANGE_API_TOKEN, …) stay out of
    // the suite: Spring reads ORANGE_API_TOKEN as orange.api.token, and every test would then want it.
    environment.keys.filter { it.startsWith("ORANGE_") }.toList().forEach { environment.remove(it) }
    // Docker Desktop on macOS publishes its socket under the user dir.
    // Testcontainers checks /var/run/docker.sock by default, so point it explicitly.
    val userSocket = file("${System.getProperty("user.home")}/.docker/run/docker.sock")
    if (userSocket.exists()) {
        environment("DOCKER_HOST", "unix://${userSocket.absolutePath}")
        environment("TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE", userSocket.absolutePath)
    }
}

// ──────────────────────────── jOOQ codegen ────────────────────────────
// At build time we spin up an embedded Postgres 18 (no Docker required), run
// our Flyway migrations against it, and point jOOQ at it. This handles every
// Postgres-specific feature we use (uuidv7(), PL/pgSQL trigger functions,
// JSONB, partial indexes). embedded-postgres bundles native binaries.
// Tests still use Testcontainers — this affects only build-time codegen.
// macOS ships with a tiny shared-memory cap (sysctl kern.sysv.shmall=1024 pages,
// ~4MB) that's well below postgres's default shared_buffers of 128MB. Override
// to 16MB so initdb succeeds on a stock macOS without sudo gymnastics. Linux
// CI doesn't care but the override is harmless there too.
val codegenPg by lazy {
    io.zonky.test.db.postgres.embedded.EmbeddedPostgres.builder()
        .setServerConfig("shared_buffers", "16MB")
        .setServerConfig("max_connections", "20")
        .start()
}

jooq {
    configurations {
        create("main") {
            generateSchemaSourceOnCompilation.set(true)
            jooqConfiguration.apply {
                logging = org.jooq.meta.jaxb.Logging.WARN
                jdbc.apply {
                    driver = "org.postgresql.Driver"
                    // Real values are injected in generateJooq's doFirst once
                    // the container is up; placeholders here keep the plugin
                    // happy at configuration time.
                    url = "jdbc:postgresql://placeholder/placeholder"
                    user = "placeholder"
                    password = "placeholder"
                }
                generator.apply {
                    name = "org.jooq.codegen.JavaGenerator"
                    database.apply {
                        name = "org.jooq.meta.postgres.PostgresDatabase"
                        inputSchema = "public"
                        excludes = "flyway_schema_history"
                    }
                    generate.apply {
                        isDeprecated = false
                        isRecords = true
                        isFluentSetters = true
                        isJavaTimeTypes = true
                    }
                    target.apply {
                        packageName = "com.ai.orange.db.jooq"
                        directory = "build/generated/sources/jooq/main/java"
                    }
                }
            }
        }
    }
}

tasks.named("generateJooq") {
    doFirst {
        val pg = codegenPg
        val ds = pg.getPostgresDatabase()
        val jdbcUrl = pg.getJdbcUrl("postgres", "postgres")

        org.flywaydb.core.Flyway.configure()
            .dataSource(ds)
            .locations("filesystem:${projectDir}/src/main/resources/db/migration")
            .load()
            .migrate()

        val cfg = (project.extensions.getByName("jooq") as nu.studer.gradle.jooq.JooqExtension)
            .configurations.getByName("main").jooqConfiguration
        cfg.jdbc = org.jooq.meta.jaxb.Jdbc().apply {
            driver = "org.postgresql.Driver"
            url = jdbcUrl
            user = "postgres"
            password = "postgres"
        }
    }
    doLast {
        codegenPg.close()
    }
}

// Default test run: everything except tests tagged "live" (real Claude Code or a
// running LiteLLM). Run those explicitly with `./gradlew liveTest`.
tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("live") }
    // DeployerScriptIT runs the supervisor's script: a change to it is a change to the tests.
    inputs.dir("../deploy/vps").withPropertyName("deployVps").withPathSensitivity(PathSensitivity.RELATIVE)
}

tasks.register<Test>("liveTest") {
    description = "Runs tests tagged 'live' (real Claude Code subscription / running LiteLLM)."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("live") }
    shouldRunAfter(tasks.named("test"))
    // Live tests read CLAUDE_CODE_OAUTH_TOKEN / LITELLM_MASTER_KEY from orange/.env,
    // so the secrets never have to appear on a command line.
    parseDotEnv().forEach { (k, v) -> environment(k, v) }
}

// ──────────────────────────── the web app ────────────────────────────
// The steering chats app (steering-chats spec §8.6) lives in web/. Gradle downloads Node 22 LTS,
// runs `npm ci`, `npm run build` (tsc + vite) and `npm test` (Vitest), and puts web/dist on the
// main classpath under static/app, where AppPageConfig serves it. It goes in as an output dir of
// its own, not into build/resources/main, so the Java tests can leave it out: they serve their own
// stub (src/test/resources/static/app/index.html) and assert that missing files are 404s, which
// the built app's manifest would otherwise answer. The jar and bootRun carry the built app.
node {
    download = true
    version = "22.24.0"
    npmInstallCommand = "ci"
    nodeProjectDir = file("web")
}

val webSources = files(
    "web/src", "web/public", "web/index.html", "web/package.json", "web/package-lock.json",
    "web/vite.config.ts", "web/tsconfig.json",
)

val webBuild = tasks.register<com.github.gradle.node.npm.task.NpmTask>("webBuild") {
    description = "Builds the web app (tsc + vite) into web/dist."
    group = "build"
    dependsOn(tasks.named("npmInstall"))
    args = listOf("run", "build")
    inputs.files(webSources)
    outputs.dir("web/dist")
}

val webOut = layout.buildDirectory.dir("web-resources")

val webResources = tasks.register<Sync>("webResources") {
    description = "Puts the built web app at static/app on the main classpath."
    from(webBuild) { into("static/app") }
    into(webOut)
}

sourceSets.main { output.dir(mapOf("builtBy" to webResources), webOut) }

val webTest = tasks.register<com.github.gradle.node.npm.task.NpmTask>("webTest") {
    description = "Runs the web app's unit tests (Vitest)."
    group = "verification"
    dependsOn(tasks.named("npmInstall"))
    args = listOf("test")
    inputs.files(webSources)
    val stamp = layout.buildDirectory.file("web-test/passed")
    outputs.file(stamp)
    doLast { stamp.get().asFile.apply { parentFile.mkdirs(); writeText("ok\n") } }
}

tasks.named<Test>("test") {
    dependsOn(webTest)
    classpath = classpath.minus(files(webOut))
}

// bootTestRun runs on the test classpath, whose stub index.html would hide the built app.
tasks.named<org.springframework.boot.gradle.tasks.run.BootRun>("bootTestRun") {
    classpath = files(webOut) + classpath
}
