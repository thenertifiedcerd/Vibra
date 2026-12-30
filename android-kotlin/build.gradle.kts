plugins {
    id("com.android.library") version "8.9.1"
    id("org.jetbrains.kotlin.android") version "1.9.22"
    id("maven-publish")
}

val groupIdProp: String = providers.gradleProperty("GROUP_ID").getOrElse("com.audiohaptics")
val artifactIdProp: String = providers.gradleProperty("ARTIFACT_ID").getOrElse("audio-haptics")
val versionNameProp: String = providers.gradleProperty("VERSION_NAME").getOrElse("1.0.2")

group = groupIdProp
version = versionNameProp

android {
    namespace = "com.audiohaptics"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            // Best practice for AAR libraries: leave shrinking to the consuming app via consumer-rules.pro.
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf("-module-name", artifactIdProp)
    }

    sourceSets {
        getByName("main") {
            manifest.srcFile("AndroidManifest.xml")
            java.setSrcDirs(emptyList<String>())
            kotlin.setSrcDirs(listOf("."))
            kotlin.exclude("test/**", "build/**")
        }
        getByName("test") {
            kotlin.setSrcDirs(listOf("test"))
        }
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
            withJavadocJar()
        }
    }
}

publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = groupIdProp
            artifactId = artifactIdProp
            version = versionNameProp

            afterEvaluate {
                from(components["release"])
            }

            pom {
                name.set(providers.gradleProperty("POM_NAME").getOrElse("Audio-to-Haptics Engine (Android)"))
                description.set(
                    providers.gradleProperty("POM_DESCRIPTION").getOrElse(
                        "Real-time and offline music-to-haptics DSP engine and ERM/LRA VibrationEffect driver for Android."
                    )
                )
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/licenses/MIT")
                    }
                }
            }
        }
    }

    repositories {
        mavenLocal()
        // Optional remote repository (e.g., GitHub Packages / private Maven):
        // maven {
        //     name = "GitHubPackages"
        //     url = uri("https://maven.pkg.github.com/<owner>/<repo>")
        //     credentials {
        //         username = System.getenv("GITHUB_ACTOR")
        //         password = System.getenv("GITHUB_TOKEN")
        //     }
        // }
    }
}
