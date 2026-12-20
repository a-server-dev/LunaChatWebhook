// LunaChat のチャンネルでの発言を HTTP で外に送る中継プラグイン
plugins {
    java
}

group = "com.eastcompany"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
    maven { url = uri("https://repo.papermc.io/repository/maven-public/") }
}

dependencies {
    compileOnly("com.velocitypowered:velocity-api:3.5.0-SNAPSHOT")
    annotationProcessor("com.velocitypowered:velocity-api:3.5.0-SNAPSHOT")
    // LunaChat 3.0.20 以降（Velocity 対応）は Maven に無いので、libs/LunaChat.jar に置く（git には入れない）
    compileOnly(files("libs/LunaChat.jar"))
}

java {
    toolchain { languageVersion.set(JavaLanguageVersion.of(25)) }
}

tasks.compileJava {
    options.encoding = "UTF-8"
    options.release.set(21)
}

tasks.jar {
    archiveFileName.set("LunaChatWebhook-Velocity.jar")
}
