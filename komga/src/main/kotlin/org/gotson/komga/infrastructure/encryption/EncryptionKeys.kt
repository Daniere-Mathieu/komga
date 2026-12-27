package org.gotson.komga.infrastructure.encryption

import org.gotson.komga.domain.model.ConfigurationException
import org.gotson.komga.infrastructure.configuration.KomgaProperties
import org.springframework.stereotype.Component
import java.io.IOException
import kotlin.io.path.Path
import kotlin.io.path.readText

private const val MIN_KEY_LENGTH = 16

/**
 * Resolves the passphrases used for encryption at rest from the configuration.
 * Any ambiguity is an error, so that data is never silently stored unencrypted.
 */
@Component
class EncryptionKeys(
  komgaProperties: KomgaProperties,
) {
  private val properties = komgaProperties.encryption

  /**
   * The passphrase to encrypt data with, or null if encryption is disabled.
   */
  final val current: String? = resolve("komga.encryption.key", properties.key, properties.keyFile)

  /**
   * The passphrase existing data may still be encrypted with.
   */
  final val previous: String? = resolve("komga.encryption.previous-key", properties.previousKey, properties.previousKeyFile)

  init {
    if (current != null && current.length < MIN_KEY_LENGTH)
      throw ConfigurationException("The encryption key must be at least $MIN_KEY_LENGTH characters long. You can generate one with 'openssl rand -base64 32'")
  }

  private fun resolve(
    property: String,
    value: String?,
    file: String?,
  ): String? {
    if (value != null && file != null) throw ConfigurationException("Only one of '$property' and '$property-file' can be set")
    val key =
      when {
        value != null -> {
          value
        }

        file != null -> {
          try {
            Path(file).readText()
          } catch (e: IOException) {
            throw ConfigurationException("Could not read '$property-file': $file (${e.javaClass.simpleName})")
          }
        }

        else -> {
          return null
        }
      }.trim()
    if (key.isEmpty()) throw ConfigurationException("'$property' or '$property-file' is set, but the key is blank")
    return key
  }
}
