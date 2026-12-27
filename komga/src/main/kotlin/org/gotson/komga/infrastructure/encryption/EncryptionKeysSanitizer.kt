package org.gotson.komga.infrastructure.encryption

import org.springframework.boot.actuate.endpoint.SanitizableData
import org.springframework.boot.actuate.endpoint.SanitizingFunction
import org.springframework.stereotype.Component

/**
 * Prevents the actuator endpoints from exposing the encryption keys.
 * This checks the values instead of the property names, as the keys can also be part of other
 * properties, like the command line in `sun.java.command`.
 */
@Component
class EncryptionKeysSanitizer(
  encryptionKeys: EncryptionKeys,
) : SanitizingFunction {
  private val keys = listOfNotNull(encryptionKeys.current, encryptionKeys.previous)

  override fun apply(data: SanitizableData): SanitizableData =
    data.value?.toString().let { value ->
      if (value != null && keys.any { value.contains(it) }) data.withSanitizedValue() else data
    }
}
