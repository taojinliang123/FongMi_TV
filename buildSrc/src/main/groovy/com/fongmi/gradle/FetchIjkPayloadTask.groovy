package com.fongmi.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * TVBoxOS 定制 ijk 的原生库不入仓库：构建时从其 GitHub 仓库固定提交拉取，
 * SHA-256 校验后放进 generated 目录供 app 的 jniLibs 打包。Java 层源码已
 * 内置于 app 源码（tv.danmaku.ijk.media.player），其 IjkMediaPlayer 加载的
 * 库名为 ijkffmpeg/ijksdl/player，与此处三个 .so 对应；三者依赖闭包自洽
 * （已用 readelf 核过，不依赖 libp2p/libxl 等 TVBoxOS 其他组件）。
 */
abstract class FetchIjkPayloadTask extends DefaultTask {

    private static final String BASE = 'https://raw.githubusercontent.com/q215613905/TVBoxOS/89ec1b7504426b3ff5e9d0996c3bbf50c9d2eff0/player/src/main/jniLibs'

    // abi -> [文件名, SHA-256]
    private static final Map<String, List<List<String>>> ARTIFACTS = [
            'arm64-v8a'  : [
                    ['libijkffmpeg.so', '08d6214494a350518508653cce9b1fbe91f8044247774ed4c5c275ce2502d871'],
                    ['libijksdl.so', '63da55470f5974e04be5cb3c2b4d96828c8f8b271bd868c98932676d0f35295e'],
                    ['libplayer.so', 'b9b6b297e25a77a52b95f11c5b12383b27cd965f54d4604aae4d31746a3f35fe'],
            ],
            'armeabi-v7a': [
                    ['libijkffmpeg.so', '668e5916dbf2a5880f5604c3a8b30783021b4d37adeaf67b95a38804ac13deab'],
                    ['libijksdl.so', '5f1d89e853f26aa91aa7d51616b423fac204fe5082099ca4bddde8b6a28a46eb'],
                    ['libplayer.so', '8295f39c76a04aed458dfc32147e6754d143a3702af96763b89837c747283c22'],
            ],
    ].asImmutable()

    @OutputDirectory
    abstract DirectoryProperty getOutputDirectory()

    @TaskAction
    void fetch() {
        // 不用闭包遍历：Gradle 装饰后的任务类里，闭包内对私有方法的动态分发会找不到方法
        File root = outputDirectory.get().asFile
        for (Map.Entry<String, List<List<String>>> artifact : ARTIFACTS.entrySet()) {
            String abi = artifact.key
            for (List<String> item : artifact.value) {
                File target = new File(root, "libs/${abi}/${item[0]}")
                download("${BASE}/${abi}/${item[0]}", target, item[1])
            }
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
                connection.setRequestProperty('User-Agent', 'TV-Ijk-Bundled')
                connection.connectTimeout = 30000
                connection.readTimeout = 180000
                connection.instanceFollowRedirects = true
                connection.inputStream.withStream { input ->
                    temporary.withOutputStream { output -> output << input }
                }
                if (sha256(temporary) != expectedSha256) throw new IOException("Ijk payload checksum mismatch: ${url}")
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                return
            } catch (IOException e) {
                failure = e
                if (attempt < 3) Thread.sleep(5000)
            }
        }
        temporary.delete()
        throw new GradleException("Unable to download ijk payload: ${url}", failure)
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
