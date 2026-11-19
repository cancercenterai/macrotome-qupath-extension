plugins {
    id("qupath-conventions")
}

qupathExtension {
    name = "qupath-extension-macrotome"
    group = "ai.cancercenter"
    version = "0.1.0-SNAPSHOT"
    description = "Tissue, pen and quality annotations of whole-slide images with the macrotome SegFormer"
    automaticModule = "ai.cancercenter.extension.macrotome"
}

dependencies {
    implementation(libs.bundles.qupath)
    implementation(libs.bundles.logging)
    implementation(libs.qupath.fxtras)
    implementation(libs.deepJavaLibrary)
    implementation("io.github.qupath:qupath-extension-djl:0.4.2")

    testImplementation(libs.junit)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
