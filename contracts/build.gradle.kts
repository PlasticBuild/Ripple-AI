plugins { `java-library` }
java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}
dependencies { testImplementation("junit:junit:4.13.2") }
val packSource = layout.projectDirectory.file("../app/src/main/java/com/plasticbuild/ripple/OfflinePacks.java")
tasks.compileTestJava { source(packSource) }
tasks.test { maxParallelForks = 1 }
