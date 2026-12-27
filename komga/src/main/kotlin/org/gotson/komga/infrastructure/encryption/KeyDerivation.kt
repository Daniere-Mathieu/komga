package org.gotson.komga.infrastructure.encryption

import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

object KeyDerivation {
  const val ALGORITHM = "PBKDF2WithHmacSHA512"
  const val ITERATIONS = 210_000

  /**
   * Derives [size] bytes from a [passphrase]. This is slow by design.
   */
  fun derive(
    passphrase: String,
    salt: ByteArray,
    size: Int,
    iterations: Int = ITERATIONS,
  ): ByteArray =
    SecretKeyFactory
      .getInstance(ALGORITHM)
      .generateSecret(PBEKeySpec(passphrase.toCharArray(), salt, iterations, size * 8))
      .encoded
}
