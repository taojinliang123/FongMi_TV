package com.fongmi.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * Python 集成载荷不入仓库：构建时从官方运行时插件包（与模块清单同一来源、
 * 同一版本）下载，SHA-256 校验后把原生库与 chaquopy 资产解压到 generated
 * 目录，供 app 的 jniLibs 与各 ABI flavor 的 assets 打包。
 */
abstract class FetchPythonPayloadTask extends DefaultTask {

    private static final Map<String, List<String>> ARTIFACTS = [
            'arm64-v8a'  : ['https://github.com/FongMi/Release/releases/download/module/runtime-python-1.1.3-arm64-v8a.apk', '2c9f20d06c1bca3a2c2dd93ad4e7393703473a00155f6a52c26cd0f8510bda59'],
            'armeabi-v7a': ['https://github.com/FongMi/Release/releases/download/module/runtime-python-1.1.3-armeabi-v7a.apk', '9effefe63243bbde11f4b960080fe98afd4eff927c0ccaeab9b30f15bba0aace'],
    ].asImmutable()

    private static final Map<String, String> ASSET_DIRS = [
            'arm64-v8a'  : 'assetsArm64',
            'armeabi-v7a': 'assetsArm32',
    ].asImmutable()

    @OutputDirectory
    abstract DirectoryProperty getOutputDirectory()

    @TaskAction
    void fetch() {
        // 不用闭包遍历：Gradle 装饰后的任务类里，闭包内对私有方法的动态分发会找不到方法
        File root = outputDirectory.get().asFile
        for (Map.Entry<String, List<String>> artifact : ARTIFACTS.entrySet()) {
            String abi = artifact.key
            List<String> spec = artifact.value
            File apk = new File(root, "download/runtime-python-${abi}.apk")
            download(spec[0], apk, spec[1])
            extract(apk, abi, root)
            verify(abi, root)
        }
    }

    static void download(String url, File target, String expectedSha256) {
        if (target.isFile() && sha256(target) == expectedSha256) return
        target.parentFile.mkdirs()
        File temporary = new File(target.parentFile, target.name + '.tmp')
        IOException failure = null
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                def connection = new URL(url).openConnection()
                connection.setRequestProperty('User-Agent', 'TV-Python-Bundled')
                connection.connectTimeout = 30000
                connection.readTimeout = 180000
                connection.instanceFollowRedirects = true
                connection.inputStream.withStream { input ->
                    temporary.withOutputStream { output -> output << input }
                }
                if (sha256(temporary) != expectedSha256) throw new IOException("Python runtime payload checksum mismatch: ${url}")
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                return
            } catch (IOException e) {
                failure = e
                if (attempt < 3) Thread.sleep(5000)
            }
        }
        temporary.delete()
        throw new GradleException("Unable to download Python runtime payload: ${url}", failure)
    }

    static void extract(File apk, String abi, File root) {
        File libs = new File(root, "libs/${abi}")
        File assets = new File(root, "${ASSET_DIRS[abi]}/chaquopy")
        new ZipFile(apk).withCloseable { zip ->
            zip.entries().each { entry ->
                if (entry.directory) return
                File target = null
                if (entry.name.startsWith("lib/${abi}/")) target = new File(libs, entry.name.substring("lib/${abi}/".length()))
                if (entry.name.startsWith('assets/chaquopy/')) target = new File(assets, entry.name.substring('assets/chaquopy/'.length()))
                if (target == null) return
                target.parentFile.mkdirs()
                zip.getInputStream(entry).withStream { input ->
                    target.withOutputStream { output -> output << input }
                }
            }
        }
    }

    static void verify(String abi, File root) {
        File library = new File(root, "libs/${abi}/libchaquopy_java.so")
        File buildJson = new File(root, "${ASSET_DIRS[abi]}/chaquopy/build.json")
        if (!library.isFile() || !buildJson.isFile()) throw new GradleException("Python runtime payload is incomplete for ${abi}")
    }

    static String sha256(File file) {
        MessageDigest digest = MessageDigest.getInstance('SHA-256')
        file.withInputStream { input ->
            byte[] buffer = new byte[8192]
            int count
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count)
        }
        digest.digest().collect { byte b -> String.format('%02x', b) }.join()
    }
}
