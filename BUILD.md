# betterWIFI : compilation

Projet Android en Java, sans dépendance (AGP 8.9.1, compileSdk 35, minSdk 31).
Domaines nécessaires : dl.google.com, maven.google.com, repo1.maven.org.

    mkdir -p ~/android-sdk/licenses
    printf '\n24333f8a63b6825ea9c5514f83c2829b004d1fee\n8933bad161af4178b1185d1a37fbf41ea5269c55\nd56f5187479451eabf01fb78af6dfcb131a6481e' > ~/android-sdk/licenses/android-sdk-license
    echo "sdk.dir=$HOME/android-sdk" > local.properties
    gradle --no-daemon assembleDebug      # Gradle 8.11+ ; AGP télécharge la plateforme 35 et les build-tools
    # APK : app/build/outputs/apk/debug/app-debug.apk
