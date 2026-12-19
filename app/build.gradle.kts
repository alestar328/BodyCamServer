import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Ruta y contrasenas del keystore de release, leidas de local.properties, que no
// va a git. Mismo keystore que AeriaNexusPrototype: una sola identidad de firma
// para las dos apps del proyecto.
val localProperties = Properties().apply {
    val archivo = rootProject.file("local.properties")
    if (archivo.exists()) {
        archivo.inputStream().use { load(it) }
    }
}

android {
    namespace = "com.falconone.bodycamserver"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.falconone.bodycamserver"
        minSdk = 26
        targetSdk = 28
        versionCode = 7
        versionName = "1.6"

        // Version piloto sin identidad (2026-09-29): para el manager, que prueba en
        // otro pais sin ordenador y no puede dar de alta la unidad (el alta hoy
        // solo va por adb). Con true la unidad sigue aceptando comandos en claro de
        // un telefono sin alta aunque algun dia se exija el canal cifrado. Se pide
        // en local.properties (PILOTO_SIN_IDENTIDAD=true), nunca por defecto.
        buildConfigField(
            "boolean", "PILOTO_SIN_IDENTIDAD",
            (localProperties.getProperty("PILOTO_SIN_IDENTIDAD") ?: "false").toBoolean().toString(),
        )

        // Transcripcion con Whisper en la unidad (2026-12-07, rama dev_production_noAIyet):
        // produccion sale sin IA y Nexus no usa la transcripcion, asi que por defecto la
        // unidad NO transcribe ni sube transcripciones. Para volver a encenderla:
        // TRANSCRIPCION_EN_LA_UNIDAD=true en local.properties. El codigo sigue entero.
        buildConfigField(
            "boolean", "TRANSCRIPCION_EN_LA_UNIDAD",
            (localProperties.getProperty("TRANSCRIPCION_EN_LA_UNIDAD") ?: "false").toBoolean().toString(),
        )

        // Barra del sistema en el kiosco (2026-12-16, etapa de pruebas, pedido del usuario):
        // con true se puede bajar la barra de notificaciones y entrar en Ajustes aunque la
        // app sea device owner. Para cerrarla en produccion: BARRA_SISTEMA=false en
        // local.properties; la unidad lo recoge al abrirse la app, sin volver al cable.
        buildConfigField(
            "boolean", "BARRA_SISTEMA",
            (localProperties.getProperty("BARRA_SISTEMA") ?: "true").toBoolean().toString(),
        )

        // Solo ARM: x86/x86_64 son de emulador y eran ~90 MB del APK de 217 MB que
        // el manager tenia que pasar a la unidad por Bluetooth.
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    // whisper.cpp para transcribir el audio de la evidencia (src/main/cpp). Fijada
    // la NDK instalada en el PC para que el .so no cambie según la maquina.
    ndkVersion = "27.0.12077973"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    androidResources {
        // El modelo de Whisper se lee en streaming desde el APK (AAsset): sin
        // comprimir se lee directo y comprimido apenas ganaria, son pesos cuantizados.
        noCompress += "bin"
    }

    packaging {
        jniLibs {
            // Extensiones de Agora que la app no activa nunca (IA de ruido/eco,
            // segmentacion, caras, audio espacial, AV1...). Agora documenta que se
            // pueden quitar; si algun dia se usa una, sacarla de esta lista.
            excludes += "**/libagora_*_extension.so"
            // Las .so van comprimidas dentro del APK: mas lento de instalar,
            // mucho menos que transferir.
            useLegacyPackaging = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions {
        jvmTarget = "1.8"
    }
    // Si falta cualquiera de las cuatro propiedades o el fichero no esta, no se
    // declara la config y el release sale sin firmar: preferible a romper el
    // build en una maquina que no tenga la clave.
    val releaseKeystore = localProperties.getProperty("RELEASE_KEYSTORE_FILE")
        ?.let { rootProject.file(it) }
        ?.takeIf { it.exists() }

    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = localProperties.getProperty("RELEASE_KEYSTORE_PASSWORD")
                keyAlias = localProperties.getProperty("RELEASE_KEY_ALIAS")
                keyPassword = localProperties.getProperty("RELEASE_KEY_PASSWORD")
                // Con minSdk 26 el esquema v2 es suficiente y es el que acaba
                // verificando (AGP omite el v1 aunque se pida). Se deja pedido
                // por si algun dia baja el minSdk.
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        // HTTP saliente en claro: solo en debug, para el stub de la LAN (COM-004).
        debug {
            manifestPlaceholders["usesCleartextTraffic"] = "true"
        }
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = false
            manifestPlaceholders["usesCleartextTraffic"] = "false"
        }
    }

    // Robolectric lee strings.xml (textos de pantalla en recursos desde el 19-dic).
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    lint {
        // La app se instala por adb en la unidad bodycam, no se distribuye por
        // Google Play: el minimo de targetSdk 33 que exige la tienda no aplica.
        // targetSdk 28 es deliberado (almacenamiento legacy y los servicios sin
        // foregroundServiceType, ver AndroidManifest).
        disable.add("ExpiredTargetSdkVersion")
    }

    buildFeatures {
        // Necesario para BuildConfig.DEBUG: el alta de identidad por intent solo
        // existe en compilaciones de depuracion (ver MainActivity).
        buildConfig = true
        compose = true
    }
    composeOptions {
        // Atado a Kotlin 1.9.22 (ver build.gradle.kts raíz): si se sube Kotlin
        // hay que subir esta versión en el mismo commit o el build falla.
        kotlinCompilerExtensionVersion = "1.5.10"
    }
}

dependencies {
    implementation("org.jetbrains.kotlin:kotlin-stdlib:1.9.22")
    // NanoHTTPD va incorporado como fuente en src/main/java/fi/iki/elonen con un
    // patch: sin el reverse DNS bloqueante que retrasaba ~10 s cada peticion.
    implementation("io.agora.rtc:full-sdk:4.3.0")
    // QR de red wifi leído con la cámara de la W1 (EscanerQrWifi, 16-dic). La misma que el teléfono.
    implementation("com.google.zxing:core:3.5.3")

    // Compose, solo para el panel de control (MainActivity). RecordingActivity
    // sigue en Views: lleva un TextureView atado a Camera2 y las capas giradas
    // del overlay, que no ganan nada pasando a Compose.
    //
    // La app del móvil (AeriaNexusPrototype) ya es Compose entera: esto deja las
    // dos aplicaciones del proyecto en la misma pila de UI.
    implementation(platform("androidx.compose:compose-bom:2024.02.02"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.8.2")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // Solo para los tests en el PC (app/src/test), nunca en el APK. Robolectric
    // ejecuta el UploadService y el ChunkedUploader reales contra un servidor en
    // 127.0.0.1: un emulador x86 no sirve, porque el APK solo lleva librerías ARM.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.11.1")
}
