plugins {
    kotlin("jvm") version "2.2.0"
    kotlin("plugin.spring") version "2.2.0"
    id("org.springframework.boot") version "4.1.1"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "com.lishadunka"
version = "0.1.0-SNAPSHOT"

java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }

repositories { mavenCentral() }

extra["springModulithVersion"] = "2.1.1"

dependencyManagement {
    imports { mavenBom("org.springframework.modulith:spring-modulith-bom:${property("springModulithVersion")}") }
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.springframework.boot:spring-boot-starter-oauth2-resource-server")
    implementation("org.springframework.modulith:spring-modulith-starter-core")
    implementation("org.springframework.modulith:spring-modulith-starter-jdbc")
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-api:3.1.1")
    implementation("org.flywaydb:flyway-database-postgresql")
    implementation("tools.jackson.module:jackson-module-kotlin")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("io.minio:minio:8.6.0")
    // Distributed rate limiting (TDS §7.1) with buckets in Redis, the TDS's store for ephemeral state.
    implementation("com.bucket4j:bucket4j_jdk17-core:8.23.0")
    implementation("com.bucket4j:bucket4j_jdk17-lettuce:8.23.0")
    implementation("io.lettuce:lettuce-core") // version from the Spring Boot BOM
    runtimeOnly("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-starter-security-oauth2-resource-server-test")
    testImplementation("org.springframework.modulith:spring-modulith-starter-test")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
        allWarningsAsErrors = false
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
    // Files outside this project that tests read; without these, Gradle could reuse a stale passing result.
    inputs.file("../docs/api/openapi.json").withPropertyName("apiContract")
    inputs.file("../infra/edge/grant-test-vectors.json").withPropertyName("grantVectors")
    systemProperty("lisha.test.db.url", System.getenv("LISHA_TEST_DB_URL") ?: "jdbc:postgresql://localhost:5432/lisha_dunka_test")
    systemProperty("lisha.test.db.user", System.getenv("LISHA_TEST_DB_USER") ?: System.getProperty("user.name"))
    systemProperty("lisha.test.db.password", System.getenv("LISHA_TEST_DB_PASSWORD") ?: "")
}
