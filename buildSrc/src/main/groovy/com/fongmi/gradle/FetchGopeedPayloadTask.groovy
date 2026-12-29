package com.fongmi.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipFile

/**
 * Gopeed 内核原生库不入仓库：构建时从 GopeedLab/gopeed 官方 release
 * v2.0.0 的双 ABI APK 里解出 gomobile 的 libgojni.so，APK 的 SHA-256
 * 钉死校验。Java 胶水（go.Seq / com.gopeed.libgopeed）是 gomobile
 * 生成代码，放在 app/src/main/java 下。
 */
abstract class FetchGopeedPayloadTask extends DefaultTask {

    private static final String BASE = 'https://github.com/GopeedLab/gopeed/releases/download/v2.0.0'
    private static final String VERSION = 'v2.0.0'

    // abi -> [apk 名, apk SHA-256]
    private static final Map<String, List<String>> ARTIFACTS = [
            'arm64-v8a'  : ['Gopeed-v2.0.0-android-arm64-v8a.apk', '52017248d29c6e0ee8904643431c47dc06ebe69f988e384daee3f9ef90df8292'],
            'armeabi-v7a': ['Gopeed-v2.0.0-android-armeabi-v7a.apk', '1ee556162cfaa767995e4b336d1046fafface6b459b5a30a334fdf62ab2d042d'],
    ].asImmutable()

    @OutputDirectory
    abstract DirectoryProperty getOutputDirectory()

    @TaskAction
    void fetch() {
        File root = outputDirectory.get().asFile
        for (Map.Entry<String, List<String>> artifact : ARTIFACTS.entrySet()) {
            String abi = artifact.key
            String name = artifact.value[0]
            File apk = new File(root, "apks/${name}")
            FetchLibtorrentPayloadTask.download("${BASE}/${name}", apk, artifact.value[1])
            File target = new File(root, "libs/${abi}/libgojni.so")
            extract(apk, "lib/${abi}/libgojni.so", target)
        }
    }

    private static void extract(File apk, String entry, File target) {
        target.parentFile.mkdirs()
        ZipFile zip = new ZipFile(apk)
        try {
            def zipEntry = zip.getEntry(entry)
            if (zipEntry == null) throw new GradleException("Missing ${entry} in ${apk.name}")
            File temporary = new File(target.parentFile, target.name + '.tmp')
            zip.getInputStream(zipEntry).withStream { input ->
                temporary.withOutputStream { output -> output << input }
            }
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            zip.close()
        }
    }
}
