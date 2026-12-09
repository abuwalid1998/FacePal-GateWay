package example.facepal.kit

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

class LogMaskingConfigTest {
    private fun repoFile(path: String): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "platform/logging/mask.yaml").exists()) dir = dir.parentFile
        return File(requireNotNull(dir) { "repository root not found" }, path)
    }

    @Test
    fun `logback masks exactly the fields and patterns in mask yaml`() {
        val yaml = repoFile("platform/logging/mask.yaml").readLines()
        val fields = yaml.filter { it.startsWith("  - ") }.map { it.removePrefix("  - ").trim() }
        val patterns =
            yaml
                .filter { Regex("^  [a-z_]+: \"").containsMatchIn(it) }
                .map { it.substringAfter(": \"").removeSuffix("\"").replace("\\\\", "\\") }
        val xml = repoFile("libs/service-kit/src/main/resources/logback-spring.xml").readText()
        val paths = Regex("<path>(.*?)</path>").findAll(xml).map { it.groupValues[1] }.toList()
        val values = Regex("<value>(.*?)</value>").findAll(xml).map { it.groupValues[1] }.toList()
        assertThat(paths).containsExactlyElementsOf(fields)
        assertThat(values).containsExactlyElementsOf(patterns)
    }
}
