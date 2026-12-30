plugins {
    java
    id("com.gradleup.shadow") version "9.2.2"
}
group = "ir.realsmp"
version = "0.1.0-alpha.1"
repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://jitpack.io")
}
dependencies {
    compileOnly("io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT")
    compileOnly("com.github.MilkBowl:VaultAPI:1.7.1")
    implementation("org.mariadb.jdbc:mariadb-java-client:3.5.6")
}
java { toolchain.languageVersion.set(JavaLanguageVersion.of(21)) }
tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(21)
}
tasks.shadowJar {
    archiveClassifier.set("")
    relocate("org.mariadb", "ir.realsmp.diamondeconomy.libs.mariadb")
}
tasks.build { dependsOn(tasks.shadowJar) }
