plugins {
    id("java")
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "lab.watt.hotreload"
version = "0.4.3"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        // 使用本机安装的 IntelliJ IDEA 作为开发平台，避免下载完整 IDE
        local("C:/Program Files/JetBrains/IntelliJ IDEA 2026.1.1")
        bundledPlugin("com.intellij.java")
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("--add-modules", "jdk.attach"))
}

tasks {
    processResources {
        // 把 Maven 构建出的 agent jar 打进插件资源
        from("../hotreload-agent/target/hotreload-agent.jar") {
            into("agent")
            rename { "hotreload-agent.jar" }
        }
    }
    buildSearchableOptions {
        enabled = false
    }
    matching { it.name == "prepareJarSearchableOptions" }.configureEach { enabled = false }
    patchPluginXml {
        sinceBuild.set("263")
        untilBuild.set("263.*")
    }
}