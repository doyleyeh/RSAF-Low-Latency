// SPDX-License-Identifier: MIT
plugins { id("com.android.application") version "9.5.2" }
android {
    namespace = "dev.yeh.rsaf.probe"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.yeh.rsaf.probe"
        minSdk = 28
        targetSdk = 35
        versionCode = 1
        versionName = "1"
    }
}
