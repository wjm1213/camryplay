import javax.inject.Inject
import org.gradle.process.ExecOperations

plugins {
    id("com.android.application")
}

/**
 * 把 src/main/jni 里的小程序交叉编译成可执行文件。
 * 文件名起成 lib*.so，系统才会在安装时把它解压到 app 的原生库目录里，从那里执行。
 */
abstract class NativeBin @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:InputFiles abstract val source: ConfigurableFileCollection
    @get:Input abstract val clang: Property<String>
    @get:Input abstract val binName: Property<String>
    /** true 编成 JNI 动态库，false 编成可以直接执行的程序。 */
    @get:Input abstract val shared: Property<Boolean>
    @get:OutputDirectory abstract val out: DirectoryProperty

    @TaskAction
    fun build() {
        val targets = mapOf("armeabi-v7a" to "armv7a-linux-androideabi23", "arm64-v8a" to "aarch64-linux-android23")
        for ((abi, target) in targets) {
            val dir = out.get().dir(abi).asFile
            dir.mkdirs()
            val name = "lib${binName.get()}.so"
            val kind = if (shared.get()) listOf("-fPIC", "-shared", "-Wl,-soname,$name", "-ldl") else listOf("-fPIE", "-pie")
            exec.exec {
                commandLine(
                    listOf(clang.get(), "--target=$target", "-std=c11", "-Os", "-Wall", "-Wextra", "-Werror", "-s") + kind +
                        listOf("-o", File(dir, name).path) + source.files.map { it.path },
                )
            }
        }
    }
}

/** 把 JNI 转接层编成电脑上能加载的库，单元测试用它对着电脑自带的加密库跑标准测试数据。 */
abstract class HostJni @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:InputFiles abstract val source: ConfigurableFileCollection
    @get:Input abstract val javaHome: Property<String>
    @get:OutputFile abstract val library: RegularFileProperty

    @TaskAction
    fun build() {
        val inc = File(javaHome.get(), "include")
        exec.exec {
            commandLine(
                listOf("cc", "-std=c11", "-g", "-Wall", "-Wextra", "-Werror", "-shared", "-fPIC", "-I${inc.path}") +
                    inc.listFiles()!!.filter { it.isDirectory }.map { "-I${it.path}" } +
                    listOf("-o", library.get().asFile.path) + source.files.map { it.path },
            )
        }
    }
}

/** 在电脑上编译并运行 C 的测试。 */
abstract class HostCTest @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:InputFiles abstract val sources: ConfigurableFileCollection
    @get:InputFile abstract val test: RegularFileProperty
    @get:OutputFile abstract val binary: RegularFileProperty

    @TaskAction
    fun run() {
        exec.exec {
            commandLine(
                "cc", "-std=c11", "-g", "-Wall", "-Wextra", "-Werror", "-fsanitize=undefined", "-fno-sanitize-recover=all",
                "-o", binary.get().asFile.path, test.get().asFile.path,
            )
        }
        exec.exec { commandLine(binary.get().asFile.path) }
    }
}

android {
    namespace = "com.camry.play"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        // 安装包名沿用车机上的「丰云悦享」，源码包名是 com.camry.play。
        applicationId = "com.gtmc.app.fengyunyx.b819"
        // 车机是 API 25。目标版本定 22：Android 7 对这样的应用才允许直接加载系统的 libcrypto，
        // 而且权限（麦克风）在安装时就给了，不弹运行时的授权框。
        // 最低版本就是车机的版本：只为这一台车机写。
        minSdk = 25
        targetSdk = 22
        versionCode = 55
        versionName = "0.2.17"
        ndk { abiFilters += "armeabi-v7a" }
        // 「调试」页列不列在左边：默认列，打包时加 -PdebugPage=false 就不列。发版的流程加了它。
        buildConfigField("boolean", "DEBUG_PAGE", (findProperty("debugPage") != "false").toString())
    }
    buildTypes {
        debug {
            // 只为了能装进电脑上的 64 位模拟器看界面。
            ndk { abiFilters += "arm64-v8a" }
        }
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { buildConfig = true }
    // 安装包里的本地程序要解压到磁盘上才能执行。
    packaging { jniLibs { useLegacyPackaging = true } }
    lint { disable += "ExpiredTargetSdkVersion" }
    testOptions { unitTests { isIncludeAndroidResources = true } }
}

// 车机系统自带类库的签名（src/stubs）：只参加编译，不进安装包，运行时用车机上的那一份。
val pioneerStubs = tasks.register<JavaCompile>("pioneerStubs") {
    source = fileTree("src/stubs/java")
    classpath = files(androidComponents.sdkComponents.bootClasspath)
    destinationDirectory.set(layout.buildDirectory.dir("pioneerStubs"))
    sourceCompatibility = "17"
    targetCompatibility = "17"
}

val pioneerStubsJar = tasks.register<Jar>("pioneerStubsJar") {
    from(pioneerStubs.flatMap { it.destinationDirectory })
    archiveFileName.set("pioneer-stubs.jar")
    destinationDirectory.set(layout.buildDirectory.dir("pioneerStubsJar"))
}

dependencies {
    compileOnly(files(pioneerStubsJar.flatMap { it.archiveFile }))
    testImplementation("junit:junit:4.13.2")
    // 只在电脑上跑测试时用：不连车机也能把界面画成图片来检查。不进安装包。
    testImplementation("org.robolectric:robolectric:4.17")
}

val ndkBin = androidComponents.sdkComponents.ndkDirectory.map { it.dir("toolchains/llvm/prebuilt").asFile.listFiles()!!.first().resolve("bin") }

val dhcpBin = tasks.register<NativeBin>("dhcpBin") {
    source.from("src/main/jni/dhcp.c")
    clang.set(ndkBin.map { it.resolve("clang").path })
    binName.set("dhcp")
    shared.set(false)
    out.set(layout.buildDirectory.dir("nativeBin/dhcp"))
}

val btregBin = tasks.register<NativeBin>("btregBin") {
    source.from("src/main/jni/btreg.c")
    clang.set(ndkBin.map { it.resolve("clang").path })
    binName.set("btreg")
    shared.set(false)
    out.set(layout.buildDirectory.dir("nativeBin/btreg"))
}

val meterBin = tasks.register<NativeBin>("meterBin") {
    source.from("src/main/jni/meter.c")
    clang.set(ndkBin.map { it.resolve("clang").path })
    binName.set("meter")
    shared.set(false)
    out.set(layout.buildDirectory.dir("nativeBin/meter"))
}

// 有线 CarPlay：把 USB 口借来当 USB 设备用，用完还回去，见 Wired.kt
val wiredBin = tasks.register<NativeBin>("wiredBin") {
    source.from("src/main/jni/wired.c", "src/main/jni/hub.c")
    clang.set(ndkBin.map { it.resolve("clang").path })
    binName.set("wired")
    shared.set(false)
    out.set(layout.buildDirectory.dir("nativeBin/wired"))
}

val camryJni = tasks.register<NativeBin>("camryJni") {
    source.from("src/main/jni/aac.c", "src/main/jni/crypto.c", "src/main/jni/i2c.c", "src/main/jni/opus.c")
    clang.set(ndkBin.map { it.resolve("clang").path })
    binName.set("camry")
    shared.set(true)
    out.set(layout.buildDirectory.dir("nativeBin/camry"))
}

androidComponents.onVariants { variant ->
    variant.sources.jniLibs?.addGeneratedSourceDirectory(dhcpBin, NativeBin::out)
    variant.sources.jniLibs?.addGeneratedSourceDirectory(btregBin, NativeBin::out)
    variant.sources.jniLibs?.addGeneratedSourceDirectory(wiredBin, NativeBin::out)
    variant.sources.jniLibs?.addGeneratedSourceDirectory(meterBin, NativeBin::out)
    variant.sources.jniLibs?.addGeneratedSourceDirectory(camryJni, NativeBin::out)
}

val hostJni = tasks.register<HostJni>("hostJni") {
    source.from("src/main/jni/aac.c", "src/main/jni/crypto.c", "src/main/jni/opus.c")
    javaHome.set(System.getProperty("java.home"))
    library.set(layout.buildDirectory.file("hostTest/libcamry_host.so"))
}

tasks.withType<Test>().configureEach {
    dependsOn(hostJni)
    systemProperty("camry.jni", hostJni.get().library.get().asFile.path)
    // 测试里假的先锋类库要像车机上的本地方法那样改传进来的 Integer 对象
    jvmArgs("--add-opens=java.base/java.lang=ALL-UNNAMED", "--add-opens=java.base/java.net=ALL-UNNAMED")
}

val dhcpTest = tasks.register<HostCTest>("dhcpTest") {
    sources.from("src/main/jni/dhcp.c")
    test.set(file("src/main/jni/dhcp_test.c"))
    binary.set(layout.buildDirectory.file("hostTest/dhcp_test"))
}

tasks.matching { it.name == "testDebugUnitTest" }.configureEach { dependsOn(dhcpTest) }
