plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "br.lipe.achatudo"
    compileSdk = 35
    defaultConfig {
        applicationId = "br.lipe.achatudo"
        minSdk = 29
        targetSdk = 34
        versionCode = 4
        versionName = "0.3.1-beta"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    // Algumas bibliotecas trazem o mesmo arquivo de metadados.
    packaging { resources.excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF" }
}
dependencies {
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")
}
