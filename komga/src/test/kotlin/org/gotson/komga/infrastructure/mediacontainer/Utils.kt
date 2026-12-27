package org.gotson.komga.infrastructure.mediacontainer

import org.gotson.komga.infrastructure.configuration.KomgaProperties
import org.gotson.komga.infrastructure.encryption.EncryptionKeys
import org.gotson.komga.infrastructure.encryption.LibraryKeys

fun bookFileReader(passphrase: String? = null) = BookFileReader(LibraryKeys(EncryptionKeys(KomgaProperties().apply { encryption.key = passphrase })))
