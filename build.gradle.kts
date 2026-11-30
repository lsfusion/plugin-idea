plugins {
    java
    // Must be compatible with Kotlin compiler bundled with IntelliJ IDEA 2025.3 (metadata 2.2.0)
    kotlin("jvm") version "2.2.0"
    kotlin("plugin.serialization") version "2.2.0"
    id("org.jetbrains.intellij.platform") version "2.18.1"
}

val ideaVersion = "2025.3"
val javaVersion = 21

group = "com.lsfusion"
version = file("META-INF/plugin.xml").let {
    if (it.exists()) {
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it)
        doc.getElementsByTagName("version").item(0).textContent
    } else {
        "1.0.0"
    }
}

repositories {
    mavenCentral()
    maven("https://plugins.jetbrains.com/maven")
    intellijPlatform {
        defaultRepositories()
    }
}

java {
    // A pinned toolchain keeps the build independent of the JDK that runs Gradle: javac 22.0.1, for one, crashed
    // with StackOverflowError in its parser on this code.
    toolchain {
        // IntelliJ IDEA 2025.3 platform jars are Java 21 bytecode (class version 65), so the toolchain must be
        // at least Java 21. The tasks below emit bytecode of the same javaVersion.
        languageVersion = JavaLanguageVersion.of(javaVersion)
    }
}

kotlin {
    jvmToolchain(javaVersion)
}

sourceSets {
    main {
        java.srcDirs("src", "gen")
        kotlin.srcDirs("src", "gen")

        resources.srcDirs("resources")
    }
}

// META-INF/ lives at the project root, outside the resources root, so copy it into the jar.
tasks.named<ProcessResources>("processResources") {
    from(layout.projectDirectory.dir("META-INF")) {
        into("META-INF")
    }
}

val packPsiImplUtils by tasks.registering(Jar::class) {
    description = "Pack psiImplUtils jar"
    archiveFileName.set("psiImplUtils.jar")
    destinationDirectory.set(layout.projectDirectory.dir("buildLib"))

    val compileJava = tasks.named<JavaCompile>("compileJava")
    val compileKotlin = tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileKotlin")

    from(compileJava.map { it.destinationDirectory }) {
        include("com/lsfusion/migration/lang/psi/MigrationPsiImplUtil.class")
        include("com/lsfusion/lang/psi/LSFPsiImplUtil.class")
        include("com/lsfusion/lang/psi/LSFPsiImplUtil$*.class")
    }
    from(compileKotlin.map { it.destinationDirectory }) {
        include("com/lsfusion/migration/lang/psi/MigrationPsiImplUtil.class")
        include("com/lsfusion/lang/psi/LSFPsiImplUtil.class")
        include("com/lsfusion/lang/psi/LSFPsiImplUtil$*.class")
    }

    dependsOn(compileJava, compileKotlin)
}

// `buildSearchableOptions` runs a headless IDE and fails on old or custom code style providers.
// The build does not need it, so it is disabled, as the task's own failure message suggests.
tasks.matching {
    it.name == "buildSearchableOptions"
            || it.name == "prepareJarSearchableOptions"
            || it.name == "jarSearchableOptions"
}.configureEach {
    enabled = false
}

tasks.runIde {
    // HotSwap reloads classes from the compileJava output, which lacks the $$$reportNull$$$ methods instrumentCode
    // adds for @NotNull, so a standard JVM rejects the swap as a method deletion. JetBrains Runtime's enhanced class
    // redefinition accepts it, as well as added or removed methods and fields.
    jvmArgs("-XX:+AllowEnhancedClassRedefinition")
}

tasks.withType<org.jetbrains.intellij.platform.gradle.tasks.PrepareSandboxTask>().configureEach {
    // IntelliJ IDEA starts the bundled Kubernetes plugin in dev sandbox, and it crashes
    // with missing split/RPC backend APIs. The plugin is unrelated to this project, so disable it.
    disabledPlugins.add("com.intellij.kubernetes")
}

// Configurations for lexer and parser generation
val jflexConfig by configurations.creating
val grammarKitConfig by configurations.creating

dependencies {
    jflexConfig(files("buildLib/jflex.jar"))
    grammarKitConfig(files("buildLib/grammar-kit.jar"))

    // Bundled into the plugin zip
    implementation("jgraph:jgraph:5.13.0.0")
    implementation("org.jgrapht:jgrapht-core:0.9.0")
    implementation("org.jgrapht:jgrapht-ext:0.9.0") {
        // only JGraphXAdapter needs it; the dependencies view uses JGraphModelAdapter, which works on jgraph
        exclude(group = "org.tinyjee.jgraphx", module = "jgraphx")
    }
    implementation("org.json:json:20260814")
    implementation("net.gcardone.junidecode:junidecode:0.5.2")

    // Needed by MCP toolset DTOs; compiler plugin generates serializers.
    compileOnly("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    compileOnly("org.jetbrains.kotlinx:kotlinx-serialization-core:1.8.1")

    // IntelliJ Platform + required bundled plugins.
    intellijPlatform {
        // Target IntelliJ IDEA. This artifact provides the platform for compilation.
        intellijIdea(ideaVersion)

        bundledPlugin("com.intellij.java")
        bundledPlugin("com.intellij.properties")
        bundledPlugin("com.intellij.mcpServer")
        bundledPlugin("org.jetbrains.idea.maven")
        bundledModule("intellij.spellchecker")
    }
}

intellijPlatform {
    pluginVerification {
        ides {
            recommended()
        }
    }
    publishing {
        token.set(providers.gradleProperty("intellijPublishToken"))
    }
}

tasks.publishPlugin {
    dependsOn(tasks.verifyPlugin)
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    sourceCompatibility = javaVersion.toString()
    targetCompatibility = javaVersion.toString()
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.fromTarget(javaVersion.toString()))
        freeCompilerArgs.addAll(
            "-Xjsr305=strict",
        )
    }
}

abstract class LexerTask @javax.inject.Inject constructor(
    private val fileSystemOperations: org.gradle.api.file.FileSystemOperations
) : JavaExec() {
    @get:InputFile
    abstract val flexFile: RegularFileProperty

    @get:InputFile
    abstract val skeletonFile: RegularFileProperty

    @get:Internal
    abstract val outputDir: DirectoryProperty

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    init {
        mainClass.set("jflex.Main")
    }

    override fun exec() {
        args(
            "--skel", skeletonFile.get().asFile.absolutePath,
            "--nobak",
            flexFile.get().asFile.absolutePath,
            "-d", outputDir.get().asFile.absolutePath
        )
        super.exec()
    }
}

@CacheableTask
abstract class ParserTask @Inject constructor(
    private val objects: ObjectFactory,
    private val layout: ProjectLayout,
    private val execOperations: ExecOperations
) : DefaultTask() {

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val bnfFile: RegularFileProperty

    @get:Internal
    abstract val outputDirs: ListProperty<String>

    /**
     * Precomputed IDEA lib directory (…/lib). Stored as Internal to avoid fingerprinting.
     * Also avoids resolving IntelliJ configuration during task execution (configuration cache friendly).
     */
    @get:Internal
    abstract val ideaLibDir: DirectoryProperty

    /** Small classpath inputs that really affect generation. */
    @get:Classpath
    abstract val grammarKitClasspath: ConfigurableFileCollection

    @get:Classpath
    abstract val psiImplUtilsJar: ConfigurableFileCollection

    /** Declare output directories so Gradle can track UP-TO-DATE and cache state. */
    @get:OutputDirectories
    val outputDirectories: List<Directory>
        get() = outputDirs.get().map { layout.projectDirectory.dir(it) }

    @TaskAction
    fun generate() {
        // Clean output directories before generation so stale files from removed rules are removed.
        outputDirs.get().forEach { dirPath ->
            layout.projectDirectory.dir(dirPath).asFile.deleteRecursively()
        }

        val ideaLibTree = objects.fileTree().setDir(ideaLibDir.get()).matching { include("*.jar") }

        // Running org.intellij.grammar.Main with the IDEA distribution on the classpath boots enough of the
        // platform to emit telemetry/log files. Without redirection those land in the IDE distribution inside
        // Gradle's immutable transform cache, which corrupts it ("contents of the immutable workspace have been
        // modified") and breaks every subsequent build. Point the platform's system/log/config/plugins paths at
        // build/ so generation never writes into the shared cache.
        val ideaWorkDir = layout.buildDirectory.dir("grammarKitIdea").get().asFile
        ideaWorkDir.mkdirs()

        execOperations.javaexec {
            mainClass.set("org.intellij.grammar.Main")
            classpath = grammarKitClasspath + psiImplUtilsJar + ideaLibTree
            systemProperty("idea.system.path", ideaWorkDir.resolve("system").absolutePath)
            systemProperty("idea.log.path", ideaWorkDir.resolve("log").absolutePath)
            systemProperty("idea.config.path", ideaWorkDir.resolve("config").absolutePath)
            systemProperty("idea.plugins.path", ideaWorkDir.resolve("plugins").absolutePath)
            args("gen", bnfFile.get().asFile.absolutePath)
        }
    }
}

fun TaskContainer.registerLexerTask(name: String, flexPath: String, outputDirPath: String, outputPath: String) =
    register<LexerTask>(name) {
        classpath = jflexConfig
        flexFile.set(layout.projectDirectory.file(flexPath))
        skeletonFile.set(layout.projectDirectory.file("buildLib/idea-flex.skeleton"))
        outputDir.set(layout.projectDirectory.dir(outputDirPath))
        outputFile.set(layout.projectDirectory.file(outputPath))
    }

fun TaskContainer.registerParserTask(name: String, bnfPath: String, outputDirPaths: List<String>) =
    register<ParserTask>(name) {
        // Compute IDEA lib directory ONCE at configuration time.
        // This prevents resolving IntelliJ SDK during task execution (config-cache friendly).
        // Ask the plugin: the directory name depends on where the IDE comes from ("idea-2025.3-win" in the Gradle cache,
        // "IU-2025.3" in the IntelliJ Platform IDE cache, any local() path).
        val platformLib = intellijPlatform.platformPath.resolve("lib").toFile()

        require(platformLib.isDirectory) {
            "Cannot locate the IntelliJ Platform 'lib' directory: $platformLib"
        }
        ideaLibDir.set(platformLib)

        grammarKitClasspath.from(grammarKitConfig)
        psiImplUtilsJar.from(files("buildLib/psiImplUtils.jar"))

        bnfFile.set(layout.projectDirectory.file(bnfPath))
        outputDirs.set(outputDirPaths)
        outputDirPaths.forEach { outputs.dir(layout.projectDirectory.dir(it)) }
    }

val generateLsfLexer by tasks.registerLexerTask(
    "generateLsfLexer",
    "src/com/lsfusion/lang/LSF.flex",
    "gen/com/lsfusion/lang",
    "gen/com/lsfusion/lang/LSFLexer.java"
)

val generateMigrationLexer by tasks.registerLexerTask(
    "generateMigrationLexer",
    "src/com/lsfusion/migration/Migration.flex",
    "gen/com/lsfusion/migration",
    "gen/com/lsfusion/migration/MigrationLexer.java"
)

val generateLsfParser by tasks.registerParserTask(
    "generateLsfParser",
    "src/com/lsfusion/lang/LSF.bnf",
    listOf("gen/com/lsfusion/lang/parser", "gen/com/lsfusion/lang/psi")
)

val generateMigrationParser by tasks.registerParserTask(
    "generateMigrationParser",
    "src/com/lsfusion/migration/Migration.bnf",
    listOf("gen/com/lsfusion/migration/lang/parser", "gen/com/lsfusion/migration/lang/psi")
)

tasks.withType<JavaCompile>().configureEach {
    dependsOn(generateLsfLexer, generateMigrationLexer, generateLsfParser, generateMigrationParser)
    finalizedBy(packPsiImplUtils)
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    dependsOn(generateLsfLexer, generateMigrationLexer, generateLsfParser, generateMigrationParser)
    finalizedBy(packPsiImplUtils)
}
