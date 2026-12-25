// Vendored copy of FlexibleAdapter (Apache 2.0, see LICENSE), from github.com/arkon/FlexibleAdapter
// at commit c8013533. JitPack no longer serves that build, which broke clean builds of the app.
plugins {
    id("mihon.library")
}

android {
    namespace = "eu.davidea.flexibleadapter"

    defaultConfig {
        // The library logs its version and reads BuildConfig.DEBUG.
        buildConfigField("String", "VERSION_NAME", "\"5.1.0\"")
    }

    buildFeatures {
        buildConfig = true
    }

    lint {
        abortOnError = false
    }
}

dependencies {
    implementation(androidx.recyclerview)
    implementation(androidx.annotation)
    implementation(androidx.corektx)
}
