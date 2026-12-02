plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf("-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi")
    }
}

val nativeLibDir = layout.projectDirectory.dir("native/windows-x86_64")

application {
    mainClass.set("dev.imirror.desktop.MainKt")
    applicationDefaultJvmArgs = listOf(
        "-Djava.library.path=${nativeLibDir.asFile.absolutePath}",
        "-Dsun.java2d.d3d=true",
        "-Dsun.java2d.uiScale.enabled=true",
        "-Xmx1024m"
    )
}

dependencies {
    implementation(project(":airplay-core"))
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.jmdns)
    implementation(libs.flatlaf)
    implementation(libs.bytedeco.ffmpeg)
    implementation("org.bytedeco:ffmpeg:${libs.versions.ffmpeg.get()}:windows-x86_64")
    implementation(libs.bytedeco.javacpp)
    implementation("org.bytedeco:javacpp:${libs.versions.javacpp.get()}:windows-x86_64")

    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.jar {
    archiveFileName.set("desktop.jar")
    manifest {
        attributes["Main-Class"] = "dev.imirror.desktop.MainKt"
    }
}

tasks.register<JavaExec>("generateWindowsIcon") {
    dependsOn(tasks.classes)
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("dev.imirror.desktop.ui.IconExporterKt")
    args(layout.buildDirectory.file("iMirror.ico").get().asFile.absolutePath)
}

tasks.register<JavaExec>("verifyNativeJni") {
    dependsOn(tasks.classes)
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("dev.imirror.desktop.NativeVerifyKt")
    jvmArgs("-Djava.library.path=${nativeLibDir.asFile.absolutePath}")
}

tasks.register<Copy>("stageJpackageInput") {
    dependsOn(tasks.jar)
    val outDir = layout.buildDirectory.dir("jpackage-input")
    doFirst {
        outDir.get().asFile.deleteRecursively()
    }
    from(tasks.jar.get().archiveFile)
    from(configurations.runtimeClasspath)
    from(nativeLibDir) {
        include("*.dll")
    }
    into(outDir)
}
