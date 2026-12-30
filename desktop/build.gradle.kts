plugins {
    kotlin("jvm")
    application
}

kotlin {
    jvmToolchain(17)
}

application {
    mainClass.set("com.vapk.desktop.MainKt")
}

dependencies {
    implementation(project(":core"))
    implementation("com.formdev:flatlaf:3.5.4")
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    systemProperty("java.awt.headless", "true")
}

tasks.register<Jar>("fatJar") {
    group = "build"
    description = "Builds a self-contained desktop jar for the Windows installer"
    archiveBaseName.set("vapk-desktop")
    archiveVersion.set("")
    manifest {
        attributes["Main-Class"] = "com.vapk.desktop.MainKt"
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(sourceSets.main.get().output)
    dependsOn(configurations.runtimeClasspath)
    from({
        configurations.runtimeClasspath.get()
            .filter { it.name.endsWith(".jar") }
            .map { zipTree(it) }
    }) {
        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
    }
}
