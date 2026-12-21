import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Arrays
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}
kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_21 } }

val jna = configurations.create("jna")
val jnaTrimmed = tasks.register<Jar>("jnaTrimmed") {
    archiveFileName = "jna.jar"
    destinationDirectory = layout.buildDirectory.dir("jna")
    from({ zipTree(jna.singleFile) }) {
        exclude("META-INF/MANIFEST.MF")
        exclude { it.path.matches(Regex("com/sun/jna/[^/]+/(lib)?jnidispatch\\..*")) && !it.path.matches(Regex("com/sun/jna/(linux|win32)-x86-64/.*")) }
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(compose.desktop.currentOs)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.11.0")
    jna("net.java.dev.jna:jna:5.19.1")
    implementation(files(jnaTrimmed))
    implementation("com.github.hypfvieh:dbus-java-core:5.2.2")
    implementation("com.github.hypfvieh:dbus-java-transport-native-unixsocket:5.2.2")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    // Windows has no system libmpv, so the tests load the DLL tools/fetch-libmpv-windows.sh puts in the app's resources.
    if (System.getProperty("os.name").startsWith("Windows")) systemProperty("compose.application.resources.dir", file("resources/windows").path)
}

val versionName = providers.gradleProperty("finimal.versionName").get()

compose.desktop {
    application {
        mainClass = "com.zakius.finimal.desktop.MainKt"
        jvmArgs += listOf(
            "-Dfinimal.version=$versionName",
            "-XX:CICompilerCount=2",
            "-Dskiko.rendering.laf.global=false",
            "-Dskiko.linux.autodpi=false",
        )
        buildTypes.release.proguard {
            configurationFiles.from(project.file("proguard-rules.pro"))
            obfuscate = true
            joinOutputJars = true
        }
        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            packageName = "finimal"
            packageVersion = versionName
            description = "Jellyfin client for movies and TV"
            vendor = "zakius"
            licenseFile = rootProject.file("LICENSE")
            appResourcesRootDir = layout.projectDirectory.dir("resources")
            // Modules beyond java.base and the desktop ones: OkHttp's DNS and TLS, JNA, and dbus-java's login as the user's uid.
            modules("java.naming", "jdk.crypto.ec", "jdk.unsupported", "jdk.security.auth")
            windows {
                iconFile = rootProject.file("packaging/finimal.ico")
                menuGroup = "finimal"
                perUserInstall = true
                shortcut = true
                // Fixed, so a new MSI replaces the installed version instead of installing beside it.
                upgradeUuid = "3f7c2a4e-8b1d-4e6a-9c2f-5d8e1a7b4c90"
            }
        }
    }
}

// Skia carries all of ICU's data (10.4 MB, inside the library on Linux, in icudtl.dat on Windows) but only uses the
// line, word and character break rules. This removes the rest: collation, time zones, locale names, converters and the
// Chinese/Japanese word dictionary. The blob keeps its position and size, its table of contents lists only the kept
// items, and the freed bytes become zeros, which the packages' compression removes. :desktop:skiaCheck verifies that
// text lays out as with the full data. Without the dictionary, word navigation (Ctrl+arrow, double-click) in Chinese and
// Japanese moves one character at a time.
fun trimSkiaIcu(lib: File) {
    val bytes = lib.readBytes()
    val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    // ICU common data layout: a header (magic bytes 0xda27 at offset 2, format "CmnD" at 12), then the table of
    // contents: an item count, a (name offset, data offset) pair per item, the names, then the items in name order.
    // Each item runs up to the start of the next. Offsets are relative to the table.
    val header = (0 until bytes.size - 16).single { i ->
        bytes[i + 2] == 0xda.toByte() && bytes[i + 3] == 0x27.toByte() && String(bytes, i + 12, 4) == "CmnD"
    }
    val toc = header + b.getShort(header).toInt()
    val count = b.getInt(toc)
    fun name(k: Int) = String(bytes, toc + b.getInt(toc + 4 + 8 * k), 64).substringBefore('\u0000').substringAfter('/')
    fun data(k: Int) = toc + b.getInt(toc + 8 + 8 * k)
    val keepTop = setOf("root", "pool", "res_index", "supplementalData", "metadata", "icuver", "icustd", "keyTypeData", "langInfo")
    val kept = (0 until count).filter { k ->
        val n = name(k)
        if (n.startsWith("brkitr/")) n != "brkitr/cjdict.dict"
        else '/' !in n && (n.endsWith(".icu") || n.endsWith(".nrm") || n.removeSuffix(".res") in keepTop)
    }
    // The last item's size isn't recorded. It is a locale (zu_ZA.res), so it is always dropped.
    check(kept.size in 20 until count && count - 1 !in kept) { "${lib.name}: unexpected ICU data" }
    val out = bytes.copyOf()
    val o = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
    Arrays.fill(out, toc + 4 + 8 * kept.size, toc + 4 + 8 * count, 0)
    Arrays.fill(out, data(0), data(count - 1), 0)
    o.putInt(toc, kept.size)
    var at = data(0)
    kept.forEachIndexed { i, k ->
        o.putInt(toc + 4 + 8 * i, b.getInt(toc + 4 + 8 * k))
        o.putInt(toc + 8 + 8 * i, at - toc)
        System.arraycopy(bytes, data(k), out, at, data(k + 1) - data(k))
        at += data(k + 1) - data(k)
    }
    lib.writeBytes(out)
}
// Repacks a jar uncompressed (STORED) so the JVM reads classes without runtime zlib inflation and outer
// packages (.deb/.rpm/.msi/.zip/Flatpak) compress across the whole jar.
fun repackJarStored(jar: File) {
    val tmp = File(jar.parentFile, "${jar.name}.stored")
    ZipFile(jar).use { zin ->
        ZipOutputStream(tmp.outputStream().buffered()).use { zout ->
            zout.setMethod(ZipOutputStream.STORED)
            val entries = zin.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                val bytes = if (e.isDirectory) ByteArray(0) else zin.getInputStream(e).use { it.readBytes() }
                val crc = CRC32().apply { update(bytes) }.value
                val out = ZipEntry(e.name).apply {
                    method = ZipEntry.STORED
                    size = bytes.size.toLong()
                    compressedSize = bytes.size.toLong()
                    this.crc = crc
                    time = e.time
                }
                zout.putNextEntry(out)
                if (bytes.isNotEmpty()) zout.write(bytes)
                zout.closeEntry()
            }
        }
    }
    Files.move(tmp.toPath(), jar.toPath(), StandardCopyOption.REPLACE_EXISTING)
}

tasks.matching { it.name == "createDistributable" || it.name == "createReleaseDistributable" }.configureEach {
    doLast {
        val libs = outputs.files.asFileTree.matching { include("**/lib/app/*skiko*.so", "**/app/icudtl.dat") }.files
        check(libs.isNotEmpty()) { "no ICU data of Skia's in ${outputs.files.files}" }
        libs.forEach(::trimSkiaIcu)
        val os = System.getProperty("os.name")
        val isWindows = os.startsWith("Windows")
        val appDir = libs.first().parentFile
        // Extract libjnidispatch next to the app so JNA never unpacks a fresh temp file on every start.
        val jnaEntryPath = if (isWindows) "com/sun/jna/win32-x86-64/jnidispatch.dll" else "com/sun/jna/linux-x86-64/libjnidispatch.so"
        val jnaOutName = jnaEntryPath.substringAfterLast('/')
        ZipFile(jna.singleFile).use { zf ->
            zf.getEntry(jnaEntryPath)?.let { entry ->
                zf.getInputStream(entry).use { inp -> File(appDir, jnaOutName).writeBytes(inp.readBytes()) }
            }
        }
        // Append $APPDIR-dependent JVM options to finimal.cfg.
        val cfg = File(appDir, "finimal.cfg")
        if (cfg.isFile) {
            val extra = mutableListOf(
                "java-options=-Djna.boot.library.path=\$APPDIR",
                "java-options=-Djna.nounpack=true",
            )
            if (isWindows) extra += "java-options=-Dsun.java2d.d3d=false"
            val existing = cfg.readText()
            val toAdd = extra.filterNot { it in existing }
            if (toAdd.isNotEmpty()) {
                val sep = if (existing.endsWith("\n")) "" else "\n"
                cfg.appendText(toAdd.joinToString("\n", prefix = sep, postfix = "\n"))
            }
        }
        // Repack release jars uncompressed for faster cold classloading.
        if (name == "createReleaseDistributable") {
            appDir.listFiles { f -> f.isFile && f.extension == "jar" }?.forEach(::repackJarStored)
        }
        if (os == "Linux") {
            val strip = ProcessBuilder(listOf("strip", "--strip-unneeded") + libs.map { it.path }).inheritIO().start()
            check(strip.waitFor() == 0) { "strip failed" }
        }
        // Generate the bundled runtime's base classes.jsa (jlink omits it), so dynamic AppCDS works out of the box.
        val appRoot = if (isWindows) appDir.parentFile else appDir.parentFile.parentFile
        val launcher = File(appRoot, if (isWindows) "finimal.exe" else "bin/finimal")
        if (launcher.isFile) {
            val jsa = File(appRoot, if (isWindows) "runtime/bin/server/classes.jsa" else "lib/runtime/lib/server/classes.jsa")
            if (jsa.exists()) jsa.delete()
            val dump = ProcessBuilder(launcher.path).apply {
                environment()["JAVA_TOOL_OPTIONS"] = "-Xshare:dump"
                redirectErrorStream(true)
            }.start()
            dump.inputStream.readBytes()
            check(dump.waitFor() == 0) { "classes.jsa dump failed" }
        }
    }
}

val skiaFull = tasks.register<Copy>("skiaFull") {
    from({ configurations["runtimeClasspath"].filter { it.name.startsWith("skiko-awt-runtime-") }.map { zipTree(it) } })
    include("*.so", "*.dll", "icudtl.dat")
    into(layout.buildDirectory.dir("skia-full"))
}
tasks.register<JavaExec>("skiaCheck") {
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "com.zakius.finimal.desktop.SkiaCheckKt"
    val windows = System.getProperty("os.name").startsWith("Windows")
    val app = "compose/binaries/main-release/app/finimal/" + if (windows) "app" else "lib/app"
    args(skiaFull.get().destinationDir.path, layout.buildDirectory.dir(app).get().asFile.path)
    dependsOn(skiaFull, "createReleaseDistributable")
}

// Compose's default ProGuard rules keep the whole Kotlin standard library, unobfuscated, including much the app never
// calls. Dropping that one rule makes the release jars 5.6 MB smaller. Skia's native code needs only Function0, which
// proguard-rules.pro keeps.
afterEvaluate {
    val proguard = tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractProguardTask>()
    val stock = proguard.first().defaultComposeRulesFile.get().asFile
    val trimmed = layout.buildDirectory.file("compose-proguard-rules.pro")
    val trimRules = tasks.register("trimComposeProguardRules") {
        dependsOn("unpackDefaultComposeDesktopJvmApplicationResources")
        inputs.file(stock)
        outputs.file(trimmed)
        doLast {
            val rules = stock.readLines()
            val kept = rules.filterNot { it == "-keep class kotlin.** { *; }" }
            check(kept.size < rules.size) { "Compose's default rules no longer keep kotlin.**; this filter can go" }
            trimmed.get().asFile.writeText(kept.joinToString("\n", postfix = "\n"))
        }
    }
    proguard.configureEach {
        dependsOn(trimRules)
        defaultComposeRulesFile.set(trimmed)
    }
}

tasks.register<JavaExec>("interactionBench") {
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.zakius.finimal.desktop.InteractionBenchKt")
    providers.gradleProperty("bench").orNull?.let { systemProperty("bench", it) }
    jvmArgs("-XX:CICompilerCount=2", "-Xms256m", "-Xmx256m", "-Djava.awt.headless=true")
}

tasks.register<JavaExec>("frameBench") {
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.zakius.finimal.desktop.FrameBenchKt")
    providers.gradleProperty("rounds").orNull?.let { systemProperty("rounds", it) }
    providers.gradleProperty("shots").orNull?.let { systemProperty("shots", it) }
    jvmArgs("-XX:CICompilerCount=2", "-XX:ParallelGCThreads=2", "-XX:ConcGCThreads=1", "-Djava.awt.headless=true")
    // A profiler, for example: -PbenchJvmArgs="-XX:StartFlightRecording=filename=/path/frames.jfr"
    providers.gradleProperty("benchJvmArgs").orNull?.let { jvmArgs(it.split(" ")) }
}
