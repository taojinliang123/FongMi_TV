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
 * libtorrent4j 原生库不入仓库：构建时从 Maven Central 拉固定版本
 * 2.1.0-39 的 android-arm / android-arm64 jar，SHA-256 校验后解出
 * libtorrent4j.so 放进 generated 目录供 app 的 jniLibs 打包。
 * Java 层走 app/build.gradle 的 org.libtorrent4j:libtorrent4j 依赖。
 */
abstract class FetchLibtorrentPayloadTask extends DefaultTask {

    private static final String BASE = 'https://repo1.maven.org/maven2/org/libtorrent4j'
    private static final String VERSION = '2.1.0-39'

    // abi -> [artifact, jar SHA-256]
    private static final Map<String, List<String>> ARTIFACTS = [
            'arm64-v8a'  : ['libtorrent4j-android-arm64', '59aa4c32c0dc62c95e24c2e3fdf805624625a1f8214e2442fae492e381ecbbdc'],
            'armeabi-v7a': ['libtorrent4j-android-arm', '914157778f514661aabe4d3e72451c1d3004401ce6659407ab7ce94a3f273fbc'],
    ].asImmutable()

    @OutputDirectory
    abstract DirectoryProperty getOutputDirectory()

    @TaskAction
    void fetch() {
        File root = outputDirectory.get().asFile
        for (Map.Entry<String, List<String>> artifact : ARTIFACTS.entrySet()) {
            String abi = artifact.key
            String name = artifact.value[0]
            File jar = new File(root, "jars/${name}-${VERSION}.jar")
            download("${BASE}/${name}/${VERSION}/${name}-${VERSION}.jar", jar, artifact.value[1])
            File target = new File(root, "libs/${abi}/libtorrent4j.so")
            extract(jar, "lib/${abi}/libtorrent4j.so", target)
        }
    }

    private static void extract(File jar, String entry, File target) {
        target.parentFile.mkdirs()
        ZipFile zip = new ZipFile(jar)
        try {
            def zipEntry = zip.getEntry(entry)
            if (zipEntry == null) throw new GradleException("Missing ${entry} in ${jar.name}")
            File temporary = new File(target.parentFile, target.name + '.tmp')
            zip.getInputStream(zipEntry).withStream { input ->
                temporary.withOutputStream { output -> output << input }
            }
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            zip.close()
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
                connection.setRequestProperty('User-Agent', 'TV-Libtorrent-Bundled')
                connection.connectTimeout = 30000
                connection.readTimeout = 180000
                connection.instanceFollowRedirects = true
                connection.inputStream.withStream { input ->
                    temporary.withOutputStream { output -> output << input }
                }
                if (sha256(temporary) != expectedSha256) throw new IOException("Libtorrent payload checksum mismatch: ${url}")
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                return
            } catch (IOException e) {
                failure = e
                if (attempt < 3) Thread.sleep(5000)
            }
        }
        temporary.delete()
        throw new GradleException("Unable to download libtorrent payload: ${url}", failure)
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
