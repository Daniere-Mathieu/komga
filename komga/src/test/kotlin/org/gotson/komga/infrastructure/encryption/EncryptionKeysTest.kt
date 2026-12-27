package org.gotson.komga.infrastructure.encryption

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.gotson.komga.domain.model.ConfigurationException
import org.gotson.komga.infrastructure.configuration.KomgaProperties
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.actuate.endpoint.SanitizableData
import java.nio.file.Path
import kotlin.io.path.writeText

class EncryptionKeysTest {
  private fun keys(block: KomgaProperties.Encryption.() -> Unit) = EncryptionKeys(KomgaProperties().apply { encryption.block() })

  @Test
  fun `given no configuration when resolving then encryption is disabled`() {
    val keys = keys { }

    assertThat(keys.current).isNull()
    assertThat(keys.previous).isNull()
  }

  @Test
  fun `given key files when resolving then content is trimmed`(
    @TempDir dir: Path,
  ) {
    val file = dir.resolve("key").apply { writeText("a sufficiently long key\n") }
    val previousFile = dir.resolve("previous").apply { writeText("previous\n") }

    val keys =
      keys {
        keyFile = file.toString()
        previousKeyFile = previousFile.toString()
      }

    assertThat(keys.current).isEqualTo("a sufficiently long key")
    assertThat(keys.previous).isEqualTo("previous")
  }

  @Test
  fun `given invalid configuration when resolving then exception is thrown`(
    @TempDir dir: Path,
  ) {
    val invalid =
      listOf<KomgaProperties.Encryption.() -> Unit>(
        { key = "" },
        { key = "  " },
        { key = "too short" },
        { keyFile = dir.resolve("missing").toString() },
        {
          key = "a sufficiently long key"
          keyFile = "file"
        },
        { previousKey = "" },
      )

    assertThat(invalid).allSatisfy {
      assertThatThrownBy { keys(it) }.isInstanceOf(ConfigurationException::class.java)
    }
  }

  @Test
  fun `given values containing a key when sanitizing then they are masked`() {
    val sanitizer =
      EncryptionKeysSanitizer(
        keys {
          key = "a sufficiently long key"
          previousKey = "the previous key"
        },
      )

    fun sanitize(value: Any?) = sanitizer.apply(SanitizableData(null, "any", value)).value

    assertThat(sanitize("a sufficiently long key")).isEqualTo(SanitizableData.SANITIZED_VALUE)
    assertThat(sanitize("the previous key")).isEqualTo(SanitizableData.SANITIZED_VALUE)
    assertThat(sanitize("java -jar komga.jar --komga.encryption.key=a sufficiently long key")).isEqualTo(SanitizableData.SANITIZED_VALUE)
    assertThat(sanitize("something else")).isEqualTo("something else")
    assertThat(sanitize(null)).isNull()
  }
}
