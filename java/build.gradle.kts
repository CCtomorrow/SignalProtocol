plugins {
    `java-library`
}

group = "com.signalprotocol"
version = "0.1.0-SNAPSHOT"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    useJUnit()
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = false
    }
}

tasks.register<JavaExec>("runServer") {
    group = "application"
    description = "启动 SignalProtocol 多链路演示服务端"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.signalprotocol.demo.DemoServerMain")
}

tasks.register<JavaExec>("runClient") {
    group = "application"
    description = "启动 SignalProtocol 多链路演示客户端"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.signalprotocol.demo.DemoClientMain")
}
