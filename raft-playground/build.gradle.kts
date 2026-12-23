// The browser playground and the online dashboard (DESIGN.md P1, P2): the Java compiled to JavaScript for GitHub Pages.
//   ./gradlew :raft-playground:site    # rebuilds docs/playground/raft.js and docs/playground/lab/; commit the result
plugins {
    id("raft.java-conventions")
    alias(libs.plugins.teavm)
}

dependencies {
    implementation(project(":raft-sim"))
    implementation(project(":raft-dashboard"))   // the Simulator and Blind bug test (BrowserLab)
    implementation(libs.teavm.jso)
    compileOnly(libs.teavm.extension.spi)
    teavm(libs.teavm.extension.spi)
    testImplementation(libs.jackson.databind)
}

// TeaVM's annotation processor declares Java 11, which -Werror rejects; the one service file is written by hand.
tasks.withType<JavaCompile>().configureEach { options.compilerArgs.add("-proc:none") }

teavm.js {
    mainClass = "com.projects.raftkv.playground.Playground"
    targetFileName = "raft.js"
    obfuscated = true
}

val lab = tasks.register<JavaExec>("lab") {
    description = "Writes the online copy of the dashboard page and the recorded benchmark runs."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "com.projects.raftkv.dashboard.SiteExport"
    args(rootDir.resolve("results").path, rootDir.resolve("docs/playground/lab").path)
}

val site = tasks.register<Copy>("site") {
    description = "Compiles the Java to JavaScript and puts everything where GitHub Pages serves it."
    dependsOn(lab)
    from(tasks.generateJavaScript) { include("**/raft.js"); eachFile { path = name }; includeEmptyDirs = false }
    into(rootDir.resolve("docs/playground"))
}

tasks.test {
    // The parity tests run the committed files, so stale ones fail.
    val dir = rootDir.resolve("docs/playground")
    inputs.files(dir.resolve("raft.js"), dir.resolve("lab/results.js")).optional()
    systemProperty("playground.js", dir.resolve("raft.js").path)
    systemProperty("results.js", dir.resolve("lab/results.js").path)
    mustRunAfter(site, lab)
}
