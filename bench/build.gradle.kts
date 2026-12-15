plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

kotlin { jvmToolchain(21) }

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

sourceSets.main {
    java.srcDir("../core/wire/src/main/java")
    java.include("io/github/leset0ng/hyperpodsxl/hook/LogRedactor.java")
    java.include("io/github/leset0ng/hyperpodsxl/hook/DiagnosticLogBuffer.java")
}

dependencies {
    implementation(project(":core:protocol"))
}

application {
    mainClass.set("bench.BenchMainKt")
}

/** Self-contained jar for dexing and running the same benchmarks on an Android device. */
tasks.register<Jar>("deviceJar") {
    archiveFileName.set("hyperpods-bench.jar")
    destinationDirectory.set(layout.buildDirectory.dir("device"))
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest { attributes["Main-Class"] = "bench.BenchMainKt" }
    from(sourceSets.main.get().output)
    from(configurations.runtimeClasspath.get().map { if (it.isDirectory) it else zipTree(it) })
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/MANIFEST.MF")
}
