// Desktop test bench: compiles the app's real NativeLlm.kt against the LiteRT-LM JVM build
// (same Kotlin API and runtime as Android, CPU backend) to check a .litertlm file before it goes in the catalog.
plugins {
    kotlin("jvm") version "2.4.20"
    application
}
kotlin { jvmToolchain(21) }
sourceSets["main"].kotlin.srcDir("../../app/src/main/java/app/nebula/ai").apply {
    sourceSets["main"].kotlin.include("NativeLlm.kt", "LoadPlan.kt", "WebFetch.kt", "ModelTest.kt", "Serve.kt")
}
dependencies {
    implementation("com.google.ai.edge.litertlm:litertlm-jvm:0.20.0")
    implementation("org.json:json:20250517")   // built into Android; needed on the desktop
}
application { mainClass.set("app.nebula.ai.ModelTestKt"); applicationDefaultJvmArgs = listOf("-Xmx2g") }
