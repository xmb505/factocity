// Factocity / 河童模拟器 · 引擎 Phase A
// Kotlin/JVM 21 + Ktor 3 SSE + Jackson（不引 serialization 编译器插件）
// 网络受限：Maven 全部走阿里云镜像（repo1.maven.org 实测 ~80KB/s）
buildscript {
    repositories {
        maven("https://maven.aliyun.com/repository/public")
        mavenCentral()
    }
    dependencies {
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.1.0")
    }
}

apply(plugin = "org.jetbrains.kotlin.jvm")
apply(plugin = "application")

repositories {
    maven("https://maven.aliyun.com/repository/public")
    mavenCentral()
}

dependencies {
    add("implementation", "io.ktor:ktor-server-core:3.0.3")
    add("implementation", "io.ktor:ktor-server-netty:3.0.3")
    add("implementation", "io.ktor:ktor-server-sse:3.0.3")
    add("implementation", "org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    add("implementation", "com.fasterxml.jackson.module:jackson-module-kotlin:2.18.2")
}

configure<JavaPluginExtension> {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
}

configure<org.gradle.api.plugins.JavaApplication> {
    mainClass.set("io.factocity.sim.MainKt")
    applicationDefaultJvmArgs = listOf("-XX:+UseSerialGC", "-Xms48m", "-Xmx256m")
}
