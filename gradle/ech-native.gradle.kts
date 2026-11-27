import java.io.File
import java.util.Properties
import org.gradle.api.tasks.PathSensitivity

// AAR generation belongs to the Gradle dependency graph, including IDE builds.
val echVersionsFile = rootProject.file("gradle/ech-native.properties")
val echVersions = Properties().apply { echVersionsFile.inputStream().use { load(it) } }
val echGoVersion = echVersions.getProperty("goVersion")
val echMobileVersion = echVersions.getProperty("mobileVersion")
val echNdkVersion = echVersions.getProperty("ndkVersion")
val echAndroidApi = echVersions.getProperty("androidApi")
val echRoot = rootProject.file("native/ech")
val echTools = rootProject.file("outputs/ech-tools")
val echWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
val echExeSuffix = if (echWindows) ".exe" else ""
fun echHostEnvironment(name: String): String? = System.getenv().entries
    .firstOrNull { it.key.equals(name, ignoreCase = echWindows) }?.value
val echExplicitGoHome = providers.gradleProperty("echGoHome")
    .orElse(providers.environmentVariable("NOVELIA_GO_HOME")).orNull
val echGo = providers.provider {
    val localGo = echTools.resolve("go/bin/go$echExeSuffix")
    when {
        echExplicitGoHome != null -> rootProject.file(echExplicitGoHome).resolve("bin/go$echExeSuffix")
        localGo.isFile -> localGo
        else -> echHostEnvironment("PATH").orEmpty().split(File.pathSeparator)
            .map { File(it, "go$echExeSuffix") }.firstOrNull { it.isFile } ?: localGo
    }
}
@Suppress("UNCHECKED_CAST")
val echSdk = (extra["echAndroidSdkDirectory"] as Provider<Directory>).map { it.asFile }
val echNdk = echSdk.map { it.resolve("ndk/$echNdkVersion") }
val echSources = fileTree(echRoot) {
    include("**/*.go", "**/go.mod", "**/go.sum", "**/LICENSE", "**/README.novelia.md")
    exclude("build/**")
}
val echScript = rootProject.file("gradle/ech-native.gradle.kts")
val echAbi = providers.gradleProperty("targetAbi").getOrElse("universal")
val echArch = when (echAbi) {
    "arm64-v8a" -> "arm64"
    "armeabi-v7a" -> "arm"
    "x86_64" -> "amd64"
    "x86" -> "386"
    "universal" -> null
    else -> error("Unsupported targetAbi: $echAbi")
}
val echOutput = if (echArch == null) echRoot.resolve("build") else echRoot.resolve("build/$echAbi")
val echAar = echOutput.resolve("novelia-ech.aar")
val echSourcesJar = echOutput.resolve("novelia-ech-sources.jar")
val echJavaHome = File(System.getProperty("java.home"))
val echOffline = gradle.startParameter.isOffline

fun runEchCommand(command: List<String>, environment: Map<String, String> = emptyMap()): String {
    val process = ProcessBuilder(command).directory(echRoot).redirectErrorStream(true).apply {
        val childEnvironment = environment()
        // ProcessBuilder's map is case-sensitive even on Windows. Avoid duplicate Path/PATH
        // entries: Go's subprocess lookup may otherwise read the inherited, unmodified value.
        val overriddenNames = environment.keys + setOf("GOROOT", "GOBIN")
        childEnvironment.keys.filter { existing ->
            overriddenNames.any { it.equals(existing, ignoreCase = echWindows) }
        }.forEach(childEnvironment::remove)
        childEnvironment.putAll(environment)
    }.start()
    val output = StringBuilder()
    process.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
        lines.forEach { line -> logger.lifecycle(line); output.append(line).append('\n') }
    }
    check(process.waitFor() == 0) {
        "ECH command failed: ${command.first()}. ${if (echOffline) "Offline mode is enabled; populate the Go/module cache with an online build first." else "See the command output above."}"
    }
    return output.toString()
}

/**
 * 比較 Go 版號：主次修補三段數字逐段比大小，devel 後綴視為該段的最大值
 * （1.28-devel 應大於 1.28.0，因為它就是 1.28 的開發主線）。
 */
fun compareGoVersions(a: String, b: String): Int {
    fun parse(v: String): Triple<List<Int>, Boolean, String> {
        val devel = v.contains("devel")
        val core = v.substringBefore('-')
        val nums = core.split('.').map { it.toIntOrNull() ?: 0 }
        return Triple(nums, devel, v)
    }
    val (an, ad, _) = parse(a)
    val (bn, _, _) = parse(b)
    for (i in 0 until maxOf(an.size, bn.size)) {
        val x = an.getOrElse(i) { 0 }
        val y = bn.getOrElse(i) { 0 }
        if (x != y) return x.compareTo(y)
    }
    // 數字完全相同時，devel 視為「更靠前的主線」＝更大。
    return when {
        ad -> 1
        else -> 0
    }
}

fun echEnvironment(): Map<String, String> {
    val go = echGo.get()
    check(go.isFile) {
        "ECH requires Go $echGoVersion. Install that version and set -PechGoHome=<Go directory> or NOVELIA_GO_HOME."
    }
    val version = runEchCommand(listOf(go.absolutePath, "version"), mapOf(
        "GOTOOLCHAIN" to "local", "GOPROXY" to "off", "GOSUMDB" to "off"
    )).trim()
    // 鎖定版號是**最低要求**而不是等值要求：Go 的相容性承諾保證更新的工具鏈
    // 能編譯同一個 module，因此 1.28／1.29 甚至 devel 都應該放行（用戶 2026-11-16
    // 裁定「讓項目跟着尖端走去」，不要為了遷就舊 pin 去偽裝工具鏈版本）。
    // CI 由 setup-go 依 native/ech/go.mod 安裝鎖定版；本機可用任意 >= 的版本。
    val foundVersion = Regex("go version go(\\S+)").find(version)?.groupValues?.get(1)
        ?: error("ECH 無法從 Go 輸出解析版本：$version")
    check(compareGoVersions(foundVersion, echGoVersion) >= 0) {
        "ECH requires Go >= $echGoVersion, found: $version. " +
            "Install a newer toolchain or set -PechGoHome=<Go directory>."
    }
    val module = echRoot.resolve("go.mod").readText()
    check(Regex("(?m)^go\\s+${Regex.escape(echGoVersion)}\\s*$").containsMatchIn(module)) {
        "ECH go.mod and gradle/ech-native.properties must pin the same Go version."
    }
    check(Regex("(?m)^\\s*golang.org/x/mobile\\s+${Regex.escape(echMobileVersion)}(?:\\s|$)").containsMatchIn(module)) {
        "ECH go.mod and gradle/ech-native.properties must pin the same gomobile version."
    }
    return mapOf(
        "GOPATH" to echTools.resolve("gopath").absolutePath,
        "GOCACHE" to echTools.resolve("cache").absolutePath,
        "GOMODCACHE" to echTools.resolve("modules").absolutePath,
        "GOTOOLCHAIN" to "local",
        "GOFLAGS" to "-mod=readonly",
        "GOPROXY" to if (echOffline) "off" else "https://proxy.golang.org",
        "GOSUMDB" to if (echOffline) "off" else "sum.golang.org",
        "JAVA_HOME" to echJavaHome.absolutePath,
        "PATH" to listOf(go.parent, echTools.resolve("gopath/bin").absolutePath,
            echJavaHome.resolve("bin").absolutePath, echHostEnvironment("PATH").orEmpty()).joinToString(File.pathSeparator)
    )
}

val prepareEchGo = tasks.register("prepareEchGo") {
    group = "build setup"
    description = "Locate the pinned Go toolchain."
    onlyIf { !echGo.get().isFile }
    doLast {
        check(echExplicitGoHome != null || echGo.get().isFile) {
            "ECH requires Go $echGoVersion. Install it and set -PechGoHome=<Go directory> or NOVELIA_GO_HOME."
        }
    }
}

fun org.gradle.api.Task.echInputs() {
    dependsOn(prepareEchGo)
    inputs.files(echVersionsFile, echScript).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(providers.provider { listOf(echGo.get()).filter { it.isFile } })
        .withPropertyName("goExecutable").withPathSensitivity(PathSensitivity.NONE)
    inputs.property("goPath", echGo.map { it.absolutePath })
    inputs.property("host", "${System.getProperty("os.name")}/${System.getProperty("os.arch")}")
    inputs.property("javaVersion", System.getProperty("java.version"))
    inputs.property("javaVendor", System.getProperty("java.vendor"))
}

val testEchNative = tasks.register("testEchNative") {
    group = "verification"
    description = "Run native ECH unit tests (live-network tests remain opt-in)."
    echInputs()
    inputs.files(echSources).withPathSensitivity(PathSensitivity.RELATIVE)
    val result = echRoot.resolve("build/tests-passed.txt")
    outputs.file(result)
    doLast {
        runEchCommand(listOf(echGo.get().absolutePath, "test", "./..."), echEnvironment())
        runEchCommand(listOf(echGo.get().absolutePath, "test", "github.com/inqadh/jissr-bypass"), echEnvironment())
        result.parentFile.mkdirs()
        result.writeText("Go $echGoVersion unit tests passed\n", Charsets.UTF_8)
    }
}

val installEchMobile = tasks.register("installEchMobile") {
    group = "build setup"
    description = "Build the gomobile/gobind versions locked in native/ech/go.mod."
    echInputs()
    inputs.files(echRoot.resolve("go.mod"), echRoot.resolve("go.sum")).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.files(echTools.resolve("gopath/bin/gomobile$echExeSuffix"), echTools.resolve("gopath/bin/gobind$echExeSuffix"))
    doLast {
        runEchCommand(listOf(echGo.get().absolutePath, "install", "golang.org/x/mobile/cmd/gomobile", "golang.org/x/mobile/cmd/gobind"), echEnvironment())
    }
}

val buildEchNative = tasks.register("buildEchNative${(echArch ?: "universal").replaceFirstChar { it.uppercase() }}") {
    group = "build"
    description = "Build the $echAbi ECH Android AAR with the pinned NDK."
    echInputs()
    dependsOn(testEchNative, installEchMobile)
    inputs.files(echSources).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(installEchMobile).withPathSensitivity(PathSensitivity.NONE)
    inputs.property("sdkPath", echSdk.map { it.absolutePath })
    inputs.property("targetAbi", echAbi)
    inputs.files(echNdk.map { it.resolve("source.properties") }).optional().withPathSensitivity(PathSensitivity.NONE)
    outputs.files(echAar, echSourcesJar)
    doLast {
        val ndk = echNdk.get()
        check(ndk.resolve("source.properties").isFile) {
            "ECH requires Android NDK $echNdkVersion. Install it from Android Studio SDK Manager or sdkmanager \"ndk;$echNdkVersion\"."
        }
        val revision = Properties().apply { ndk.resolve("source.properties").inputStream().use { load(it) } }.getProperty("Pkg.Revision")
        check(revision == echNdkVersion) { "Expected Android NDK $echNdkVersion, found $revision." }
        val environment = echEnvironment() + mapOf("ANDROID_HOME" to echSdk.get().absolutePath, "ANDROID_NDK_HOME" to ndk.absolutePath)
        echAar.parentFile.mkdirs()
        runEchCommand(listOf(echTools.resolve("gopath/bin/gomobile$echExeSuffix").absolutePath,
            "bind", "-target=" + (echArch?.let { "android/$it" } ?: "android"), "-androidapi=$echAndroidApi", "-javapkg=cc.novelia.nativeech",
            "-ldflags=-s -w", "-o", echAar.absolutePath, "."), environment)
    }
}

dependencies.add("implementation", files(echAar).builtBy(buildEchNative))
tasks.register("buildEchNative") {
    group = "build"
    description = "Build the ECH AAR for the selected targetAbi."
    dependsOn(buildEchNative)
}
tasks.named("check") { dependsOn(testEchNative) }
tasks.named<Delete>("clean") { delete(echRoot.resolve("build")) }
