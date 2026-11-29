pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
    plugins { id("com.android.library") version "8.9.2" }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "PocketSDR"
include(":app", ":rtlSdrDriver", ":sdrDriverTools")
project(":rtlSdrDriver").projectDir = file("third_party/rtl_tcp_andro/rtlsdr")
project(":sdrDriverTools").projectDir = file("third_party/rtl_tcp_andro/sdrdrivertools")
