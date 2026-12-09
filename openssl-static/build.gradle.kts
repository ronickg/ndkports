import com.android.ndkports.AdHocPortTask
import com.android.ndkports.AndroidExecutableTestTask
import com.android.ndkports.CMakeCompatibleVersion
import java.io.File
import java.net.URL
import java.security.MessageDigest
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.tasks.Copy
import org.gradle.api.tasks.TaskAction

// Get project-specific configuration
val configs = rootProject.extra["projectConfigs"] as Map<String, Map<String, String>>
val projectConfig = configs[project.name] ?: error("No configuration found for project ${project.name}")

val libVersion = projectConfig["libVersion"]!!
val snapshotVersion = projectConfig["snapshotVersion"] ?: ""

val opensslDownloadUrl = "https://github.com/openssl/openssl/releases/download/openssl-${libVersion}/openssl-${libVersion}.tar.gz"
val opensslSha256Url = "${opensslDownloadUrl}.sha256"
val opensslAscUrl = "${opensslDownloadUrl}.asc"
val opensslPubkeysUrl = "https://openssl-library.org/source/pubkeys.asc"

group = "io.github.ronickg"
version = if (snapshotVersion.isNotEmpty()) "$libVersion-$snapshotVersion" else libVersion

plugins {
    id("maven-publish")
    id("com.android.ndkports.NdkPorts")
    id("signing")
    distribution
}

ndkPorts {
    ndkPath.set(File(project.findProperty("ndkPath") as String))
    source.set(project.file("src.tar.gz"))
    minSdkVersion.set(21)
}

// Task to download OpenSSL source
tasks.register<DefaultTask>("downloadOpenSSL") {
    val outputFile = project.file("src.tar.gz")
    val sha256File = project.file("openssl.sha256")
    val ascFile = project.file("openssl.asc")

    outputs.file(outputFile)
    outputs.file(sha256File)
    outputs.file(ascFile)

    doLast {
        // Download source
        URL(opensslDownloadUrl).openStream().use { input ->
            outputFile.outputStream().use { output ->
                input.copyTo(output)
            }
        }

        // Download SHA256
        URL(opensslSha256Url).openStream().use { input ->
            sha256File.outputStream().use { output ->
                input.copyTo(output)
            }
        }

        // Download ASC signature
        URL(opensslAscUrl).openStream().use { input ->
            ascFile.outputStream().use { output ->
                input.copyTo(output)
            }
        }

        // Set the source property after download
        ndkPorts.source.set(outputFile)
    }
}

// Task to verify OpenSSL integrity
tasks.register<DefaultTask>("verifyOpenSSL") {
    dependsOn("downloadOpenSSL")

    doLast {
        val sourceFile = project.file("src.tar.gz")
        val sha256File = project.file("openssl.sha256")
        val ascFile = project.file("openssl.asc")

        // Read expected SHA256
        val expectedHash = sha256File.readText().trim().split(" ")[0]

        // Calculate actual SHA256
        val digest = MessageDigest.getInstance("SHA-256")
        val actualHash = sourceFile.inputStream().use { input ->
            digest.digest(input.readBytes())
        }.joinToString("") { "%02x".format(it) }

        // Verify hash
        if (expectedHash != actualHash) {
            throw GradleException("SHA256 verification failed! Expected: $expectedHash, Got: $actualHash")
        } else {
            println("SHA256 verification succeeded.")
        }

        // OpenSSL rotated its release key in 2026 (3.5.9+ is signed by a subkey of
        // B146647E...), so import the official bundle into a throwaway keyring and
        // accept a signature only if its primary key is one of the pinned ones.
        val trustedPrimaryKeys = setOf(
            "B146647E45A7B33947AB226B2A2C87D161692D40", // OpenSSL release signing key (2026-)
            "BA5473A2B0587B07FB27CF2D216094DFD0CB81EF", // OpenSSL release signing key (2024-2026)
            "EFC0A467D613CB83C7ED6D30D894E2CE8B3D79F5", // OpenSSL OMC (older releases)
        )
        // gpgv against a dearmored keyring: no gpg-agent, no user keyring touched.
        val gnupgHome = project.layout.buildDirectory.dir("openssl-gnupg").get().asFile
        gnupgHome.deleteRecursively()
        gnupgHome.mkdirs()
        val keysFile = File(gnupgHome, "pubkeys.asc")
        val keyringFile = File(gnupgHome, "openssl.gpg")
        URL(opensslPubkeysUrl).openStream().use { input ->
            keysFile.outputStream().use { output -> input.copyTo(output) }
        }
        exec {
            commandLine(
                "gpg", "--homedir", gnupgHome.absolutePath, "--batch", "--yes",
                "--dearmor", "-o", keyringFile.absolutePath, keysFile.absolutePath
            )
        }

        val status = java.io.ByteArrayOutputStream()
        exec {
            commandLine(
                "gpgv", "--status-fd", "1", "--keyring", keyringFile.absolutePath,
                ascFile.absolutePath, sourceFile.absolutePath
            )
            standardOutput = status
        }
        // VALIDSIG <signing key fpr> ... <primary key fpr> (last field)
        val primaryKey = status.toString().lineSequence()
            .firstOrNull { it.startsWith("[GNUPG:] VALIDSIG ") }
            ?.trim()?.split(" ")?.last()
            ?: throw GradleException("GPG verification produced no VALIDSIG:\n$status")
        if (primaryKey !in trustedPrimaryKeys) {
            throw GradleException("OpenSSL tarball is signed by untrusted primary key $primaryKey")
        }

        println("GPG signature verification succeeded (primary key $primaryKey).")

        val gpgResult = if (status.toString().contains("[GNUPG:] EXPKEYSIG "))
            "good signature (made before the signing key expired)"
        else
            "good signature"

        // Kept as a release asset by the workflow, so the proof outlives the run logs.
        val record = rootProject.layout.buildDirectory
            .file("verification/${project.name}-source.txt").get().asFile
        record.parentFile.mkdirs()
        record.writeText(
            """
            |Upstream source:   $opensslDownloadUrl
            |Signature:         $opensslAscUrl
            |Key bundle:        $opensslPubkeysUrl
            |SHA-256 expected:  $expectedHash (from $opensslSha256Url)
            |SHA-256 actual:    $actualHash
            |SHA-256 match:     yes
            |GPG result:        $gpgResult
            |GPG primary key:   $primaryKey (pinned)
            |gpgv status:
            |${status.toString().trim().lines().joinToString("\n") { "  $it" }}
            |""".trimMargin()
        )
    }
}

tasks.named("extractSrc") {
    dependsOn("verifyOpenSSL")
}


val buildTask = tasks.register<AdHocPortTask>("buildPort") {
    dependsOn("extractSrc")

    builder {
        run {
            args(
                sourceDirectory.resolve("Configure").absolutePath,
                "android-${toolchain.abi.archName}",
                "-D__ANDROID_API__=${toolchain.api}",
                "--prefix=${installDirectory.absolutePath}",
                "--openssldir=${installDirectory.absolutePath}",
                "no-sctp",
                "no-shared",
                // consumers link libcrypto.a into their own .so, so every object
                // must be position independent
                "-fPIC",
                "-Wl,-z,max-page-size=16384",
                "-Wl,-z,common-page-size=16384",
                "-fstack-protector-strong",
                "-D_FORTIFY_SOURCE=2"
            )

            env("ANDROID_NDK", toolchain.ndk.path.absolutePath)
            env("ANDROID_NDK_ROOT", toolchain.ndk.path.absolutePath)  // Configure prefers this over ANDROID_NDK
            env("PATH", "${toolchain.binDir}:${System.getenv("PATH")}")
        }

        run {
            args("make", "-j$ncpus")

            env("ANDROID_NDK", toolchain.ndk.path.absolutePath)
            env("ANDROID_NDK_ROOT", toolchain.ndk.path.absolutePath)  // Configure prefers this over ANDROID_NDK
            env("PATH", "${toolchain.binDir}:${System.getenv("PATH")}")
        }

        run {
            args("make", "install_sw")

            env("ANDROID_NDK", toolchain.ndk.path.absolutePath)
            env("ANDROID_NDK_ROOT", toolchain.ndk.path.absolutePath)  // Configure prefers this over ANDROID_NDK
            env("PATH", "${toolchain.binDir}:${System.getenv("PATH")}")
        }
    }
}

tasks.prefabPackage {
    // Not the project name: PrefabPackageBuilder derives the AAR's manifest
    // package from this as io.github.ronickg.<name>, and a hyphen there is not
    // a valid Java identifier, so AGP rejects the AAR outright:
    //
    //   Package 'io.github.ronickg.openssl-static' from AndroidManifest.xml is
    //   not a valid Java package name
    //
    // The Maven artifactId still comes from the project name, so the
    // io.github.ronickg:openssl-static coordinate is unaffected. Consumers do
    // find_package(opensslstatic) and link opensslstatic::crypto.
    packageName.set("opensslstatic")

    version.set(CMakeCompatibleVersion.parse(libVersion))

    licensePath.set("LICENSE.txt")

    modules {
        create("ssl") {
            static.set(true)
            dependencies.set(listOf(":crypto"))
        }
        create("crypto") { static.set(true) }
    }
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["prefab"])
            pom {
                name.set("OpenSSL (static)")
                description.set("The ndkports AAR for OpenSSL, static libraries only.")
                val repoUrl = "https://github.com/${System.getenv("GITHUB_REPOSITORY") ?: "user/repo"}"
                url.set(repoUrl)
                licenses {
                    license {
                        name.set("Apache-2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                        distribution.set("repo")
                    }
                }
                developers {
                    developer {
                        name.set("Ronald")
                    }
                }
                scm {
                    url.set(repoUrl)
                    connection.set("scm:git:${repoUrl}.git")
                }
            }
        }
    }

    repositories {
        maven {
            url = uri("${project.buildDir}/repository")
        }
    }
}

// Configure signing
signing {
    useGpgCmd()
    sign(publishing.publications["maven"])
}

distributions {
    main {
        contents {
            from("${project.buildDir}/repository")

            into("/") // Force files to be at root of zip

            include("**/*.aar")
            include("**/*.pom")
            include("**/*.module")
            include("**/*.aar.asc")
            include("**/*.pom.asc")
            include("**/*.module.asc")
            include("**/*.aar.md5")
            include("**/*.pom.md5")
            include("**/*.module.md5")
            include("**/*.aar.sha1")
            include("**/*.pom.sha1")
            include("**/*.module.sha1")
            include("**/*.aar.sha256")
            include("**/*.pom.sha256")
            include("**/*.module.sha256")
            include("**/*.aar.sha512")
            include("**/*.pom.sha512")
            include("**/*.module.sha512")
            include("**/maven-metadata.xml")
            include("**/maven-metadata.xml.asc")
            include("**/maven-metadata.xml.sha256")
            include("**/maven-metadata.xml.sha512")
        }
    }
}

tasks {
    distZip {
        dependsOn("publish")
        destinationDirectory.set(File(rootProject.buildDir, "distributions"))
    }
}