import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Lnori"
    versionCode = 12
    contentWarning = ContentWarning.SAFE
    libVersion = "1.6"

    source {
        id = 787226943935256051L
        lang = "en"
        baseUrl = "https://lnori.com"
    }

    deeplink {
        host("lnori.com")
        path("/series/..*")
    }
}

android {
    sourceSets {
        named("test") {
            kotlin.directories.add("test/kotlin")
            resources.directories.add("test/resources")
        }
    }
}

dependencies {
    testImplementation(libs.junit)
    testImplementation(libs.bundles.common)
}

// The @Source processor only applies to the extension itself; unit test sources have no @Source class.
tasks.matching { it.name.startsWith("ksp") && it.name.endsWith("UnitTestKotlin") }.configureEach {
    enabled = false
}
